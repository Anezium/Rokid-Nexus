package com.anezium.rokidbus.lyrics.lyrics

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LrcLibLyricsClientTest {
    private val client = LrcLibLyricsClient()

    @Test
    fun pickSearchCandidate_prefersClosestTrackMatchOverFirstSyncedResult() {
        val request = LyricsLookupRequest(
            title = "Phantom",
            artist = "Jolagreen23",
            album = "23 jours plus tard",
            durationSeconds = 172,
        )

        val candidates = candidates(
            """
            [
              {
                "trackName": "Phantom",
                "artistName": "Wrong Artist",
                "albumName": "Wrong Album",
                "duration": 172,
                "syncedLyrics": "[00:01.00]wrong"
              },
              {
                "trackName": "Phantom",
                "artistName": "Jolagreen23",
                "albumName": "23 jours plus tard",
                "duration": 172,
                "syncedLyrics": "[00:01.00]right"
              },
              {
                "trackName": "Phantom Remix",
                "artistName": "Jolagreen23 feat. Guest",
                "albumName": "23 jours plus tard",
                "duration": 171,
                "syncedLyrics": "[00:01.00]remix"
              }
            ]
            """.trimIndent()
        )

        val picked = client.pickSearchCandidate(candidates, request)

        assertEquals("Jolagreen23", picked?.optString("artistName"))
        assertEquals("23 jours plus tard", picked?.optString("albumName"))
    }

    @Test
    fun pickSearchCandidate_rejectsWeakMatches() {
        val request = LyricsLookupRequest(
            title = "Phantom",
            artist = "Jolagreen23",
            durationSeconds = 172,
        )

        val candidates = candidates(
            """
            [
              {
                "trackName": "Another Day",
                "artistName": "Different Artist",
                "duration": 172,
                "syncedLyrics": "[00:01.00]wrong"
              },
              {
                "trackName": "Phantom",
                "artistName": "Someone Else",
                "duration": 172,
                "syncedLyrics": "[00:01.00]still wrong"
              }
            ]
            """.trimIndent()
        )

        val picked = client.pickSearchCandidate(candidates, request)

        assertNull(picked)
    }

    @Test
    fun onlyOneJsonDocumentMaySatisfyALookup() {
        assertNull(parseJsonObjectOrNull("""{} {"syncedLyrics":"unexpected"}"""))
        assertNull(parseJsonArrayOrNull("[] []"))
        assertEquals(1, parseJsonObjectOrNull("{\"id\":1} \r\n")?.getInt("id"))
        assertEquals(0, parseJsonArrayOrNull("[]\t")?.length())
    }

    private fun candidates(rawJson: String): JSONArray = JSONArray(rawJson)
}
