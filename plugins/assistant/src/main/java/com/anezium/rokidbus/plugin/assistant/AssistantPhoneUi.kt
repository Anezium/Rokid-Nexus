package com.anezium.rokidbus.plugin.assistant

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

import com.anezium.rokidbus.client.ui.NexusUi

/** Screens, grouped rows and dialogs shared by the Assistant phone pages. */
internal object AssistantPhoneUi {
    private const val WELL = 0xFF080D09.toInt()
    private const val SEGMENT_ON = 0xFF173322.toInt()
    private const val HUD_LINE = 0xFF27402F.toInt()
    private const val LABEL_INK = 0xFF6F8C79.toInt()
    private const val TRACK_OFF = 0xFF2B4033.toInt()

    val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    // ---------------------------------------------------------------- screens

    /** The column of a page: every direct child sits 12 dp below the previous one. */
    fun column(context: Context): LinearLayout =
        NexusUi.contentColumn(context, horizontalDp = 20, bottomDp = 34).apply {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = gapDrawable(context, 12)
        }

    /** A vertical host whose content is swapped in place, so the page keeps its scroll. */
    fun slot(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        dividerDrawable = gapDrawable(context, 12)
    }

    fun setPage(activity: Activity, header: View, content: LinearLayout, bar: View? = null): ScrollView {
        activity.window.statusBarColor = NexusUi.BG
        activity.window.navigationBarColor = NexusUi.BG
        val scroll = NexusUi.screen(activity, content)
        activity.setContentView(
            NexusUi.fixedRoot(activity).apply {
                addView(header, NexusUi.block())
                addView(hairline(activity, NexusUi.LINE))
                addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                if (bar != null) {
                    addView(hairline(activity, NexusUi.LINE))
                    addView(bar, NexusUi.block())
                }
            },
        )
        return scroll
    }

