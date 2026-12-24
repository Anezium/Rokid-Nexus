package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentReportTest {
    private fun ReportBlock.text() = spans.joinToString("") { it.text }

    @Test
    fun `headings bold and lists become blocks and the sources leave the text`() {
        val report = parseAgentReport(
            """
            Take the Model A.

            ## Model A
            **Best overall.** Cleans well, see https://www.example.com/a__b (tested).
            - Quiet
            1. Charge it

            ## Sources
            - Les Numeriques: https://www.lesnumeriques.com/robots/test-1.html
            - [Lab results](https://lab.example.org/x)
            """.trimIndent(),
        )

        assertEquals(
            listOf("Take the Model A.", "Model A", "Best overall. Cleans well, see example.com (tested).", "Quiet", "Charge it"),
            report.blocks.map { it.text() },
        )
        assertTrue(report.blocks[1] is ReportBlock.Heading)
        assertTrue(report.blocks[2].spans.first().bold)
        assertEquals(listOf("\u2022", "1."), report.blocks.filterIsInstance<ReportBlock.Item>().map { it.marker })
        assertEquals(
            listOf(
                ReportSource("example.com", "https://www.example.com/a__b"),
                ReportSource("Les Numeriques", "https://www.lesnumeriques.com/robots/test-1.html"),
                ReportSource("Lab results", "https://lab.example.org/x"),
            ),
            report.sources,
        )
    }

    @Test
    fun `a table reads as one block per row`() {
        val report = parseAgentReport("| Model | Price | Noise |\n|---|:-:|---|\n| **A** | 349 | \u2014 |\n| B | 329 | loud |")

        assertEquals(
            listOf("A", "Price: 349", "B", "Price: 329", "Noise: loud"),
            report.blocks.map { it.text() },
        )
    }

    @Test
    fun `an older plain report keeps its words and line breaks`() {
        val report = parseAgentReport("Verdict: B.\nIssue #3 costs 2 ** 3, snake_case stays.\n\nSources:\nThe owner's manual")

        assertEquals(
            listOf("Verdict: B.\nIssue #3 costs 2 ** 3, snake_case stays.", "The owner's manual"),
            report.blocks.map { it.text() },
        )
        assertTrue(report.sources.isEmpty())
    }

    @Test
    fun `an address loses the punctuation around it but keeps its own brackets`() {
        val spans = reportSpans("(see https://en.wikipedia.org/wiki/Nexus_(novel)).")

        assertEquals("https://en.wikipedia.org/wiki/Nexus_(novel)", spans.single { it.url != null }.url)
        assertEquals("(see en.wikipedia.org).", spans.joinToString("") { it.text })
    }

    @Test
    fun `the model picker offers a default and a typed id only where they apply`() {
        val models = listOf(AvailableModel("gpt-a", "Alpha"), AvailableModel("beta"))

        assertEquals(listOf(null, "gpt-a", "beta"), modelChoices(models, "", "Same", allowTyped = true).map { it.modelId })
        assertNull(modelChoices(models, "", null, allowTyped = true)[1].sub)
        assertEquals(listOf("gpt-a", "alph"), modelChoices(models, " alph ", "Same", allowTyped = true).map { it.modelId })
        assertEquals(listOf("beta"), modelChoices(models, "beta", "Same", allowTyped = true).map { it.modelId })
        assertTrue(modelChoices(models, "zzz", null, allowTyped = false).isEmpty())
    }

    @Test
    fun `home lines say what each part is doing`() {
        assertEquals("Spoken, text and drawn pages", answersSummary(true, AssistantVisualAnswers.TEMPLATES))
        assertEquals("ChatGPT memory, 7 files", memorySummary(synced = true, hasNotes = false, files = 7))
        assertEquals("Your notes", memorySummary(synced = false, hasNotes = true, files = 0))
        assertEquals("Nothing added to your questions", memorySummary(synced = false, hasNotes = false, files = 0))
        assertEquals("1 running, 2 to read", tasksSummary(1, 2, 5))
        assertEquals("5 saved", tasksSummary(0, 0, 5))
        assertEquals("2 reminders pending, 1 note", productivitySummary(notes = 1, reminders = 2))
    }

    @Test
    fun `ages and durations stay short`() {
        val now = 10L * 24 * 3_600_000
        assertEquals("just now", relativeAge(now - 20_000, now))
        assertEquals("just now", relativeAge(now + 60_000, now))
        assertEquals("4 min ago", relativeAge(now - 4 * 60_000, now))
        assertEquals("1 day ago", relativeAge(now - 30L * 3_600_000, now))
        assertEquals("45 s", durationLabel(45_000))
        assertEquals("2 min 30", durationLabel(150_000))
        assertEquals("3 min", durationLabel(180_000))
        assertEquals("1 h 05", durationLabel(3_900_000))
    }
}
