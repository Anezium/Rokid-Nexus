package com.anezium.rokidbus.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeSetupContractTest {
    private val redditApp = YoutubePackage(RedditSetupContract.REDDIT, 2614001, "a".repeat(64), true)
    private val youtubeApps = YoutubeSetupContract.PACKAGES.map { YoutubePackage(it) }

    @Test
    fun `Reddit inventory round trips within CXR and rejects YouTube messages`() {
        val json = RedditSetupContract.result("reddit-request", 32, listOf(redditApp))
        assertEquals(listOf(redditApp), RedditSetupContract.parseResult(json)?.apps)
        assertTrue(json.toString().toByteArray().size < 2_000)
        assertNull(YoutubeSetupContract.parseResult(json))
        assertNull(YoutubeSetupContract.requestId(RedditSetupContract.request("reddit-request")))
        assertNull(RedditSetupContract.requestId(YoutubeSetupContract.request("youtube-request")))
    }

    @Test
    fun `fixed Reddit identity rejects arbitrary packages missing entries and false types`() {
        val json = RedditSetupContract.result("reddit-request", 32, listOf(redditApp))
        json.getJSONArray("apps").getJSONObject(0).put("packageName", "com.example.editor")
        assertNull(RedditSetupContract.parseResult(json))
        val wrongType = RedditSetupContract.result("reddit-request", 32, listOf(redditApp))
        wrongType.getJSONArray("apps").getJSONObject(0).put("launchable", "true")
        assertNull(RedditSetupContract.parseResult(wrongType))
        val missing = RedditSetupContract.result("reddit-request", 32, listOf(redditApp))
        missing.getJSONArray("apps").remove(0)
        assertNull(RedditSetupContract.parseResult(missing))
    }

    @Test
    fun `fixed inventory fits the CXR control transport`() {
        val installed = youtubeApps.map { it.copy(versionCode = 123, signer = "a".repeat(64), launchable = true) }
        val json = YoutubeSetupContract.result("youtube-request", 32, installed)
        assertEquals(installed, YoutubeSetupContract.parseResult(json)?.apps)
        assertTrue(json.toString().toByteArray().size < 2_000)
        assertEquals("youtube-request", YoutubeSetupContract.requestId(YoutubeSetupContract.request("youtube-request")))
    }

    @Test
    fun `rejects arbitrary packages duplicates and missing entries`() {
        val json = YoutubeSetupContract.result("request-id", 32, youtubeApps)
        json.getJSONArray("apps").getJSONObject(0).put("packageName", "com.google.android.gms")
        assertNull(YoutubeSetupContract.parseResult(json))
        val missing = YoutubeSetupContract.result("request-id", 32, youtubeApps)
        missing.getJSONArray("apps").remove(2)
        assertNull(YoutubeSetupContract.parseResult(missing))
    }

    @Test
    fun `rejects invalid versions signer digests and unversioned messages`() {
        for (bad in listOf(-1, "123", 1.5)) {
            val json = YoutubeSetupContract.result("request-id", 32, youtubeApps)
            json.getJSONArray("apps").getJSONObject(0).put("versionCode", bad)
            assertNull(YoutubeSetupContract.parseResult(json))
        }
        val json = YoutubeSetupContract.result("request-id", 32, youtubeApps)
        json.getJSONArray("apps").getJSONObject(0).put("signer", "not-a-digest")
        assertNull(YoutubeSetupContract.parseResult(json))
        assertNull(YoutubeSetupContract.requestId(YoutubeSetupContract.request("request-id").put("version", "1")))
    }
}
