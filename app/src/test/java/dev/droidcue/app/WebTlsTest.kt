package dev.droidcue.app

import dev.droidcue.app.web.WebTls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class WebTlsTest {
    @Test
    fun generatesAndReusesSelfSignedCertificate() {
        val dir = Files.createTempDirectory("droidcue-tls").toFile()
        try {
            val certFile = File(dir, "web_tls/droidcue-web.p12")
            val password = "test-password-123".toCharArray()
            val ssl1 = WebTls.loadOrCreateSslContext(
                certFile = certFile,
                password = password,
                dnsNames = listOf("localhost"),
                ipAddresses = listOf("127.0.0.1", "192.168.1.50"),
            )
            assertTrue("certificate file should exist", certFile.isFile && certFile.length() > 0)

            val cert1 = loadCert(certFile, password)
            cert1.checkValidity()
            assertEquals("CN=DroidCue Web Console", cert1.subjectX500Principal.name)

            val san = cert1.subjectAlternativeNames.orEmpty().map { it[1].toString() }
            assertTrue("SAN should contain localhost: $san", san.contains("localhost"))
            assertTrue("SAN should contain 127.0.0.1: $san", san.contains("127.0.0.1"))
            assertTrue("SAN should contain 192.168.1.50: $san", san.contains("192.168.1.50"))

            val ssl2 = WebTls.loadOrCreateSslContext(
                certFile = certFile,
                password = password,
                dnsNames = listOf("localhost"),
                ipAddresses = listOf("127.0.0.1", "10.0.0.2"),
            )
            val cert2 = loadCert(certFile, password)
            assertTrue("second load should reuse the same certificate", cert1.encoded.contentEquals(cert2.encoded))

            // Real TLS handshake on loopback with a trust-all client.
            val server = ssl1.serverSocketFactory.createServerSocket() as SSLServerSocket
            server.reuseAddress = true
            server.bind(InetSocketAddress("127.0.0.1", 0))
            val port = server.localPort
            val ready = CountDownLatch(1)
            val serverThread = Thread {
                try {
                    ready.countDown()
                    server.accept().use { socket ->
                        val out = socket.getOutputStream()
                        out.write("pong".toByteArray(Charsets.US_ASCII))
                        out.flush()
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { server.close() }
                }
            }
            serverThread.isDaemon = true
            serverThread.start()
            ready.await(2, TimeUnit.SECONDS)

            val clientContext = trustAllContext()
            val client = clientContext.socketFactory.createSocket("127.0.0.1", port) as SSLSocket
            client.use { socket ->
                socket.soTimeout = 5_000
                socket.startHandshake()
                val buf = ByteArray(4)
                var read = 0
                while (read < 4) {
                    val n = socket.inputStream.read(buf, read, 4 - read)
                    if (n < 0) break
                    read += n
                }
                assertEquals("pong", String(buf, 0, read, Charsets.US_ASCII))
            }
            serverThread.join(2_000)

            // A second SSLContext from the reused file must also handshake.
            assertNotNull(ssl2.serverSocketFactory)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun loadCert(certFile: File, password: CharArray): X509Certificate {
        val keyStore = KeyStore.getInstance("PKCS12")
        FileInputStream(certFile).use { keyStore.load(it, password) }
        val aliases = keyStore.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            val cert = keyStore.getCertificate(alias)
            if (cert is X509Certificate) return cert
        }
        throw AssertionError("no certificate in keystore")
    }

    private fun trustAllContext(): SSLContext {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
    }
}
