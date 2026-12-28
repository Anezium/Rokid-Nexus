package com.anezium.rokidbus.glasses

/**
 * The one place that knows the HUD's window stacking order.
 *
 * Accessibility overlay windows stack in the order they are added, so every
 * time a full-screen window is created — the launcher, a plugin surface — the
 * ambient layers above it have to be re-added or they end up buried. The
 * launcher panel in particular is opaque and top-anchored, exactly where the
 * notice band lives.
 *
 * This used to be each renderer's job to remember, and the notice was
 * forgotten: a band was covered by the launcher for the rest of its life even
 * though opening the launcher over a notice is explicitly supported. Adding a
 * third ambient layer (plan 012's activity) to that arrangement would have made
 * the same omission twice as likely, so the order lives here instead, in the
 * order it renders: ambient first, most interruptive last.
 */
internal object HudOverlayStack {
    /** The normal ambient layers, bottom first. */
    enum class Layer(val ensureOnTop: () -> Unit) {
        PIN(PinOverlayRenderer::ensureOnTop),
        ACTIVITY(ActivityOverlayRenderer::ensureOnTop),
        NOTICE(NoticeOverlayRenderer::ensureOnTop),
        POINTER(RemotePointerOverlayRenderer::ensureOnTop),
    }

    /**
     * Re-assert the ambient layers above a window that was just added.
     *
     * Call this immediately after adding any full-screen overlay window. Each
     * renderer no-ops when it has nothing on screen, so calling it
     * unconditionally is correct and cheap.
     */
    fun reassert() = order().forEach { it.ensureOnTop() }

    // A pageable notice can cover almost the entire display, including the bottom corners.
    private val visionOrder = listOf(Layer.ACTIVITY, Layer.NOTICE, Layer.PIN, Layer.POINTER)
    private fun order() = if (PinController.visionActive) visionOrder else Layer.entries

    /**
     * Re-assert only what belongs over [layer], whose own window was just added. An ambient window
     * comes and goes with its content, so it lands over layers that were already up.
     */
    fun raiseAbove(layer: Layer) {
        val layers = order()
        layers.drop(layers.indexOf(layer) + 1).forEach { it.ensureOnTop() }
    }
}
