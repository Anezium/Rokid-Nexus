package com.anezium.rokidbus.client.plugin

import com.anezium.rokidbus.client.PluginRegistrationResult
import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.LauncherArtwork
import com.anezium.rokidbus.shared.LinkStateBits
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageCorrelation
import com.anezium.rokidbus.shared.PageRow
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.PageTarget
import com.anezium.rokidbus.shared.plugin.NexusInputEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** SDK wire compatibility for launcher bundle v7 row icons and v9 row sections. */
class NexusRowWireCompatibilityTest {
    private val mark = LauncherArtwork(16, 16, Base64.getEncoder().encodeToString(ByteArray(32) { 0x3C }))

    private fun openRows(launcher: Int, page: NexusPage): Pair<NexusPluginClient, JSONArray> {
        val transport = RecordingPluginTransport(acceptImmediate = true)
        val provider = object : NexusPluginCallbacks {
            override fun onOpen() = Unit
            override fun onClose() = Unit
            override fun onInput(event: NexusInputEvent) = Unit
            override fun onLinkState(state: Int) = Unit
            override fun onRegistrationState(result: Int) = Unit
            override fun onPageRequest(request: NexusPageRequest): NexusPage = page
        }
        val client = NexusPluginClient("meta", provider, transport) { 1_000L }
        var nextEvent = 0
        fun deliver(path: String, payload: JSONObject) {
            transport.listener.onMessage(path, "event-${nextEvent++}", payload.put("pluginId", "meta"))
        }

        client.connect()
        transport.listener.onRegistrationState(PluginRegistrationResult.APPROVED)
        deliver(BusPaths.PLUGIN_REGISTRATION, JSONObject().put("result", PluginRegistrationResult.APPROVED).put("capabilities", "surfaces"))
        transport.listener.onLinkState(LinkStateBits.SPP_DATA_UP)
        deliver(BusPaths.HUB_CAPABILITIES, JSONObject().put("pageSessionVersion", 1).put("launcherInteractiveVersion", launcher))
        deliver(
            BusPaths.PAGE_REQUEST,
            PageSurfaceContract.correlationPayload(PageCorrelation("r-main", 1, 1, "meta:main")).put("reason", "open")
                .put(PageSurfaceContract.FIELD_PROVIDER_REGISTRATION_ID, "reg"),
        )
        val rows = transport.sends.filter { it.first == BusPaths.PAGE_RESPONSE }.map { it.second }.single()
            .getJSONObject("body").getJSONArray("items")
        return client to rows
    }

    private fun iconPage() = NexusPage.Content(
        revision = 1,
        title = "Messages",
        body = PageBody.SelectableList(
            listOf(
                PageRow("wa", "WhatsApp", sub = "3 conversations", target = PageTarget.Page("meta:service:wa"), icon = mark),
                PageRow("ig", "Instagram", target = PageTarget.Page("meta:service:ig")),
            ),
        ),
        live = true,
    )

    private fun sectionPage() = NexusPage.Content(
        revision = 1,
        title = "WhatsApp",
        body = PageBody.SelectableList(
            listOf(
                PageRow("a", "Claire", target = PageTarget.Page("meta:chat:a"), section = "PINNED"),
                PageRow("b", "Julie", target = PageTarget.Page("meta:chat:b"), section = "RECENT"),
                PageRow("c", "Tom", target = PageTarget.Page("meta:chat:c")),
            ),
        ),
        live = true,
    )

    @Test
    fun `at bundle v7 a row icon reaches the wire as declared`() {
        val (client, rows) = openRows(launcher = 7, page = iconPage())
        assertTrue(client.supportsRowIcons())
        assertEquals("mono1", rows.getJSONObject(0).getJSONObject("icon").getString("encoding"))
        assertEquals(16, rows.getJSONObject(0).getJSONObject("icon").getInt("width"))
        assertFalse(rows.getJSONObject(1).has("icon"))
    }

    @Test
    fun `below v7 the same page is sent with plain rows`() {
        val (client, rows) = openRows(launcher = 6, page = iconPage())
        assertFalse(client.supportsRowIcons())
        assertTrue(client.supportsImagePages())
        assertFalse(rows.getJSONObject(0).has("icon"))
        assertEquals("WhatsApp", rows.getJSONObject(0).getString("label"))
        assertEquals("3 conversations", rows.getJSONObject(0).getString("sub"))
    }

    @Test
    fun `at bundle v9 a row section reaches the wire as declared`() {
        val (client, rows) = openRows(launcher = 9, page = sectionPage())
        assertTrue(client.supportsRowSections())
        assertEquals("PINNED", rows.getJSONObject(0).getString("section"))
        assertEquals("RECENT", rows.getJSONObject(1).getString("section"))
        assertFalse(rows.getJSONObject(2).has("section"))
    }

    @Test
    fun `below v9 the same rows are sent in the same order without sections`() {
        val (client, rows) = openRows(launcher = 8, page = sectionPage())
        assertFalse(client.supportsRowSections())
        assertTrue(client.supportsRowIcons())
        assertEquals(listOf("Claire", "Julie", "Tom"), (0 until rows.length()).map { rows.getJSONObject(it).getString("label") })
        assertTrue((0 until rows.length()).none { rows.getJSONObject(it).has("section") })
    }
}
