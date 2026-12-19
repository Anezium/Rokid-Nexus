package com.anezium.rokidbus.plugin.nav

import com.anezium.rokidbus.client.plugin.NexusGuidanceGlyphs
import com.anezium.rokidbus.shared.ActivitySurfaceContract

/**
 * Google Maps' guidance notification, in its two shapes.
 *
 * Turn-by-turn (walking, driving; category `navigation`, ongoing,
 * `ProgressStyle` on Android 16):
 *
 *     title     "80 m · Prendre à droite sur Rue de Rivoli"
 *     subText   "Arrivée à 22:50"
 *     shortCriticalText "80 m"
 *     progress  metres travelled of progressMax
 *
 * The maneuver itself is only a bitmap, so the arrow comes from the
 * instruction's words. Progress is left out: it is the share of the whole
 * route walked, which sits near zero for most of a walk and drew only the
 * bar's empty rail, a faint line under the guidance on the glasses.
 *
 * Transit guidance ("Démarrer" on a public-transport route) fills the same
 * notification differently, and only a few seconds after it first posts it
 * empty:
 *
 *     walk   title "Marchez 3 min (250 m)"   text "Châtelet · Départ à 17:36"
 *            shortCriticalText "3 min"
 *     board  title "Prenez la ligne 2345"    text "Porte d'Orléans · Départ à 17:48"
 *            shortCriticalText "17:48"
 *     every step subText "Arrivée à 18:51"
 *
 * In Korean, Maps' own `ko` strings put the verb last: "도보 3분(250m)",
 * "470 탑승", "정류장 3개", "곧 <stop>에서 하차", "18:51 도착". Korea has
 * no turn-by-turn guidance in Maps, so transit is the shape that matters
 * there.
 *
 * Its text line is what tells the two apart: turn-by-turn leaves it empty.
 * Anything that is not a navigation notification with guidance in it yields
 * null: Navigation shows nothing rather than a wrong street.
 */
internal object GoogleMapsParser {
    private const val SEPARATOR = " · "
    private const val IMMINENT_METRES = 40.0

    fun parse(raw: NavNotification, labels: NavLabels = NavLabels()): NavGuidance? {
        val notification = raw.withPlainSpaces()
        if (notification.packageName != NavSource.GOOGLE_MAPS.packageName) return null
        if (notification.category != CATEGORY_NAVIGATION || !notification.ongoing) return null
        val title = notification.title?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (!notification.text.isNullOrBlank()) return transit(notification, title, labels)

        val leading = title.substringBefore(SEPARATOR, missingDelimiterValue = "").trim()
        val distance = leading.takeIf(NavText::isDistance)
            ?: notification.shortCriticalText?.trim()?.takeIf(NavText::isDistance)
        val instruction = (if (leading.isNotEmpty()) title.substringAfter(SEPARATOR) else title)
            .trim()
            .takeIf(String::isNotEmpty)
            ?: return null

        val glyph = NavText.maneuverGlyph(instruction)
        val arrived = glyph == NexusGuidanceGlyphs.ARRIVE && distance == null
        // Before the first maneuver ("Aller vers <street>") Maps gives no
        // distance. Its own verb leads then; keeping the previous step on
        // screen would show a turn that is no longer the instruction.
        val phrase = NavText.maneuverPhrase(instruction)
        val primary = when {
            distance != null -> distance
            arrived -> labels.arrived
            glyph != NavText.ROUTE_GLYPH && phrase.length <= ActivitySurfaceContract.MAX_PRIMARY_CHARS -> phrase
            else -> return null
        }
        val street = notification.nowBarSecondary?.trim()?.takeIf { it.isNotEmpty() && it != distance }
            ?: NavText.street(instruction)
        val secondary = NavText.fit(street ?: instruction, ActivitySurfaceContract.MAX_SECONDARY_CHARS)
        // The street is already the second line; the detail keeps the words of
        // the maneuver the arrow stands for.
        val detail = if (street != null && phrase != primary) {
            listOf(NavText.fit(phrase, ActivitySurfaceContract.MAX_DETAIL_CHARS))
        } else {
            emptyList()
        }
        val metres = NavText.metres(distance)
        return NavGuidance(
            source = NavSource.GOOGLE_MAPS,
            glyph = glyph,
            primary = NavText.fit(primary, ActivitySurfaceContract.MAX_PRIMARY_CHARS),
            secondary = secondary,
            street = street ?: instruction,
            eta = NavText.clock(notification.subText),
            detail = detail,
            stepKey = "${NavSource.GOOGLE_MAPS.name}|$glyph|${NavText.fold(instruction)}",
            imminent = !arrived && metres != null && metres <= IMMINENT_METRES &&
                glyph != NexusGuidanceGlyphs.STRAIGHT && glyph != NavText.ROUTE_GLYPH,
            arrived = arrived,
            instruction = instruction,
        )
    }

