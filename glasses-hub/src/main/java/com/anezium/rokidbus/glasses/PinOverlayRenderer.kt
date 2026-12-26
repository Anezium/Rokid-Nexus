package com.anezium.rokidbus.glasses

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.glasses.page.OverflowLineView
import com.anezium.rokidbus.glasses.page.PageStyle
import com.anezium.rokidbus.shared.PinSurfaceEmphasis
import com.anezium.rokidbus.shared.PinSurfacePosition
import com.anezium.rokidbus.shared.PinSurfaceSize
import kotlin.math.ceil

object PinOverlayRenderer {
    private var service: AccessibilityService? = null
    private var windowManager: WindowManager? = null
    private var root: PinPanelView? = null
    private var params: WindowManager.LayoutParams? = null
    private var unsubscribe: (() -> Unit)? = null
    private var insetUnsubscribe: (() -> Unit)? = null
    private var bandUnsubscribe: (() -> Unit)? = null
    private var currentPin: NexusPinSurface? = null
    private var hudTopInsetDp = 0
    private var publishingWidth = false

    fun onServiceConnected(service: AccessibilityService) {
        this.service = service
        windowManager = service.getSystemService(WindowManager::class.java)
        insetUnsubscribe?.invoke()
        insetUnsubscribe = HudTopInset.observe(service, ::applyHudTopInset)
        bandUnsubscribe?.invoke()
        bandUnsubscribe = HudTopBand.observe { if (!publishingWidth) yieldToBand() }
        unsubscribe?.invoke()
        unsubscribe = PinController.observe(::render)
    }

    fun onServiceDestroyed(service: AccessibilityService) {
        if (this.service !== service) return
        VisionStreamController.cueLost()
        unsubscribe?.invoke()
        unsubscribe = null
        insetUnsubscribe?.invoke()
        insetUnsubscribe = null
        bandUnsubscribe?.invoke()
        bandUnsubscribe = null
        hide()
        this.service = null
        windowManager = null
    }

    internal fun cueVisible() = PinController.visionActive && root?.isShown == true &&
        service?.getSystemService(PowerManager::class.java)?.isInteractive == true

    fun ensureOnTop() {
        val manager = windowManager ?: return
        val currentRoot = root ?: return
        val currentParams = params ?: return
        runCatching {
            manager.removeView(currentRoot)
            manager.addView(currentRoot, currentParams)
        }.onFailure { logError("Pin overlay z-order refresh failed", it) }
    }

