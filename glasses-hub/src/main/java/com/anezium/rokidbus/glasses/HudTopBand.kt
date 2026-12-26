package com.anezium.rokidbus.glasses

import com.anezium.rokidbus.shared.PinSurfacePosition
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Which full-width band holds the top of the HUD, and what steps aside for it.
 *
 * Stacking order alone does not keep that row clean. The band is 92% of the display, 441 of 480
 * pixels, while a corner chip starts 12 dp from the edge, 18 pixels, so the chip's border shows
 * beside the band; and a chip taller than a two-line band shows under it. Whatever shares the
 * band's row is therefore not drawn until the band leaves. The bottom corners stay.
 *
 * Main thread only, like the renderers that report to it.
 */
internal object HudTopBand {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    var launcherShown = false
        set(value) {
            if (field == value) return
            field = value
            listeners.forEach { it() }
        }

    var noticeShown = false
        set(value) {
            if (field == value) return
            field = value
            listeners.forEach { it() }
        }

    var flareShown = false
        set(value) {
            if (field == value) return
            field = value
            listeners.forEach { it() }
        }

    fun observe(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    fun pinYields(corner: PinSurfacePosition): Boolean =
        (noticeShown || flareShown) && corner.isTop || launcherShown && corner == PinSurfacePosition.TOP_LEFT

    var headerPinWidthPx = 0
        set(value) {
            if (field == value) return
            field = value
            listeners.forEach { it() }
        }

    fun compactHeaderPin(corner: PinSurfacePosition, visionActive: Boolean, hasLines: Boolean): Boolean =
        launcherShown && !noticeShown && !flareShown && !hasLines &&
            (corner == PinSurfacePosition.TOP_RIGHT || visionActive)

    /**
     * A flare is itself drawn in the band's place, so it gives way to a notice whatever its
     * corner. A guidance island never does: part of a turn is worth more than a clean row.
     */
    fun islandYields(corner: PinSurfacePosition, flaring: Boolean, guided: Boolean): Boolean = when {
        flaring -> noticeShown
        guided -> false
        else -> (noticeShown || flareShown) && corner.isTop
    }

    private val PinSurfacePosition.isTop: Boolean
        get() = this == PinSurfacePosition.TOP_LEFT || this == PinSurfacePosition.TOP_RIGHT
}