    /**
     * One transit step. The walking and boarding legs have been seen on a
     * device; the ride is read from the same fields with the words transit
     * apps use ("3 arrêts", "bus 38", "RER D"), and a step none of them
     * matches still shows Maps' own words under the neutral route mark.
     */
    private fun transit(notification: NavNotification, title: String, labels: NavLabels): NavGuidance? {
        val parts = notification.text.orEmpty().split(SEPARATOR).map(String::trim).filter(String::isNotEmpty)
        val place = parts.firstOrNull()
        val folded = NavText.fold(title)
        val context = NavText.fold(listOf(title, notification.text.orEmpty()).joinToString(" "))
        val stops = TRANSIT_STOPS.find(title) ?: TRANSIT_STOPS_KO.find(title)
        val nextStop = NEXT_STOP.any(folded::contains)
        val arrived = TRANSIT_ARRIVED.any(folded::contains)
        val boarding = TRANSIT_BOARD.any(folded::startsWith) || TRANSIT_BOARD_KO.containsMatchIn(title)
        val line = transitLine(context) ?: TRANSIT_BOARD_KO.find(title)?.groupValues?.get(1)?.trim()
        val glyph = when {
            arrived -> NexusGuidanceGlyphs.ARRIVE
            TRANSIT_WALK.any(folded::startsWith) || folded.contains("도보") -> NexusGuidanceGlyphs.WALK
            else -> transitVehicle(context) ?: line?.let(::vehicleOfLine) ?: NavText.ROUTE_GLYPH
        }
        val short = notification.shortCriticalText?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= ActivitySurfaceContract.MAX_PRIMARY_CHARS }
        val primary = when {
            arrived -> labels.arrived
            stops != null -> stops.value
            short != null -> short
            else -> MINUTES.find(title)?.value ?: return null
        }
        val walkDistance = PARENTHESISED_DISTANCE.find(title)?.groupValues?.get(1)?.takeIf(NavText::isDistance)
        val secondary = place ?: title
        // "Départ à 17:48" says again what a departure time in first place says.
        val rest = parts.drop(1).filterNot { primary in it }
        // The walk's distance is its measure: "3 min - 250 m" expanded, "250 m"
        // under "3 min" in the chip, and the stop keeps the second line.
        val measure = walkDistance?.takeIf { glyph == NexusGuidanceGlyphs.WALK && it.length <= ActivitySurfaceContract.MAX_MEASURE_CHARS }
        val detail = (rest + listOfNotNull(walkDistance.takeIf { measure == null }, title.takeIf { boarding }))
            .ifEmpty { listOf(title).takeIf { place != null }.orEmpty() }
            .take(ActivitySurfaceContract.MAX_DETAIL_LINES)
            .map { NavText.fit(it, ActivitySurfaceContract.MAX_DETAIL_CHARS) }
        val badge = line?.takeIf { it.length <= ActivitySurfaceContract.MAX_BADGE_CHARS }
        val remaining = stops?.groupValues?.get(1)?.toIntOrNull()
        return NavGuidance(
            source = NavSource.GOOGLE_MAPS,
            glyph = glyph,
            primary = NavText.fit(primary, ActivitySurfaceContract.MAX_PRIMARY_CHARS),
            secondary = NavText.fit(secondary, ActivitySurfaceContract.MAX_SECONDARY_CHARS),
            street = secondary,
            eta = NavText.clock(notification.subText),
            detail = detail,
            badge = badge.takeIf { glyph != NexusGuidanceGlyphs.WALK },
            measure = measure,
            // Minutes and metres tick down within one step; the step is the
            // kind of leg and where it leads.
            stepKey = "${NavSource.GOOGLE_MAPS.name}|transit|$glyph|${NavText.fold(place ?: title.replace(DIGITS, ""))}",
            imminent = nextStop || remaining == 1,
            arrived = arrived,
            instruction = listOfNotNull(title, notification.text).joinToString(" · "),
        )
    }

    private fun transitVehicle(context: String): String? = when {
        TRANSIT_TRAIN_WORD.containsMatchIn(context) -> NexusGuidanceGlyphs.TRAIN
        TRANSIT_METRO_WORD.containsMatchIn(context) -> NexusGuidanceGlyphs.METRO
        TRANSIT_TRAM_WORD.containsMatchIn(context) -> NexusGuidanceGlyphs.TRAM
        TRANSIT_BUS_WORD.containsMatchIn(context) -> NexusGuidanceGlyphs.BUS
        // Hangul has no \b around it in Java; these match anywhere.
        TRANSIT_TRAIN_KO.containsMatchIn(context) -> NexusGuidanceGlyphs.TRAIN
        TRANSIT_METRO_KO.containsMatchIn(context) -> NexusGuidanceGlyphs.METRO
        context.contains("트램") -> NexusGuidanceGlyphs.TRAM
        context.contains("버스") -> NexusGuidanceGlyphs.BUS
        else -> null
    }

    /**
     * Maps names a line without its mode ("Prenez la ligne 2345"). Only the
     * unambiguous shapes get a vehicle: RER letters, T and M prefixes, and bus
     * numbers too long for a metro or tram. "Ligne 4" keeps the route mark.
     */
    private fun vehicleOfLine(line: String): String? {
        val plain = line.lowercase()
        return when {
            LINE_RER_LETTER.matches(plain) -> NexusGuidanceGlyphs.TRAIN
            LINE_TRAM_CODE.matches(plain) -> NexusGuidanceGlyphs.TRAM
            LINE_METRO_CODE.matches(plain) -> NexusGuidanceGlyphs.METRO
            plain.endsWith("호선") -> NexusGuidanceGlyphs.METRO
            LINE_BUS_LONG.matches(plain) || LINE_BUS_HYPHEN.matches(plain) -> NexusGuidanceGlyphs.BUS
            else -> null
        }
    }

    /** "bus 38", "RER D", "ligne 4", "tram T3a" -> the line's own name. */
    private fun transitLine(context: String): String? =
        LINE.find(context)?.groupValues?.get(2)?.uppercase()

    private const val CATEGORY_NAVIGATION = "navigation"
    private val TRANSIT_TRAIN_WORD = Regex("""\b(rer|train|transilien|ter)\b""")
    private val TRANSIT_METRO_WORD = Regex("""\b(metro|m\d{1,2})\b""")
    private val TRANSIT_TRAM_WORD = Regex("""\btram(way)?\b""")
    private val TRANSIT_BUS_WORD = Regex("""\b(bus|autobus|noctilien)\b""")
    private val TRANSIT_TRAIN_KO = Regex("""ktx|itx|srt|기차|열차""")
    private val TRANSIT_METRO_KO = Regex("""지하철|호선""")
    private val LINE_RER_LETTER = Regex("""^[a-e]$""")
    private val LINE_TRAM_CODE = Regex("""^t\d{1,2}[a-z]?$""")
    private val LINE_METRO_CODE = Regex("""^m\d{1,2}$""")
    private val LINE_BUS_LONG = Regex("""^\d{3,4}[a-z]?$""")
    private val LINE_BUS_HYPHEN = Regex("""^\d+-\d+$""")
    private val TRANSIT_STOPS = Regex("""(\d+)\s+(arr[êe]ts?|stops?)\b""", RegexOption.IGNORE_CASE)
    private val TRANSIT_STOPS_KO = Regex("""정류장\s*(\d+)\s*개""")
    private val NEXT_STOP = listOf("prochain arret", "next stop", "다음 경유지", "다음 역", "곧 ")
    private val TRANSIT_ARRIVED = listOf("vous etes arrive", "you have arrived", "you've arrived", "도착했습니다")
    private val TRANSIT_WALK = listOf("marchez", "marcher", "walk")
    private val TRANSIT_BOARD = listOf("prenez", "montez", "take ", "board")
    /** "470 탑승", "2호선(으)로 환승": the line comes first. */
    private val TRANSIT_BOARD_KO = Regex("""^(.+?)\s*(?:\(으\)로)?\s*(?:탑승|환승)$""")
    private val MINUTES = Regex("""\d+\s?(?:min|분)""")
    private val PARENTHESISED_DISTANCE = Regex("""\(([^)]+)\)""")
    private val DIGITS = Regex("""\d+""")
    private val LINE = Regex("""\b(bus|rer|ligne|line|metro|tram)\s+([a-z]?\d{1,4}[a-z]?|[a-z])\b""")
}
