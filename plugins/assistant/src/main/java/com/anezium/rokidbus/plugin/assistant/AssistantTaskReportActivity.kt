package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.client.ui.NexusUi
import kotlin.math.roundToInt

/**
 * One background task as a page to read: the report, then what it is based on, what was asked
 * and the steps it took, each folded until wanted. Follows the task live while it runs.
 */
class AssistantTaskReportActivity : Activity() {
    private val taskStore by lazy { AgentTaskStore(applicationContext) }
    private val taskId by lazy { intent.getStringExtra(EXTRA_TASK_ID).orEmpty() }
    private var shown: AgentTask? = null
    private var removeStoreListener: (() -> Unit)? = null
    private val openSections = mutableSetOf<String>()

    private lateinit var body: LinearLayout
    private lateinit var bar: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getStringArrayList(STATE_OPEN)?.let(openSections::addAll)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bar = LinearLayout(this)
        AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "Report"),
            NexusUi.contentColumn(this, horizontalDp = 20, bottomDp = 34).apply { addView(body, NexusUi.block()) },
            bar,
        )
    }

    override fun onStart() {
        super.onStart()
        removeStoreListener = taskStore.addListener { runOnUiThread(::load) }
        load()
    }

    override fun onStop() {
        removeStoreListener?.invoke()
        removeStoreListener = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList(STATE_OPEN, ArrayList(openSections))
        super.onSaveInstanceState(outState)
    }

    private fun load() {
        Thread {
            val task = runCatching { taskStore.task(taskId) }.getOrNull()
            if (task != null && task.unread && task.status.isTerminal) runCatching { taskStore.markRead(taskId) }
            runOnUiThread {
                when {
                    isFinishing || isDestroyed -> Unit
                    task == null -> finish()
                    // Reading it is not a change to the page being read.
                    task.copy(unread = false) != shown -> show(task.copy(unread = false))
                }
            }
        }.start()
    }

    private fun show(task: AgentTask) {
        shown = task
        body.removeAllViews()
        body.addView(
            text(task.title, 23f, NexusUi.INK, 4).apply {
                typeface = AssistantPhoneUi.medium
                isAccessibilityHeading = true
            },
            NexusUi.block(),
        )
        body.addView(BusTheme.gap(this, 7))
        body.addView(NexusUi.cardBody(this, taskMeta(task)), NexusUi.block())

        task.errorMessage?.takeIf(String::isNotBlank)?.let { error ->
            body.addView(BusTheme.gap(this, 18))
            body.addView(text(error, 15f, NexusUi.AMBER, 5), NexusUi.block())
        }

        val report = parseAgentReport((task.report ?: task.summary).orEmpty())
        report.blocks.forEachIndexed { index, block -> body.addView(render(block, isLead(report, index)), NexusUi.block()) }

        body.addView(BusTheme.gap(this, 28))
        if (report.sources.isNotEmpty()) {
            section("Sources (${report.sources.size})", KEY_SOURCES) {
                report.sources.map { source -> sourceRow(source) }
            }
        }
        section("What you asked", KEY_PROMPT) { listOf(text(task.prompt, 14f, NexusUi.INK2, 5)) }
        if (task.steps.isNotEmpty()) {
            section("Steps (${task.steps.size})", KEY_STEPS) {
                task.steps.map { step -> text(step.label, 14f, NexusUi.INK2, 5) }
            }
        }
        renderBar(task)
    }

    /** A short opening paragraph is the verdict, and is set larger than the rest. */
    private fun isLead(report: AgentReport, index: Int): Boolean {
        val block = report.blocks[index]
        return index == 0 && report.blocks.size > 1 && block is ReportBlock.Paragraph &&
            block.spans.sumOf { it.text.length } <= MAX_LEAD_CHARS
    }

    private fun taskMeta(task: AgentTask): String {
        if (task.status.isRunning) return "Running, ${task.currentStep ?: "working…"}"
        val end = task.completedAtMs ?: task.updatedAtMs
        val outcome = if (task.status == AgentTaskStatus.COMPLETED) "Finished" else task.status.label
        return "$outcome ${relativeAge(end)}, took ${durationLabel(end - task.createdAtMs)}"
    }

    // ------------------------------------------------------------------ report

    private fun render(block: ReportBlock, lead: Boolean): TextView {
        val (size, color, top) = when {
            block is ReportBlock.Heading -> Triple(17f, NexusUi.INK, 26)
            lead -> Triple(17f, NexusUi.INK, 18)
            block is ReportBlock.Item -> Triple(15.5f, REPORT_INK, 8)
            else -> Triple(15.5f, REPORT_INK, 14)
        }
        return text("", size, color, 6).apply {
            text = styled(block, paint)
            if (block is ReportBlock.Heading) {
                typeface = AssistantPhoneUi.medium
                isAccessibilityHeading = true
            }
            setPadding(0, NexusUi.dp(context, top), 0, 0)
        }
    }

    private fun styled(block: ReportBlock, paint: TextPaint): CharSequence = SpannableStringBuilder().apply {
        if (block is ReportBlock.Item) append(block.marker).append("  ")
        val indent = length
        block.spans.forEach { span ->
            val start = length
            append(span.text)
            if (span.bold) {
                setSpan(TypefaceSpan("sans-serif-medium"), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(NexusUi.INK), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            span.url?.let { setSpan(Link(it), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        if (indent > 0) {
            // Wrapped lines start under the first word, whatever the marker's width.
            val margin = paint.measureText(this, 0, indent).roundToInt()
            setSpan(LeadingMarginSpan.Standard(0, margin), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private inner class Link(private val url: String) : ClickableSpan() {
        override fun onClick(widget: View) = openUrl(url)

        override fun updateDrawState(paint: TextPaint) {
            paint.color = NexusUi.GREEN
        }
    }

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { toast("No app can open this link.") }
    }

    private fun text(value: CharSequence, size: Float, color: Int, leadingDp: Int): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        setLineSpacing(NexusUi.dp(context, leadingDp).toFloat(), 1f)
        setTextIsSelectable(true)
        // Selection installs its own movement method; links need theirs back to answer a tap.
        movementMethod = LinkMovementMethod.getInstance()
    }

    // ---------------------------------------------------------------- sections

    /** A folded part of the page; [build] runs the first time it is opened. */
    private fun section(title: String, key: String, build: () -> List<View>) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, NexusUi.dp(context, 14))
        }
        val sign = TextView(this).apply {
            textSize = 20f
            setTextColor(NexusUi.INK3)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = NexusUi.dp(context, 52)
            isClickable = true
            isFocusable = true
            addView(NexusUi.rowTitle(context, title).apply { typeface = AssistantPhoneUi.medium }, AssistantPhoneUi.weighted())
            addView(sign)
        }

        fun fold() {
            val open = key in openSections
            if (open && content.childCount == 0) build().forEach { content.addView(it, NexusUi.block()) }
            content.visibility = if (open) View.VISIBLE else View.GONE
            sign.text = if (open) "–" else "+"
            head.contentDescription = "$title, ${if (open) "expanded" else "collapsed"}"
        }
        head.setOnClickListener {
            if (!openSections.add(key)) openSections.remove(key)
            fold()
        }
        fold()
        body.addView(View(this).apply { setBackgroundColor(NexusUi.LINE) }, LinearLayout.LayoutParams(-1, NexusUi.dp(this, 1)))
        body.addView(head, NexusUi.block())
        body.addView(content, NexusUi.block())
    }

    private fun sourceRow(source: ReportSource): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = NexusUi.dp(context, 48)
        isClickable = true
        isFocusable = true
        background = NexusUi.pressed(context, android.graphics.Color.TRANSPARENT, 8)
        setOnClickListener { openUrl(source.url) }
        addView(NexusUi.rowTitle(context, source.label).apply { setTextColor(NexusUi.GREEN) }, NexusUi.block())
        addView(
            NexusUi.cardBody(context, source.url.substringAfter("://").removePrefix("www.")).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
            NexusUi.block(),
        )
    }

    // ----------------------------------------------------------------- actions

    private fun renderBar(task: AgentTask) {
        val report = task.report ?: task.summary
        val delete = NexusUi.pillButton(this, "Delete", danger = true).apply {
            setOnClickListener { confirmDelete(task) }
        }
        val buttons = when {
            task.status.isRunning -> listOf(
                NexusUi.pillButton(this, "Stop", danger = true).apply {
                    setOnClickListener { stopAgentTask(taskStore, task.id) }
                },
            )
            report.isNullOrBlank() -> listOf(delete)
            else -> listOf(
                NexusUi.pillButton(this, "Copy").apply { setOnClickListener { copy(task.title, report) } },
                delete,
            )
        }
        bar.removeAllViews()
        bar.addView(AssistantPhoneUi.bar(this, *buttons.toTypedArray()), AssistantPhoneUi.weighted())
    }

    private fun copy(title: String, report: String) {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(title, plainReportText(report)))
        toast("Copied to clipboard")
    }

    private fun confirmDelete(task: AgentTask) {
        AssistantPhoneUi.confirm(
            this,
            title = "Delete this report",
            body = "“${task.title}” is removed from this phone. This cannot be undone.",
            action = "Delete",
        ) {
            Thread {
                runCatching { taskStore.delete(task.id) }
                runOnUiThread(::finish)
            }.start()
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    internal companion object {
        private const val EXTRA_TASK_ID = "task_id"
        private const val STATE_OPEN = "open_sections"
        private const val KEY_SOURCES = "sources"
        private const val KEY_PROMPT = "prompt"
        private const val KEY_STEPS = "steps"
        private const val MAX_LEAD_CHARS = 450
        private const val REPORT_INK = 0xFFC6DECF.toInt()

        fun intent(context: Context, taskId: String): Intent =
            Intent(context, AssistantTaskReportActivity::class.java).putExtra(EXTRA_TASK_ID, taskId)
    }
}

/** "45 s", "2 min 30", "1 h 05". */
internal fun durationLabel(durationMs: Long): String {
    val seconds = durationMs.coerceAtLeast(0L) / 1_000L
    return when {
        seconds < 60 -> "$seconds s"
        seconds < 3_600 -> "${seconds / 60} min" + (seconds % 60).let { if (it == 0L) "" else " %02d".format(it) }
        else -> "${seconds / 3_600} h %02d".format(seconds % 3_600 / 60)
    }
}
