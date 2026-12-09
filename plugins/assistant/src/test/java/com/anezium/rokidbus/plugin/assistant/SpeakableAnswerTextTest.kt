package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SpeakableAnswerTextTest {
    @Test
    fun `parenthesised web citations are not spoken`() {
        assertEquals(
            "Paris will be sunny today.",
            speakableAnswerText(
                "Paris will be sunny today ([meteofrance.com](https://meteofrance.com/?utm_source=chatgpt.com)).",
            ),
        )
        assertEquals(
            "Both reports agree.",
            speakableAnswerText("Both reports agree ([a.com](https://a.com/x), [b.org](https://b.org/y))."),
        )
    }

    @Test
    fun `a meaningful link label is spoken without its url`() {
        assertEquals(
            "Read the release notes before updating.",
            speakableAnswerText("Read the [release notes](https://example.com/notes) before updating."),
        )
        assertEquals(
            "Tip: read the setup guide first.",
            speakableAnswerText("**Tip:** read the [setup guide](https://example.com/setup_(v2)) first."),
        )
    }

    @Test
    fun `numeric and image links are dropped whole`() {
        assertEquals(
            "Rust 1.80 is out.",
            speakableAnswerText("Rust 1.80 is out [1](https://blog.rust-lang.org/)."),
        )
        assertEquals("Sales rose.", speakableAnswerText("![chart](https://example.com/c.png) Sales rose."))
    }

    @Test
    fun `raw urls are never spoken`() {
        assertEquals(
            "Download it from. It is free.",
            speakableAnswerText("Download it from https://example.com/download. It is free."),
        )
        assertEquals("Visit today.", speakableAnswerText("Visit www.example.com today."))
        assertEquals("The docs explain it.", speakableAnswerText("The docs (https://example.com/docs) explain it."))
        assertEquals("See the notes.", speakableAnswerText("See the notes <https://example.com/notes>."))
    }

    @Test
    fun `footnote markers reference definitions and lenticular citations are dropped`() {
        assertEquals(
            "Rust 1.80 shipped in July.",
            speakableAnswerText(
                "Rust 1.80 shipped in July.[1][2]\n\n[1]: https://blog.rust-lang.org/\n[2]: https://example.com/rust",
            ),
        )
        assertEquals("It is sunny.", speakableAnswerText("It is sunny.【3†source】"))
    }

    @Test
    fun `a trailing sources section is not spoken`() {
        assertEquals(
            "It rains in Paris.",
            speakableAnswerText(
                "It rains in Paris.\n\n**Sources:**\n- [Météo-France](https://meteofrance.com)\n- BBC Weather",
            ),
        )
        assertEquals(
            "It rains in Paris.",
            speakableAnswerText("It rains in Paris.\nSource: https://www.bbc.com/weather"),
        )
    }

    @Test
    fun `workspace file citations retain their readable file name`() {
        val answer = "2 regions exceed North. citesales.pdf"

        assertEquals("2 regions exceed North. (sales.pdf)", stripCitationMarkup(answer))
        assertEquals("2 regions exceed North. (sales.pdf)", speakableAnswerText(answer))
    }

    @Test
    fun `sources do not swallow the following answer`() {
        assertEquals(
            "Avant.\n## À retenir\nGardez la sauvegarde.",
            speakableAnswerText("Avant.\n## Sources\n- https://example.com\n## À retenir\nGardez la sauvegarde."),
        )
        val plain = "Avant.\nSource: le fichier local est corrompu.\nRedémarrez."
        assertEquals(plain, speakableAnswerText(plain))
        assertEquals(
            "La pluie continue.",
            speakableAnswerText("La pluie continue.\nRéférences :\n- Bulletin météo\n- [Météo](https://example.com)"),
        )
        assertEquals("", speakableAnswerText("## Sources\n- [Guide](https://example.com)"))
    }

    @Test
    fun `reference links resolved from web definitions keep useful labels`() {
        assertEquals(
            "Lire le guide.",
            speakableAnswerText("Lire [le guide][Docs].\n[docs]: <https://example.com>"),
        )
        assertEquals(
            "Il pleut.",
            speakableAnswerText("Il pleut.[1][source]\n[source]: https://example.com"),
        )
    }

    @Test
    fun `titles in links and parentheses in urls are not spoken`() {
        assertEquals(
            "Lire le guide ou continuer.",
            speakableAnswerText("Lire [le guide](https://example.com/docs \"Le titre\") ou continuer."),
        )
        assertEquals(
            "En savoir plus.",
            speakableAnswerText("En savoir plus https://en.wikipedia.org/wiki/Mercury_(planet)."),
        )
    }

    @Test
    fun `displayed and stored text keep links and urls`() {
        val answer = "Paris will be sunny ([meteofrance.com](https://meteofrance.com/)). More: https://example.com"

        assertEquals(answer, stripHudMarkdown(stripCitationMarkup(answer)))
        assertEquals("Paris will be sunny. More:", speakableAnswerText(answer))
    }

    @Test
    fun `text without sources is spoken unchanged`() {
        val plain = "Timer set for 1 minute (about 60 seconds)."
        assertSame(plain, stripSpokenSources(plain))
        assertEquals(plain, speakableAnswerText(plain))
        assertEquals("Pick option [A] or [B].", speakableAnswerText("Pick option [A] or [B]."))
        assertEquals("Sources say the deal is off.", speakableAnswerText("Sources say the deal is off."))
        assertEquals("Tapez array[1].", speakableAnswerText("Tapez array[1]."))
        assertEquals("Valeurs: [1, 2, 3].", speakableAnswerText("Valeurs: [1, 2, 3]."))
        assertEquals(
            "Tapez array[1] ou run(). Valeurs: [1, 2, 3].",
            speakableAnswerText("Tapez array[1] ou run(). Valeurs: [1, 2, 3]. https://example.com"),
        )
    }
}
