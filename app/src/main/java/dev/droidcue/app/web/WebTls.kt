package dev.droidcue.app.web

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

class WebTlsException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Minimal pure-JDK self-signed TLS support for the web console (no Android or third-party imports).
 * Certificate and key live in a PKCS12 file inside the app's private files directory.
 */
object WebTls {
    private const val ALIAS = "web"
    private const val SUBJECT_CN = "DroidCue Web Console"
    private const val RSA_BITS = 2048
    private const val VALIDITY_BEFORE_MS = 24L * 60 * 60 * 1000
    private const val VALIDITY_AFTER_MS = 10L * 365 * 24 * 60 * 60 * 1000

    private const val OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11"
    private const val OID_COMMON_NAME = "2.5.4.3"
    private const val OID_SUBJECT_ALT_NAME = "2.5.29.17"
    private const val OID_KEY_USAGE = "2.5.29.15"

    fun loadOrCreateSslContext(
        certFile: File,
        password: CharArray,
        dnsNames: List<String>,
        ipAddresses: List<String>,
    ): SSLContext {
        try {
            if (certFile.isFile && certFile.length() > 0) {
                val loaded = runCatching { loadContext(certFile, password) }.getOrNull()
                if (loaded != null) return loaded
                runCatching { certFile.delete() }
            }
            return generateAndStore(certFile, password, dnsNames, ipAddresses)
        } catch (e: WebTlsException) {
            throw e
        } catch (e: Exception) {
            throw WebTlsException("生成 HTTPS 证书失败：${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    /** Non-loopback, up, site-local IPv4 addresses (Wi-Fi LAN), deduplicated in discovery order. */
    fun lanIpv4Addresses(): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in interfaces) {
                try {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (addr in ni.inetAddresses) {
                        if (addr is InetAddress && addr.address.size == 4 && addr.isSiteLocalAddress) {
                            val ip = addr.hostAddress
                            if (!ip.isNullOrBlank()) out.add(ip)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return out.toList()
    }

    private fun loadContext(certFile: File, password: CharArray): SSLContext {
        val keyStore = KeyStore.getInstance("PKCS12")
        FileInputStream(certFile).use { keyStore.load(it, password) }
        return sslContextFrom(keyStore, password)
    }

    private fun sslContextFrom(keyStore: KeyStore, password: CharArray): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)
        val context = SSLContext.getInstance("TLS")
        context.init(kmf.keyManagers, null, SecureRandom())
        return context
    }

    private fun generateAndStore(
        certFile: File,
        password: CharArray,
        dnsNames: List<String>,
        ipAddresses: List<String>,
    ): SSLContext {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(RSA_BITS, SecureRandom())
        }.generateKeyPair()
        val certDer = buildSelfSignedCert(keyPair, dnsNames, ipAddresses)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        cert.checkValidity()

        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, null)
        keyStore.setKeyEntry(ALIAS, keyPair.private, password, arrayOf(cert))

        val dir = certFile.parentFile
        dir?.mkdirs()
        val tmp = File(dir, "${certFile.name}.tmp")
        FileOutputStream(tmp).use { keyStore.store(it, password) }
        if (certFile.exists()) certFile.delete()
        if (!tmp.renameTo(certFile)) {
            tmp.copyTo(certFile, overwrite = true)
            tmp.delete()
        }
        return sslContextFrom(keyStore, password)
    }

    private fun buildSelfSignedCert(
        keyPair: KeyPair,
        dnsNames: List<String>,
        ipAddresses: List<String>,
    ): ByteArray {
        val now = System.currentTimeMillis()
        val serial = BigInteger(128, SecureRandom()).max(BigInteger.ONE)
        val algorithm = seq(oid(OID_SHA256_WITH_RSA), derNull())
        val name = seq(setOf(seq(oid(OID_COMMON_NAME), utf8String(SUBJECT_CN))))
        val validity = seq(utcTime(now - VALIDITY_BEFORE_MS), utcTime(now + VALIDITY_AFTER_MS))
        val spki = keyPair.public.encoded

        // keyUsage = digitalSignature(bit 0) | keyEncipherment(bit 2)
        val keyUsageBits = bitString(byteArrayOf(0xA0.toByte()), unusedBits = 5)
        val extensions = seq(
            seq(oid(OID_SUBJECT_ALT_NAME), octetString(buildSan(dnsNames, ipAddresses))),
            seq(oid(OID_KEY_USAGE), derBoolean(true), octetString(keyUsageBits)),
        )
        val tbs = seq(
            explicit(0, integer(BigInteger.valueOf(2))),
            integer(serial),
            algorithm,
            name,
            validity,
            name,
            spki,
            explicit(3, extensions),
        )
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private)
            update(tbs)
            sign()
        }
        return seq(tbs, algorithm, bitString(signature, unusedBits = 0))
    }

    private fun buildSan(dnsNames: List<String>, ipAddresses: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val seenDns = LinkedHashSet<String>()
        dnsNames.map { it.trim() }.filter { it.isNotEmpty() }.forEach { name ->
            if (seenDns.add(name.lowercase(Locale.US))) {
                out.write(tlv(0x82, name.toByteArray(Charsets.US_ASCII)))
            }
        }
        val seenIps = LinkedHashSet<String>()
        ipAddresses.map { it.trim() }.forEach { ip ->
            val raw = parseIpv4(ip) ?: return@forEach
            val key = raw.joinToString(".") { (it.toInt() and 0xFF).toString() }
            if (seenIps.add(key)) out.write(tlv(0x87, raw))
        }
        return seq(out.toByteArray())
    }

    private fun parseIpv4(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0..3) {
            val value = parts[i].toIntOrNull() ?: return null
            if (value !in 0..255) return null
            out[i] = value.toByte()
        }
        return out
    }

    private fun derLength(length: Int): ByteArray {
        if (length < 0x80) return byteArrayOf(length.toByte())
        var value = length
        val digits = ArrayList<Byte>()
        while (value > 0) {
            digits.add(0, (value and 0xFF).toByte())
            value = value ushr 8
        }
        return byteArrayOf((0x80 or digits.size).toByte()) + digits.toByteArray()
    }

    private fun tlv(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + derLength(content.size) + content

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts))
    private fun seq(content: ByteArray): ByteArray = tlv(0x30, content)
    private fun setOf(vararg parts: ByteArray): ByteArray = tlv(0x31, concat(parts))
    private fun integer(value: BigInteger): ByteArray = tlv(0x02, value.toByteArray())
    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)
    private fun derBoolean(value: Boolean): ByteArray = tlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0))
    private fun octetString(bytes: ByteArray): ByteArray = tlv(0x04, bytes)
    private fun bitString(bytes: ByteArray, unusedBits: Int): ByteArray =
        tlv(0x03, byteArrayOf(unusedBits.toByte()) + bytes)

    private fun utf8String(text: String): ByteArray = tlv(0x0C, text.toByteArray(Charsets.UTF_8))
    private fun explicit(tagNumber: Int, content: ByteArray): ByteArray =
        tlv(0xA0 or tagNumber, content)

    private fun utcTime(millis: Long): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x17, format.format(Date(millis)).toByteArray(Charsets.US_ASCII))
    }

    private fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((parts[0] * 40 + parts[1]).toInt())
        for (i in 2 until parts.size) {
            var value = parts[i]
            if (value == 0L) {
                out.write(0)
                continue
            }
            val stack = ArrayList<Int>()
            while (value > 0) {
                stack.add((value and 0x7F).toInt())
                value = value ushr 7
            }
            for (j in stack.size - 1 downTo 0) {
                var b = stack[j]
                if (j != 0) b = b or 0x80
                out.write(b)
            }
        }
        return tlv(0x06, out.toByteArray())
    }
}
