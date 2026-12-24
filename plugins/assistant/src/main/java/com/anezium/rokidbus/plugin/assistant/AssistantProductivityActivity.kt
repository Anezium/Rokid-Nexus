package com.anezium.rokidbus.plugin.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.anezium.rokidbus.client.ui.NexusUi
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Notes & calendar: pending reminders and timers on top because they are live and
 * cancellable, notes below because they only wait to be read, then the phone calendar.
 *
 * The two Android permissions a reminder needs to actually ring are surfaced here as
 * cards that exist only while something is missing: a healthy phone never sees them.
 */
class AssistantProductivityActivity : Activity() {
    private val noteStore by lazy { AssistantNoteStore(applicationContext) }
    private val reminderStore by lazy { AssistantReminderStore(applicationContext) }
    private val reminderScheduler by lazy { androidReminderScheduler(applicationContext) }

    private lateinit var permissionSlot: LinearLayout
    private lateinit var remindersSlot: LinearLayout
    private lateinit var notesSlot: LinearLayout
    private lateinit var calendarSlot: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionSlot = AssistantPhoneUi.slot(this)
        remindersSlot = AssistantPhoneUi.slot(this)
        notesSlot = AssistantPhoneUi.slot(this)
        calendarSlot = AssistantPhoneUi.slot(this)
        AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "Notes & calendar"),
            AssistantPhoneUi.column(this).apply {
                addView(permissionSlot, NexusUi.block())
                addView(AssistantPhoneUi.label(context, "Reminders & timers"), NexusUi.block())
                addView(remindersSlot, NexusUi.block())
                addView(AssistantPhoneUi.label(context, "Notes"), NexusUi.block())
                addView(notesSlot, NexusUi.block())
                addView(AssistantPhoneUi.label(context, "Phone calendar"), NexusUi.block())
                addView(calendarSlot, NexusUi.block())
            },
        )
    }

    override fun onResume() {
        super.onResume()
        // The permission flows leave for system UI and come back here.
        renderPermissions()
        renderCalendar()
        renderLists()
    }

    // ------------------------------------------------------------------ permissions

    private fun renderPermissions() {
        permissionSlot.removeAllViews()
        if (!ReminderPermissions.notificationsGranted(this)) {
            addPermission(
                "Reminders are silent on this phone",
                "Without notifications they only appear on the glasses",
                "Allow notifications",
                ::requestNotifications,
            )
        }
        if (!ReminderPermissions.canScheduleExact(this)) {
            addPermission(
                "Reminders may ring late",
                "Android delays them to save battery",
                "Allow exact timing",
                ::openExactAlarmSettings,
            )
        }
        permissionSlot.visibility = if (permissionSlot.childCount == 0) View.GONE else View.VISIBLE
    }

    private fun addPermission(title: String, body: String, action: String, onAction: () -> Unit) {
        permissionSlot.addView(
            AssistantPhoneUi.group(
                this,
                AssistantPhoneUi.row(this, title, body).trailing(AssistantPhoneUi.dot(this, NexusUi.AMBER), 8),
                AssistantPhoneUi.actionRow(this, action, onAction),
            ),
            NexusUi.block(),
        )
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.fromParts("package", packageName, null)),
            )
        }.onFailure { toast("Couldn't open the alarm settings.") }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) renderPermissions()
        if (requestCode == REQUEST_CALENDAR) renderCalendar()
    }

    private fun renderCalendar() {
        val granted = CALENDAR_PERMISSIONS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        calendarSlot.removeAllViews()
        calendarSlot.addView(
            if (granted) {
                AssistantPhoneUi.group(
                    this,
                    AssistantPhoneUi.row(this, "Calendar access", "Assistant can add, read and delete events")
                        .value("Granted", NexusUi.GREEN),
                )
            } else {
                AssistantPhoneUi.group(
                    this,
                    AssistantPhoneUi.row(this, "Calendar access", "Let Assistant add, read and delete events"),
                    AssistantPhoneUi.actionRow(this, "Grant access") {
                        requestPermissions(CALENDAR_PERMISSIONS, REQUEST_CALENDAR)
                    },
                )
            },
            NexusUi.block(),
        )
    }

    // ------------------------------------------------------------------ lists

    /** Both stores are file reads; never let them land on the frame that is drawing. */
    private fun renderLists() {
        Thread {
            val reminders = runCatching { reminderStore.pending() }.getOrDefault(emptyList())
            val notes = runCatching { noteStore.notes() }.getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showReminders(reminders)
                showNotes(notes)
            }
        }.start()
    }

    private fun showReminders(reminders: List<AssistantReminder>) {
        val rows = reminders.sortedBy(AssistantReminder::epochMillis).map { reminder ->
            AssistantPhoneUi.row(this, reminder.label, reminderMeta(reminder)).trailing(
                NexusUi.textButton(this, "Cancel").apply {
                    contentDescription = "Cancel ${reminder.label}"
                    setOnClickListener { confirmCancelReminder(reminder) }
                },
            )
        }.ifEmpty {
            listOf(AssistantPhoneUi.row(this, "Nothing pending", "Say “remind me to…” or “set a timer” on the glasses"))
        }
        remindersSlot.removeAllViews()
        remindersSlot.addView(AssistantPhoneUi.group(this, *rows.toTypedArray()), NexusUi.block())
    }

    private fun reminderMeta(reminder: AssistantReminder): String {
        val at = fireTimeLabel(reminder.epochMillis)
        return if (reminder.kind == AssistantReminderKind.TIMER) "Timer, ${at.replaceFirstChar(Char::lowercaseChar)}" else at
    }

    /**
     * "Today 18:30", "Tomorrow 09:00", then full date -- the wearer set these in
     * spoken language, so the label answers "when will it ring?" at a glance.
     */
    private fun fireTimeLabel(epochMillis: Long): String {
        val zone = ZoneId.systemDefault()
        val fireAt = Instant.ofEpochMilli(epochMillis).atZone(zone)
        val today = LocalDate.now(zone)
        val time = fireAt.format(TIME_FORMAT)
        return when (fireAt.toLocalDate()) {
            today -> "Today $time"
            today.plusDays(1) -> "Tomorrow $time"
            else -> fireAt.format(DATE_FORMAT)
        }
    }

    private fun confirmCancelReminder(reminder: AssistantReminder) {
        val kind = if (reminder.kind == AssistantReminderKind.TIMER) "timer" else "reminder"
        AssistantPhoneUi.confirm(
            this,
            title = "Cancel this $kind",
            body = "“${reminder.label}” will not ring.",
            action = "Cancel it",
            dismiss = "Keep",
        ) {
            Thread {
                runCatching {
                    reminderStore.delete(reminder.id)
                    reminderScheduler.cancel(reminder.id)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast("Cancelled.")
                    renderLists()
                }
            }.start()
        }
    }

    private fun showNotes(notes: List<AssistantNote>) {
        val rows = notes.map { note ->
            AssistantPhoneUi.navRow(this, note.title, notePreview(note)) { showNote(note) }.apply { sub.maxLines = 1 }
        }.ifEmpty {
            listOf(AssistantPhoneUi.row(this, "No notes yet", "Say “take a note…” on the glasses"))
        }
        // No model call, no STT: this opens a bare typed field on the wearer's glasses (the
        // same editable-card capability Relay's typed replies use), so it works even with no AI
        // provider configured. It only works while Assistant is already open on the glasses --
        // there is no surface session before that.
        val add = AssistantPhoneUi.actionRow(this, "Add note") {
            if (!AssistantPluginService.requestNewNote()) toast("Open Assistant on the glasses first.")
        }
        notesSlot.removeAllViews()
        notesSlot.addView(AssistantPhoneUi.group(this, *rows.toTypedArray(), add), NexusUi.block())
    }

    private fun notePreview(note: AssistantNote): String {
        val body = note.text.replace(Regex("\\s+"), " ").trim()
        return if (body.isEmpty() || body == note.title) noteDate(note) else body
    }

    private fun noteDate(note: AssistantNote): String =
        Instant.ofEpochMilli(note.createdAtMs).atZone(ZoneId.systemDefault()).format(DATE_FORMAT)

    private fun showNote(note: AssistantNote) {
        AssistantPhoneUi.dialog(this, note.title) { dialog, panel ->
            panel.addView(NexusUi.cardBody(this, noteDate(note)).apply { setTextColor(NexusUi.INK3) }, NexusUi.block())
            panel.addView(
                ScrollView(this).apply {
                    addView(
                        NexusUi.cardBody(context, note.text).apply {
                            textSize = 15f
                            setTextColor(NexusUi.INK)
                            setTextIsSelectable(true)
                        },
                    )
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
            panel.addView(
                LinearLayout(this).apply {
                    gravity = Gravity.END
                    addView(
                        AssistantPhoneUi.errorButton(context, "Delete") {
                            dialog.dismiss()
                            confirmDeleteNote(note)
                        },
                    )
                    addView(NexusUi.textButton(context, "Close").apply { setOnClickListener { dialog.dismiss() } })
                },
                NexusUi.block(),
            )
        }
    }

    private fun confirmDeleteNote(note: AssistantNote) {
        AssistantPhoneUi.confirm(
            this,
            title = "Delete this note",
            body = "“${note.title}” is removed from this phone. This cannot be undone.",
            action = "Delete",
        ) {
            Thread {
                runCatching { noteStore.delete(note.id) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast("Note deleted.")
                    renderLists()
                }
            }.start()
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private companion object {
        const val REQUEST_NOTIFICATIONS = 41
        const val REQUEST_CALENDAR = 1201
        val CALENDAR_PERMISSIONS = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
        val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH)
    }
}