    fun backHeader(activity: Activity, title: String): LinearLayout = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(12), dp(20), dp(12))
        addView(NexusUi.backButton(activity) { activity.finish() })
        addView(headline(activity, title), weighted())
    }

    fun headline(context: Context, label: String): TextView = TextView(context).apply {
        text = label
        textSize = 20f
        typeface = medium
        setTextColor(NexusUi.INK)
        isAccessibilityHeading = true
    }

    fun label(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        typeface = Typeface.MONOSPACE
        includeFontPadding = false
        setTextColor(LABEL_INK)
        setPadding(dp(2), dp(14), 0, 0)
        isAccessibilityHeading = true
    }

    fun hint(context: Context, text: String): TextView = NexusUi.cardBody(context, text)

    // ------------------------------------------------------------------ rows

    /** One rounded card of rows; a hidden row takes its separator with it. */
    fun group(context: Context, vararg rows: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = NexusUi.bordered(context, NexusUi.CARD, NexusUi.LINE, 14)
        clipToOutline = true
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        dividerDrawable = GradientDrawable().apply {
            setColor(NexusUi.LINE2)
            setSize(0, dp(1))
        }
        rows.forEach { addView(it, NexusUi.block()) }
    }

    /** Title, optional line under it, optional value and chevron on the right. */
    class Row(context: Context) : LinearLayout(context) {
        val title: TextView = NexusUi.rowTitle(context, "").apply { typeface = medium }
        val sub: TextView = NexusUi.cardBody(context, "").apply { visibility = View.GONE }
        private val value: TextView = NexusUi.cardBody(context, "").apply {
            visibility = View.GONE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(170)
            gravity = Gravity.END
        }
        val leading = FrameLayout(context).apply { visibility = View.GONE }
        val trailing = FrameLayout(context).apply { visibility = View.GONE }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            addView(leading, wrap().apply { marginEnd = dp(12) })
            addView(
                LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(title, NexusUi.block())
                    addView(sub, NexusUi.block())
                },
                weighted(),
            )
            addView(value, wrap().apply { marginStart = dp(12) })
            addView(trailing, wrap().apply { marginStart = dp(12) })
        }

        fun sub(text: String?) = apply { sub.showText(text) }

        fun value(text: String?, color: Int = NexusUi.INK2) = apply {
            value.showText(text)
            value.setTextColor(color)
        }

        fun leading(view: View, sizeDp: Int) = apply { leading.fill(view, dp(sizeDp)) }

        fun trailing(view: View, sizeDp: Int? = null) = apply {
            trailing.fill(view, sizeDp?.let { dp(it) } ?: ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        fun opens(onClick: () -> Unit) = apply {
            trailing(NexusUi.chevron(context))
            onTap(onClick)
        }

        fun onTap(onClick: () -> Unit) = apply {
            background = NexusUi.pressed(context, Color.TRANSPARENT, 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        private fun TextView.showText(value: String?) {
            text = value.orEmpty()
            visibility = if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

        private fun FrameLayout.fill(view: View, size: Int) {
            removeAllViews()
            addView(view, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
            visibility = View.VISIBLE
        }
    }

    fun row(context: Context, title: String, sub: String? = null): Row =
        Row(context).apply { this.title.text = title }.sub(sub)

    fun navRow(context: Context, title: String, sub: String? = null, value: String? = null, onClick: () -> Unit): Row =
        row(context, title, sub).value(value).opens(onClick)

    /** A row that is itself the button, in the accent colour. */
    fun actionRow(context: Context, title: String, onClick: () -> Unit): Row =
        row(context, title).onTap(onClick).apply {
            this.title.setTextColor(NexusUi.GREEN)
            accessibilityDelegate = roleDelegate(android.widget.Button::class.java)
        }

    /** A row that names a thing and its state, with the one thing to do about it on the right. */
    fun launchRow(context: Context, title: String, sub: String, action: String?, onClick: () -> Unit): Row =
        row(context, title, sub).apply {
            if (action != null) {
                trailing(NexusUi.pillButton(context, action).apply {
                    letterSpacing = 0.02f
                    setOnClickListener { onClick() }
                })
            }
        }

    /** One of the equal buttons across the bottom of a card. */
    fun tileButton(context: Context, onClick: () -> Unit): TextView =
        NexusUi.textButton(context, "").apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = context.px(48)
            minimumHeight = context.px(48)
            setPadding(context.px(6), 0, context.px(6), 0)
            background = NexusUi.pressedBordered(context, WELL, 10)
            setOnClickListener { onClick() }
        }

    /**
     * The running Live session. One card is kept and re-rendered, so a state that changes under
     * the wearer's finger never takes away the button they are pressing.
     */
    class LiveCard(context: Context, private val command: (String) -> Unit) {
        private val dot = dot(context)
        private val state = NexusUi.rowTitle(context, "").apply {
            typeface = medium
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        private val detail = NexusUi.cardBody(context, "")
        private var voiceAction = ""
        private val voice = tileButton(context) { command(voiceAction) }
        private var cameraAction = "live-see"
        private val photo = tileButton(context) { command(cameraAction) }
        private val stop = tileButton(context) { command("live-end") }.apply {
            text = "Stop Live"
            setTextColor(NexusUi.DANGER)
        }
        val view: LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = NexusUi.bordered(context, NexusUi.CARD, HUD_LINE, 14)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(
                LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(10) })
                    addView(state, weighted())
                },
                NexusUi.block(),
            )
            addView(detail, NexusUi.block().apply { topMargin = dp(2) })
            addView(
                LinearLayout(context).apply {
                    showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
                    dividerDrawable = gapDrawable(context, 8)
                    listOf(voice, photo, stop).forEach { addView(it, weighted()) }
                },
                NexusUi.block().apply { topMargin = dp(14) },
            )
        }

        fun render(status: LiveStatus) {
            val muted = status.state == LiveState.MUTED
            val connecting = status.state == LiveState.CONNECTING
            NexusUi.setDotColor(dot, if (muted || connecting) NexusUi.AMBER else NexusUi.GREEN)
            state.showIfChanged("Live · ${status.state.title}")
            detail.showIfChanged(liveDetail(status))
            voiceAction = if (muted) "live-unmute" else "live-mute"
            voice.text = if (muted) "Unmute" else "Mute"
            voice.visibility = if (connecting) View.GONE else View.VISIBLE
            cameraAction = status.cameraAction
            photo.text = if (status.capturingPhoto && !status.supportsStream) "Photo…" else status.cameraLabel
            photo.isEnabled = !status.capturingPhoto || status.cameraSeconds != null
            photo.visibility = if (connecting || !status.visionEnabled) View.GONE else View.VISIBLE
        }

        private fun TextView.showIfChanged(value: String) {
            if (text.toString() != value) text = value
        }
    }

    /** An on/off row whose second line says what the current position does. */
    class SwitchRow(context: Context, title: String, private val describe: (Boolean) -> String) {
        private val control: Switch = NexusUi.switch(context).apply {
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(NexusUi.GREEN_DIM, TRACK_OFF),
            )
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val view: Row = row(context, title).trailing(control)
        var checked = false
            private set

        init {
            view.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Switch::class.java.name
                    info.isCheckable = true
                    info.isChecked = checked
                }
            }
        }

        fun render(value: Boolean) {
            checked = value
            control.isChecked = value
            view.sub(describe(value))
        }

        fun onChange(change: (Boolean) -> Unit) = apply { view.onTap { change(!checked) } }
    }

    /** A titled one-of-N strip with one line explaining the choice that is on. */
    class Segmented<T>(
        context: Context,
        title: String,
        private val options: List<Pair<T, String>>,
        private val hint: (T) -> String?,
        private val onPick: (T) -> Unit,
    ) {
        private val hintView = NexusUi.cardBody(context, "")
        private val cells = options.map { (value, label) ->
            TextView(context).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                minimumHeight = context.px(42)
                isClickable = true
                isFocusable = true
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = RadioButton::class.java.name
                        info.isCheckable = true
                        info.isChecked = host.isSelected
                    }
                }
                setOnClickListener { onPick(value) }
            }
        }
        val view: LinearLayout = block(
            context,
            title,
            LinearLayout(context).apply {
                background = NexusUi.bordered(context, WELL, NexusUi.LINE, 10)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                cells.forEach { addView(it, weighted()) }
            },
            hintView,
        )

        fun render(selected: T) {
            options.forEachIndexed { index, (value, _) ->
                val on = value == selected
                cells[index].apply {
                    isSelected = on
                    setTextColor(if (on) NexusUi.GREEN else NexusUi.INK2)
                    typeface = if (on) medium else Typeface.DEFAULT
                    background = if (on) {
                        NexusUi.rounded(context, SEGMENT_ON, 7)
                    } else {
                        NexusUi.pressed(context, Color.TRANSPARENT, 7)
                    }
                }
            }
            val line = hint(selected)
            hintView.text = line.orEmpty()
            hintView.visibility = if (line.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
    }

    /** Title above free content, padded like a row. */
    fun block(context: Context, title: String?, vararg views: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(15))
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        dividerDrawable = gapDrawable(context, 10)
        if (title != null) {
            addView(NexusUi.rowTitle(context, title).apply { typeface = medium }, NexusUi.block())
        }
        views.forEach { addView(it, NexusUi.block()) }
    }

    /** Saved text the wearer taps to edit. */
    fun textWell(context: Context, onClick: () -> Unit): TextView = TextView(context).apply {
        textSize = 14f
        maxLines = 6
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(dp(13), dp(12), dp(13), dp(12))
        background = NexusUi.bordered(context, WELL, NexusUi.LINE, 10)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun dot(context: Context, color: Int = NexusUi.GREEN): View =
        NexusUi.dot(context).apply { NexusUi.setDotColor(this, color) }

    // ------------------------------------------------------- the glasses' look

    /** A black card in the type and colour of the glasses band. */
    fun hudCard(context: Context, title: String, corner: String?, vararg body: View): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = NexusUi.bordered(context, Color.BLACK, HUD_LINE, 9)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = gapDrawable(context, 8)
            addView(
                LinearLayout(context).apply {
                    addView(hudText(context, title, 14f), weighted())
                    if (corner != null) addView(hudText(context, corner, 14f))
                },
                NexusUi.block(),
            )
            body.forEach { addView(it, NexusUi.block()) }
        }

    fun hudText(context: Context, value: String, size: Float = 13.5f, color: Int = NexusUi.GREEN): TextView =
        TextView(context).apply {
            text = value
            textSize = size
            typeface = Typeface.MONOSPACE
            setTextColor(color)
            setLineSpacing(dp(3).toFloat(), 1f)
        }

    // ---------------------------------------------------------------- dialogs

    fun confirm(
        activity: Activity,
        title: String,
        body: String,
        action: String,
        dismiss: String = "Cancel",
        onConfirm: () -> Unit,
    ) {
        dialog(activity, title) { dialog, panel ->
            panel.addView(NexusUi.cardBody(activity, body), NexusUi.block())
            panel.addView(
                buttons(activity,
                    NexusUi.textButton(activity, dismiss).apply { setOnClickListener { dialog.dismiss() } },
                    NexusUi.textButton(activity, action, danger = true).apply {
                        setOnClickListener {
                            dialog.dismiss()
                            onConfirm()
                        }
                    },
                ),
                NexusUi.block(),
            )
        }
    }

    fun <T> choose(activity: Activity, title: String, options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
        dialog(activity, title) { dialog, panel ->
            val rows = options.map { (value, name) ->
                row(activity, name).onTap {
                    dialog.dismiss()
                    onPick(value)
                }.apply {
                    if (value == selected) trailing(dot(activity), 8)
                    isSelected = value == selected
                }
            }
            panel.addView(
                ScrollView(activity).apply { addView(group(activity, *rows.toTypedArray())) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
        }
    }

    enum class Field { TEXT, URL, SECRET }

    /**
     * Edits one stored text. [onSave] returns null to close, or the reason to stay open.
     * [onForget] adds a red button that clears the value.
     */
    fun edit(
        activity: Activity,
        title: String,
        body: String?,
        placeholder: String,
        value: String,
        field: Field = Field.TEXT,
        maxChars: Int? = null,
        onForget: (() -> Unit)? = null,
        onSave: (String) -> String?,
    ) {
        lateinit var input: EditText
        dialog(activity, title) { dialog, panel ->
            if (body != null) panel.addView(NexusUi.cardBody(activity, body), NexusUi.block())
            input = NexusUi.field(activity, placeholder).apply {
                background = NexusUi.bordered(context, WELL, NexusUi.LINE, 12)
                configure(field)
                maxChars?.let { filters = arrayOf(android.text.InputFilter.LengthFilter(it)) }
                setText(value)
                setSelection(text.length)
            }
            panel.addView(input, NexusUi.block())
            val error = NexusUi.cardBody(activity, "").apply {
                setTextColor(NexusUi.AMBER)
                visibility = View.GONE
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            panel.addView(error, NexusUi.block())
            val actions = buildList {
                if (field == Field.SECRET) add(revealButton(activity, input))
                if (onForget != null) {
                    add(
                        NexusUi.textButton(activity, "Forget", danger = true).apply {
                            setOnClickListener {
                                dialog.dismiss()
                                onForget()
                            }
                        },
                    )
                }
                add(NexusUi.textButton(activity, "Cancel").apply { setOnClickListener { dialog.dismiss() } })
                add(
                    NexusUi.textButton(activity, "Save").apply {
                        setOnClickListener {
                            val problem = onSave(input.text.toString())
                            if (problem == null) {
                                dialog.dismiss()
                            } else {
                                error.text = problem
                                error.visibility = View.VISIBLE
                            }
                        }
                    },
                )
            }
            panel.addView(buttons(activity, *actions.toTypedArray()), NexusUi.block())
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        openKeyboard(input)
    }

    /** Asking for a visible keyboard on the window is ignored on some phones, so ask once it has focus. */
    private fun openKeyboard(input: EditText) {
        fun show() {
            input.requestFocus()
            input.post {
                input.context.getSystemService(InputMethodManager::class.java)
                    ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        if (input.hasWindowFocus()) return show()
        input.viewTreeObserver.addOnWindowFocusChangeListener(
            object : ViewTreeObserver.OnWindowFocusChangeListener {
                override fun onWindowFocusChanged(hasFocus: Boolean) {
                    if (!hasFocus) return
                    input.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                    show()
                }
            },
        )
    }

    private fun EditText.configure(field: Field) {
        when (field) {
            Field.TEXT -> {
                setSingleLine(false)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                gravity = Gravity.TOP or Gravity.START
                minHeight = context.px(108)
                maxLines = 9
                setPadding(context.px(14), context.px(13), context.px(14), context.px(13))
            }
            Field.URL -> {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                typeface = Typeface.MONOSPACE
                textSize = 14f
            }
            Field.SECRET -> {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                transformationMethod = PasswordTransformationMethod.getInstance()
                typeface = Typeface.MONOSPACE
                textSize = 14f
            }
        }
    }

    private fun revealButton(activity: Activity, input: EditText): View {
        var shown = false
        return NexusUi.textButton(activity, "Show").apply {
            setOnClickListener {
                shown = !shown
                input.transformationMethod = if (shown) null else PasswordTransformationMethod.getInstance()
                input.setSelection(input.text.length)
                text = if (shown) "Hide" else "Show"
            }
        }
    }

    fun dialog(activity: Activity, title: String, build: (Dialog, LinearLayout) -> Unit): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = NexusUi.bordered(context, NexusUi.PANEL, NexusUi.LINE, 16)
            setPadding(dp(18), dp(18), dp(18), dp(12))
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = gapDrawable(context, 12)
            addView(NexusUi.cardTitle(activity, title), NexusUi.block())
        }
        build(dialog, panel)
        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        return dialog
    }

    private fun buttons(context: Context, vararg views: View): LinearLayout = LinearLayout(context).apply {
        gravity = Gravity.END
        views.forEach { addView(it) }
    }

    /** Bottom bar of a page: the first button fills it, the others keep their size. */
    fun bar(context: Context, vararg views: View): LinearLayout = LinearLayout(context).apply {
        setPadding(dp(20), dp(12), dp(20), dp(12))
        views.forEachIndexed { index, view ->
            addView(
                view,
                if (index == 0) weighted() else LinearLayout.LayoutParams(dp(124), LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(10) },
            )
        }
    }

    fun errorButton(context: Context, label: String, onClick: () -> Unit): View =
        NexusUi.textButton(context, label, danger = true).apply { setOnClickListener { onClick() } }

    // ---------------------------------------------------------------- drawing

    /** A light that travels along the bottom of whatever is still working. */
    class RunningBar(context: Context) : View(context) {
        private val paint = Paint().apply { color = NexusUi.GREEN }
        private var position = 0f
        private val animator = ValueAnimator.ofFloat(-0.34f, 1f).apply {
            duration = 2_400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = PathInterpolator(0.6f, 0f, 0.4f, 1f)
            addUpdateListener {
                position = it.animatedValue as Float
                invalidate()
            }
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (ValueAnimator.areAnimatorsEnabled()) animator.start()
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val start = if (animator.isStarted) width * position else 0f
            val end = if (animator.isStarted) start + width * 0.34f else width.toFloat()
            canvas.drawRect(start, 0f, end, height.toFloat(), paint)
        }
    }

    /** [row] with the travelling light along its bottom edge. */
    fun running(row: Row): FrameLayout = FrameLayout(row.context).apply {
        addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(
            RunningBar(context),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2), Gravity.BOTTOM),
        )
    }

    private fun roleDelegate(role: Class<*>) = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = role.name
        }
    }

    private fun gapDrawable(context: Context, sizeDp: Int) = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setSize(context.px(sizeDp), context.px(sizeDp))
    }

    private fun hairline(context: Context, color: Int): View = View(context).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.px(1))
    }

    fun weighted() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun wrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    private fun View.dp(value: Int): Int = context.px(value)

    private fun Context.px(value: Int): Int = NexusUi.dp(this, value)
}

/** Where the running session is heard; the route is only known once audio is open. */
internal fun liveDetail(status: LiveStatus): String =
    listOfNotNull(status.cameraDetail.takeIf { status.cameraSeconds != null }, when (status.state) {
        LiveState.CONNECTING -> "Setting up the conversation"
        LiveState.MUTED -> "Microphone paused"
        else -> if (status.route == LiveRoute.NO_PRIVATE_OUTPUT) "Replies in text" else "Replies on ${status.route.title.lowercase()}"
    }).joinToString(" · ")

/** "just now", "5 min ago", "3 h ago", "2 days ago". */
internal fun relativeAge(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val minutes = (nowMs - timestampMs).coerceAtLeast(0L) / 60_000L
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 24 * 60 -> "${minutes / 60} h ago"
        minutes < 48 * 60 -> "1 day ago"
        else -> "${minutes / (24 * 60)} days ago"
    }
}