    private fun render(pin: NexusPinSurface?) {
        if (pin == null) {
            hide()
            return
        }
        val activeService = service ?: return
        val manager = windowManager
            ?: activeService.getSystemService(WindowManager::class.java)
            ?: return
        val restack = params?.let { keepsScreenOn(it) != PinController.visionActive } == true
        currentPin = pin
        if (root == null) PinPanelView(activeService).also { next ->
            val nextParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT,
            )
            applyPosition(nextParams, pin.content.position, activeService, compact(pin))
            if (runCatching { manager.addView(next, nextParams) }.isFailure) return
            root = next
            params = nextParams
            HudOverlayStack.raiseAbove(HudOverlayStack.Layer.PIN)
        }
        yieldToBand()
        if (restack) HudOverlayStack.reassert()
    }

    /** The width [pin] is drawn at, for the activity island that shares its row. */
    internal fun drawnWidthPx(context: Context, pin: NexusPinSurface): Int {
        val view = PinPanelView(context).apply { render(pin) }
        view.measure(
            View.MeasureSpec.makeMeasureSpec(context.resources.displayMetrics.widthPixels, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return view.measuredWidth
    }

    private fun compact(pin: NexusPinSurface) = HudTopBand.compactHeaderPin(
        pin.content.position, PinController.visionActive,
    )

    private fun yieldToBand() {
        val pin = currentPin ?: return
        val currentRoot = root ?: return
        val compact = compact(pin)
        currentRoot.render(pin, compact)
        currentRoot.visibility = if (!PinController.visionActive && HudTopBand.pinYields(pin.content.position)) View.INVISIBLE else View.VISIBLE
        updatePosition()
        val width = if (compact) {
            currentRoot.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(PageStyle.HEADER_HEIGHT_PX, View.MeasureSpec.EXACTLY),
            )
            currentRoot.measuredWidth
        } else 0
        publishingWidth = true
        try {
            HudTopBand.headerPinWidthPx = width
        } finally {
            publishingWidth = false
        }
    }

    private fun hide() {
        val currentRoot = root
        if (currentRoot != null) {
            runCatching { windowManager?.removeView(currentRoot) }
            currentRoot.render(null)
        }
        root = null
        params = null
        currentPin = null
        HudTopBand.headerPinWidthPx = 0
    }

    private fun applyHudTopInset(value: Int) {
        hudTopInsetDp = HudTopInset.sanitize(value)
        updatePosition()
    }

    private fun updatePosition() {
        val activeService = service ?: return
        val currentRoot = root ?: return
        val currentParams = params ?: return
        val pin = currentPin ?: return
        applyPosition(currentParams, pin.content.position, activeService, compact(pin))
        runCatching { windowManager?.updateViewLayout(currentRoot, currentParams) }
    }

    private fun keepsScreenOn(params: WindowManager.LayoutParams) =
        params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0

    private fun applyPosition(
        params: WindowManager.LayoutParams,
        corner: PinSurfacePosition,
        context: Context,
        compact: Boolean,
    ) {
        val keepOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        params.flags = if (PinController.visionActive) params.flags or keepOn else params.flags and keepOn.inv()
        params.height = if (compact) PageStyle.HEADER_HEIGHT_PX else WindowManager.LayoutParams.WRAP_CONTENT
        if (compact) {
            params.gravity = Gravity.TOP or Gravity.END
            params.x = PageStyle.TEXT_SIDE_PX
            params.y = BusTheme.dp(context, hudTopInsetDp)
            return
        }
        val position = if (PinController.visionActive) PinSurfacePosition.BOTTOM_RIGHT else corner
        params.gravity = when (position) {
            PinSurfacePosition.TOP_LEFT -> Gravity.TOP or Gravity.START
            PinSurfacePosition.TOP_RIGHT -> Gravity.TOP or Gravity.END
            PinSurfacePosition.BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.START
            PinSurfacePosition.BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.END
        }
        params.x = BusTheme.dp(context, EDGE_MARGIN_DP)
        params.y = BusTheme.dp(
            context,
            EDGE_MARGIN_DP + if (
                position == PinSurfacePosition.TOP_LEFT ||
                position == PinSurfacePosition.TOP_RIGHT
            ) {
                hudTopInsetDp
            } else {
                0
            },
        )
    }

    /**
     * The shared medium chip geometry. Activities instantiate this same view;
     * the pin renderer continues to use it with no leading glyph.
     */
    internal class PinPanelView(
        context: Context,
        /** An activity's chip moves a title wider than its line; a pin's title is a plain row. */
        movingTitle: OverflowLineView? = null,
    ) : LinearLayout(context) {
        private val title = row(bold = true, view = movingTitle ?: TextView(context))
        /**
         * An activity's measure, stacked under the title beside the glyph, in
         * the room the glyph leaves there. Pins never use it.
         */
        private val subtitle = row().apply {
            setTextColor(BusTheme.phosphor)
            visibility = View.GONE
        }
        private val glyph = ImageView(context).apply { visibility = View.GONE }
        private val lines = List(MAX_LINE_SLOTS) { row() }

        private val chipBackground: Drawable
        private val dot by lazy {
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(BusTheme.phosphor)
                setBounds(0, 0, 6, 6)
            }
        }

        init {
            orientation = VERTICAL
            val horizontalPadding = BusTheme.dp(context, 8)
            val verticalPadding = BusTheme.dp(context, 6)
            setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                // Pure black: the additive AR optics emit nothing for black, so
                // the panel reads as transparent and only the border and text show.
                setColor(0xFF000000.toInt())
                setStroke(BusTheme.dp(context, 1), BusTheme.hairline)
                cornerRadius = BusTheme.dp(context, 7).toFloat()
            }
            chipBackground = background
            addView(
                LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        glyph,
                        LayoutParams(
                            BusTheme.dp(context, GLYPH_SIZE_DP),
                            BusTheme.dp(context, GLYPH_SIZE_DP),
                        ).apply { marginEnd = BusTheme.dp(context, 6) },
                    )
                    addView(
                        LinearLayout(context).apply {
                            orientation = VERTICAL
                            addView(title, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                            addView(subtitle, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                        },
                        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
                    )
                },
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
            )
            lines.forEachIndexed { index, line ->
                addView(
                    line,
                    LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        topMargin = BusTheme.dp(context, if (index == 0) 3 else 1)
                    },
                )
            }
        }

        /**
         * The narrowest an activity's chip, its glyph beside the title over the measure, keeps its
         * text: the title line still shows one character at [size].
         */
        fun minStackedWidthPx(size: PinSurfaceSize): Int {
            val titleSp = if (size == PinSurfaceSize.MEDIUM) MEDIUM_TITLE_SP else SMALL_TITLE_SP
            val titlePaint = TextPaint(title.paint).apply {
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, titleSp, resources.displayMetrics)
            }
            return paddingLeft + paddingRight + BusTheme.dp(context, GLYPH_SIZE_DP) + BusTheme.dp(context, 6) +
                ceil(titlePaint.measureText("M")).toInt()
        }

        fun render(pin: NexusPinSurface?, compact: Boolean = false) {
            val content = pin?.content
            if (compact) {
                background = null
                setPadding(0, 0, 0, 0)
                gravity = Gravity.CENTER_VERTICAL
                title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 12f)
                title.letterSpacing = 0.06f
                title.maxWidth = PageStyle.WIDTH_PX / 2
                title.setCompoundDrawables(dot, null, null, null)
                title.compoundDrawablePadding = 7
                title.text = content?.title?.takeIf(String::isNotBlank) ?: content?.lines?.firstOrNull()?.text
                title.visibility = View.VISIBLE
                subtitle.visibility = View.GONE
                lines.forEach { it.visibility = View.GONE }
                return
            }
            if (background == null) {
                background = chipBackground
                val x = BusTheme.dp(context, 8)
                val y = BusTheme.dp(context, 6)
                setPadding(x, y, x, y)
                gravity = Gravity.TOP or Gravity.START
                title.letterSpacing = 0f
            }
            render(
                titleText = content?.title,
                lineContent = content?.lines.orEmpty(),
                size = content?.size ?: PinSurfaceSize.SMALL,
                leadingGlyph = null,
            )
        }

        fun render(
            titleText: String?,
            lineContent: List<com.anezium.rokidbus.shared.PinSurfaceLine>,
            size: PinSurfaceSize,
            leadingGlyph: Drawable?,
            subtitleText: String? = null,
            /** An activity's chip beside another occupant of its row stays inside this width. */
            widthBudgetPx: Int? = null,
        ) {
            val medium = size == PinSurfaceSize.MEDIUM
            val fractionPx = (
                resources.displayMetrics.widthPixels *
                    if (medium) MEDIUM_SCREEN_WIDTH_FRACTION else SMALL_SCREEN_WIDTH_FRACTION
                ).toInt()
            val maxWidthPx = widthBudgetPx?.let { (it - paddingLeft - paddingRight).coerceIn(0, fractionPx) } ?: fractionPx
            // With a subtitle the glyph stands beside both rows; without one it
            // stays the title's compound drawable, exactly as pins always drew.
            val stacked = leadingGlyph != null && !subtitleText.isNullOrEmpty()
            val besideGlyphPx = if (stacked && widthBudgetPx != null) {
                (maxWidthPx - BusTheme.dp(context, GLYPH_SIZE_DP) - BusTheme.dp(context, 6)).coerceAtLeast(0)
            } else {
                maxWidthPx
            }

            title.textSize = if (medium) MEDIUM_TITLE_SP else SMALL_TITLE_SP
            title.maxWidth = besideGlyphPx
            title.text = titleText.orEmpty()
            title.visibility = visibleIf(!titleText.isNullOrEmpty())
            if (stacked) {
                title.compoundDrawablePadding = 0
                title.setCompoundDrawables(null, null, null, null)
                glyph.setImageDrawable(leadingGlyph)
                glyph.visibility = View.VISIBLE
            } else {
                glyph.setImageDrawable(null)
                glyph.visibility = View.GONE
                leadingGlyph?.setBounds(
                    0,
                    0,
                    BusTheme.dp(context, GLYPH_SIZE_DP),
                    BusTheme.dp(context, GLYPH_SIZE_DP),
                )
                title.compoundDrawablePadding = if (leadingGlyph == null) 0 else BusTheme.dp(context, 6)
                title.setCompoundDrawables(leadingGlyph, null, null, null)
            }
            subtitle.textSize = if (medium) MEDIUM_LINE_SP else SMALL_LINE_SP
            subtitle.maxWidth = besideGlyphPx
            subtitle.text = subtitleText.orEmpty()
            subtitle.visibility = visibleIf(stacked)

            lines.forEachIndexed { index, view ->
                val line = lineContent.getOrNull(index)?.takeIf { index < size.maxLines }
                view.textSize = if (medium) MEDIUM_LINE_SP else SMALL_LINE_SP
                view.maxWidth = maxWidthPx
                view.setTextColor(
                    if (line?.emphasis == PinSurfaceEmphasis.BRIGHT) BusTheme.phosphor else BusTheme.muted,
                )
                view.text = line?.text.orEmpty()
                view.visibility = visibleIf(!line?.text.isNullOrEmpty())
            }
        }

        private fun row(bold: Boolean = false, view: TextView = TextView(context)) =
            view.apply {
                setTextColor(if (bold) BusTheme.phosphor else BusTheme.muted)
                typeface = Typeface.create(
                    Typeface.MONOSPACE,
                    if (bold) Typeface.BOLD else Typeface.NORMAL,
                )
                includeFontPadding = false
                isSingleLine = true
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

        private fun visibleIf(visible: Boolean): Int =
            if (visible) View.VISIBLE else View.GONE
    }

    private const val EDGE_MARGIN_DP = 12
    private const val MAX_LINE_SLOTS = 3
    private const val SMALL_TITLE_SP = 13f
    private const val SMALL_LINE_SP = 11f
    private const val SMALL_SCREEN_WIDTH_FRACTION = 0.45f
    private const val MEDIUM_TITLE_SP = 15f
    private const val MEDIUM_LINE_SP = 12f
    private const val MEDIUM_SCREEN_WIDTH_FRACTION = 0.60f
    private const val GLYPH_SIZE_DP = 32
}
