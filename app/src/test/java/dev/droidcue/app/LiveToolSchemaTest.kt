package dev.droidcue.app

import dev.droidcue.app.agent.AgentTools
import dev.droidcue.app.realtime.LiveToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveToolSchemaTest {
    @Test
    fun functionDeclarationsKeepSnapshotIdForObservationVersionBinding() {
        val declarations = LiveToolSchema.functionDeclarations()
        val expectedSpecs = AgentTools.specs.filterNot { it.name in LiveToolSchema.EXCLUDED_TOOLS }
        assertEquals(expectedSpecs.size, declarations.size)
        val names = declarations.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(expectedSpecs.map { it.name }, names)
        assertFalse("repeat must not be exposed to Gemini Live", names.contains("repeat"))
        assertFalse("plan_routes must not be exposed to Gemini Live", names.contains("plan_routes"))
        assertFalse("next_route must not be exposed to Gemini Live", names.contains("next_route"))
        declarations.forEach { declaration ->
            val parameters = declaration.jsonObject["parameters"]!!.jsonObject
            assertEquals(JsonPrimitive(false), parameters["additionalProperties"])
        }
        val tapParams = declarations.first { it.jsonObject["name"]!!.jsonPrimitive.content == "tap" }
            .jsonObject["parameters"]!!.jsonObject
        assertTrue(tapParams["properties"]!!.jsonObject.containsKey("snapshotId"))
        assertTrue(tapParams["required"]!!.jsonArray.map { it.jsonPrimitive.content }.contains("snapshotId"))
        val typeParams = declarations.first { it.jsonObject["name"]!!.jsonPrimitive.content == "type" }
            .jsonObject["parameters"]!!.jsonObject
        assertEquals(
            listOf("snapshotId", "elementId", "text"),
            typeParams["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertTrue(typeParams["properties"]!!.jsonObject.containsKey("text"))
        val launchParams = declarations.first { it.jsonObject["name"]!!.jsonPrimitive.content == "launch_app" }
            .jsonObject["parameters"]!!.jsonObject
        assertFalse(launchParams["properties"]!!.jsonObject.containsKey("snapshotId"))
        assertTrue(launchParams["properties"]!!.jsonObject.containsKey("package"))
        assertTrue(launchParams["properties"]!!.jsonObject.containsKey("app"))
        assertEquals(JsonPrimitive(false), launchParams["additionalProperties"])
    }

    @Test
    fun validateAcceptsArgsMatchingTheLiveSchema() {
        assertNull(LiveToolSchema.validate("tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 3) }))
        assertNull(LiveToolSchema.validate("tap", buildJsonObject { put("snapshotId", "A1"); put("x", 500); put("y", 800) }))
        assertNull(
            LiveToolSchema.validate(
                "type",
                buildJsonObject {
                    put("snapshotId", "A1")
                    put("elementId", 1)
                    put("text", "hello")
                },
            ),
        )
        assertNull(LiveToolSchema.validate("scroll", buildJsonObject { put("snapshotId", "A1"); put("direction", "down") }))
        assertNull(LiveToolSchema.validate("launch_app", buildJsonObject { put("package", "com.android.settings") }))
        assertNull(LiveToolSchema.validate("launch_app", buildJsonObject { put("app", "淘宝") }))
        assertNull(
            LiveToolSchema.validate(
                "launch_app",
                buildJsonObject { put("package", "com.android.settings"); put("app", "设置") },
            ),
        )
        assertNull(LiveToolSchema.validate("finish", buildJsonObject { put("summary", "完成") }))
        // A stray snapshotId on navigation/finish tools is tolerated and ignored.
        assertNull(
            LiveToolSchema.validate(
                "launch_app",
                buildJsonObject { put("snapshotId", "A1"); put("package", "com.android.settings") },
            ),
        )
    }

    @Test
    fun validateRejectsMissingRequiredUnknownAndWrongTypedArgs() {
        assertEquals("未知工具：delete_all", LiveToolSchema.validate("delete_all", JsonObject(emptyMap())))
        assertNotNull(LiveToolSchema.validate("launch_app", JsonObject(emptyMap())))
        assertNotNull(LiveToolSchema.validate("launch_app", buildJsonObject { put("app", "  ") }))
        assertNotNull(LiveToolSchema.validate("plan_routes", buildJsonObject { put("routes", kotlinx.serialization.json.JsonArray(emptyList())) }))
        assertNotNull(LiveToolSchema.validate("next_route", buildJsonObject { put("reason", "") }))
        assertTrue(LiveToolSchema.validate("plan_routes", buildJsonObject { put("routes", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("路线一")) }) })!!.contains("仅支持普通视觉 Agent 循环"))
        assertNull(LiveToolSchema.spec("plan_routes"))
        assertNull(LiveToolSchema.spec("next_route"))

        assertNotNull(LiveToolSchema.validate("set_toggle", buildJsonObject { put("value", true) }))
        assertNotNull(LiveToolSchema.validate("set_toggle", buildJsonObject { put("snapshotId", "A1"); put("elementId", 1); put("value", kotlinx.serialization.json.JsonNull) }))
        assertNotNull(LiveToolSchema.validate("type", buildJsonObject { put("snapshotId", "A1"); put("elementId", 1) }))
        assertNotNull(LiveToolSchema.validate("type", buildJsonObject { put("snapshotId", "A1"); put("elementId", 1); put("text", 123) }))
        assertNotNull(LiveToolSchema.validate("tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", "3") }))
        assertNotNull(LiveToolSchema.validate("swipe", buildJsonObject { put("snapshotId", "A1"); put("x1", "abc"); put("y1", 1); put("x2", 2); put("y2", 3) }))
        assertNotNull(LiveToolSchema.validate("scroll", buildJsonObject { put("snapshotId", "A1"); put("direction", "left") }))
        assertNotNull(LiveToolSchema.validate("tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 1); put("bogus", 1) }))
        assertNull(LiveToolSchema.validate("swipe", buildJsonObject { put("snapshotId", "A1"); put("x1", 1.5); put("y1", 2); put("x2", 3); put("y2", 4) }))
        // Numerically integral JSON numbers (3.0) are accepted for integer fields.
        assertNull(LiveToolSchema.validate("tap", buildJsonObject { put("snapshotId", "A1"); put("elementId", 3.0) }))
    }

    @Test
    fun snapshotIdIsRequiredForSnapshotDependentTools() {
        val args = buildJsonObject { put("elementId", 1) }
        assertEquals("缺少必填参数：snapshotId", LiveToolSchema.validate("tap", args))
        assertNull(LiveToolSchema.validate("tap", args, allowMissingSnapshotId = true))
        assertNull(
            LiveToolSchema.validate(
                "tap",
                buildJsonObject { put("snapshotId", "A1"); put("elementId", 1) },
            ),
        )
    }
}
