package com.sensorforward.gesture

import com.sensorforward.gesture.notification.HyperOsIsland
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperOsIslandTest {
    private val content = HyperOsIsland.Content(
        title = "顺时针",
        detail = "92% · 高通 NPU",
        tail = "92%",
        colorHex = "#FBBF24",
        expand = true,
    )

    @Test
    fun protocolOneProducesNoFocusParams() {
        assertNull(HyperOsIsland.buildParamJson(content, protocolVersion = 0, islandSupported = false))
        assertNull(HyperOsIsland.buildParamJson(content, protocolVersion = 1, islandSupported = false))
    }

    @Test
    fun os2FocusNotificationHasParamV2WithoutIsland() {
        val json = HyperOsIsland.buildParamJson(content, protocolVersion = 2, islandSupported = false)
        assertNotNull(json)
        val root = JSONObject(json!!)
        assertTrue(root.has("param_v2"))
        val p = root.getJSONObject("param_v2")
        assertEquals(1, p.getInt("protocol"))
        assertTrue(p.getBoolean("updatable"))
        assertTrue(p.getBoolean("enableFloat"))
        assertFalse(p.getBoolean("islandFirstFloat"))
        assertEquals("顺时针", p.getString("ticker"))
        assertEquals(HyperOsIsland.PIC_KEY, p.getString("tickerPic"))
        assertEquals(HyperOsIsland.PIC_KEY, p.getString("aodPic"))
        val base = p.getJSONObject("baseInfo")
        assertEquals("顺时针", base.getString("title"))
        assertEquals("92% · 高通 NPU", base.getString("content"))
        assertEquals("#FBBF24", base.getString("colorTitle"))
        assertFalse(p.has("param_island"))
    }

    @Test
    fun os3WithIslandSupportAddsSuperIslandPayload() {
        val json = HyperOsIsland.buildParamJson(content, protocolVersion = 3, islandSupported = true)
        val p = JSONObject(json!!).getJSONObject("param_v2")
        val island = p.getJSONObject("param_island")
        assertEquals(1, island.getInt("islandProperty"))
        assertFalse(island.getBoolean("dismissIsland"))

        val left = island.getJSONObject("bigIslandArea").getJSONObject("imageTextInfoLeft")
        assertEquals(1, left.getInt("type"))
        assertEquals(HyperOsIsland.PIC_KEY, left.getJSONObject("picInfo").getString("pic"))
        val text = left.getJSONObject("textInfo")
        assertEquals("手势控制", text.getString("frontTitle"))
        assertEquals("顺时针", text.getString("title"))
        assertEquals("92%", text.getString("content"))
        assertFalse(text.getBoolean("showHighlightColor"))

        val small = island.getJSONObject("smallIslandArea").getJSONObject("picInfo")
        assertEquals(1, small.getInt("type"))
        assertEquals(HyperOsIsland.PIC_KEY, small.getString("pic"))
    }

    @Test
    fun os3WithoutIslandFeatureFallsBackToFocusCard() {
        val json = HyperOsIsland.buildParamJson(content, protocolVersion = 3, islandSupported = false)
        val p = JSONObject(json!!).getJSONObject("param_v2")
        assertFalse(p.has("param_island"))
        assertTrue(p.has("baseInfo"))
    }

    @Test
    fun invalidColorFallsBackToDefault() {
        val json = HyperOsIsland.buildParamJson(content.copy(colorHex = "red"), 2, false)
        val base = JSONObject(json!!).getJSONObject("param_v2").getJSONObject("baseInfo")
        assertEquals(HyperOsIsland.Content.DEFAULT_COLOR, base.getString("colorTitle"))
    }
}
