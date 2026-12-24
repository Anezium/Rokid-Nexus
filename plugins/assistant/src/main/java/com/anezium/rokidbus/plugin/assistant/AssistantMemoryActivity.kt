package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anezium.rokidbus.client.ui.NexusUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** What travels with every question: ChatGPT's memory, the wearer's notes, and their files. */
class AssistantMemoryActivity : Activity() {
    private val authStore by lazy { CodexAuthStore(applicationContext) }
    private val accountContextSync by lazy { AccountContextSync(applicationContext) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var syncing = false

    private val workspaceOwner = Any()
    private var workspaceController: WorkspaceController? = null
    private var visible = false
    private var pickerEnables = false
    private var folderMessage: String? = null

    private lateinit var sync: AssistantPhoneUi.SwitchRow
    private lateinit var syncGroup: LinearLayout
    private lateinit var refreshRow: AssistantPhoneUi.Row
    private lateinit var notesWell: TextView
    private lateinit var files: AssistantPhoneUi.SwitchRow
    private lateinit var folderRow: AssistantPhoneUi.Row
    private lateinit var reindexRow: AssistantPhoneUi.Row
    private lateinit var workspaceDetail: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pickerEnables = savedInstanceState?.getBoolean(STATE_PICKER_ENABLES) ?: false
        folderMessage = savedInstanceState?.getString(STATE_FOLDER_MESSAGE)
        buildUi()
        scope.launch {
            val controller = WorkspaceRuntime.get(applicationContext)
            workspaceController = controller
            if (visible) controller.attach(workspaceOwner)
            controller.state.collect { renderWorkspace() }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        workspaceController?.attach(workspaceOwner)
    }

    override fun onResume() {
        super.onResume()
        renderMemory()
        renderWorkspace()
    }

    override fun onStop() {
        visible = false
        workspaceController?.detach(workspaceOwner)
        super.onStop()
    }

    override fun onDestroy() {
        workspaceController?.detach(workspaceOwner)
        scope.cancel()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_PICKER_ENABLES, pickerEnables)
        outState.putString(STATE_FOLDER_MESSAGE, folderMessage)
        super.onSaveInstanceState(outState)
    }

    private fun buildUi() {
        sync = AssistantPhoneUi.SwitchRow(this, "ChatGPT memory") { on ->
            if (on) syncStatus() else "Only your notes below are used"
        }.onChange(::setSync)
        refreshRow = AssistantPhoneUi.actionRow(this, "Refresh now", ::refreshNow)
        syncGroup = AssistantPhoneUi.group(this, sync.view, refreshRow)
        notesWell = AssistantPhoneUi.textWell(this, ::editNotes)
        files = AssistantPhoneUi.SwitchRow(this, "Use my files") { workspaceStatus() }.onChange(::setWorkspace)
        folderRow = AssistantPhoneUi.navRow(this, "Folder") { chooseFolder(enable = false) }
        reindexRow = AssistantPhoneUi.actionRow(this, "Re-index now") {
            folderMessage = null
            workspaceController?.reindexNow()
            renderWorkspace()
        }
        workspaceDetail = AssistantPhoneUi.hint(this, "")

        AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "Memory & files"),
            AssistantPhoneUi.column(this).apply {
                addView(syncGroup, NexusUi.block())
                addView(AssistantPhoneUi.label(context, "Always keep in mind"), NexusUi.block())
                addView(
                    AssistantPhoneUi.group(
                        context,
                        AssistantPhoneUi.block(
                            context,
                            null,
                            notesWell,
                            AssistantPhoneUi.hint(context, "Added to every question you ask"),
                        ),
                    ),
                    NexusUi.block(),
                )
                addView(AssistantPhoneUi.label(context, "Workspace"), NexusUi.block())
                addView(AssistantPhoneUi.group(context, files.view, folderRow, reindexRow), NexusUi.block())
                addView(workspaceDetail, NexusUi.block())
                addView(
                    AssistantPhoneUi.hint(
                        context,
                        "PDF, Word, text and photos are read on this phone. Only the passages that match your " +
                            "question go to your AI provider, and sometimes the page itself when a chart or " +
                            "layout matters.",
                    ),
                    NexusUi.block(),
                )
                addView(
                    LinearLayout(context).apply {
                        addView(
                            NexusUi.textButton(context, "Folder help").apply {
                                setOnClickListener {
                                    WorkspaceFolderHelp(this@AssistantMemoryActivity).show { chooseFolder(enable = false) }
                                }
                            },
                        )
                    },
                    NexusUi.block(),
                )
            },
        )
    }

    // ------------------------------------------------------------------ memory

    private fun renderMemory() {
        val chatGpt = authStore.oauthTokens() != null
        val on = authStore.syncAccountContext()
        syncGroup.visibility = if (chatGpt) View.VISIBLE else View.GONE
        sync.render(on)
        refreshRow.visibility = if (on) View.VISIBLE else View.GONE
        refreshRow.isEnabled = !syncing
        val notes = authStore.assistantMemory()
        notesWell.text = notes.ifBlank { "Add something Assistant should always know" }
        notesWell.setTextColor(if (notes.isBlank()) NexusUi.INK3 else NexusUi.INK)
    }

    private fun syncStatus(): String {
        if (syncing) return "Syncing…"
        val at = authStore.accountContextSyncedAtMs()
        return when {
            at <= 0L -> "Not synced yet"
            authStore.syncedAccountContext().isEmpty() -> "Synced ${relativeAge(at)}, nothing found"
            else -> "Synced ${relativeAge(at)}"
        }
    }

    private fun setSync(on: Boolean) {
        authStore.setSyncAccountContext(on)
        if (on) {
            // Turning it on should show something now, not at the next open.
            refreshNow()
        } else {
            // Off is a privacy promise kept at the tap: drop the cached copy now.
            authStore.clearSyncedAccountContext()
        }
        renderMemory()
    }

    private fun refreshNow() {
        if (syncing) return
        if (authStore.oauthTokens() == null) {
            toast("Connect a ChatGPT account first.")
            return
        }
        syncing = true
        renderMemory()
        scope.launch {
            val result = try {
                accountContextSync.syncNow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SyncResult.Unavailable(SyncUnavailableReason.UNKNOWN)
            }
            syncing = false
            when (result) {
                is SyncResult.Success -> toast(
                    when {
                        result.chars == 0 -> "Synced. Nothing to add yet."
                        result.memoryCount == 1 -> "Synced 1 memory."
                        else -> "Synced ${result.memoryCount} memories."
                    },
                )
                is SyncResult.Unavailable -> toast("Couldn't sync right now.")
                SyncResult.NotSignedIn -> toast("Connect a ChatGPT account first.")
                SyncResult.Disabled -> Unit
            }
            renderMemory()
        }
    }

    private fun editNotes() {
        AssistantPhoneUi.edit(
            this,
            title = "Always keep in mind",
            body = "Added to every question you ask. Notes you dictate on the glasses are in Notes & calendar.",
            placeholder = "I'm vegetarian. Keep answers short.",
            value = authStore.assistantMemory(),
            maxChars = CodexAuthStore.MAX_ASSISTANT_MEMORY_CHARS,
        ) { text ->
            authStore.setAssistantMemory(text)
            renderMemory()
            null
        }
    }

    // --------------------------------------------------------------- workspace

    private fun setWorkspace(on: Boolean) {
        val controller = workspaceController ?: return
        if (on && controller.state.value.workspace.settings.treeUri.isEmpty()) {
            chooseFolder(enable = true)
            return
        }
        scope.launch {
            try {
                controller.setEnabled(on)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                toast("Could not update Workspace settings.")
            }
        }
    }

    private fun chooseFolder(enable: Boolean) {
        val controller = workspaceController ?: return
        pickerEnables = enable || controller.state.value.workspace.settings.enabled
        try {
            val tree = controller.state.value.workspace.settings.treeUri
            val initialUri = if (isPlatformWorkspaceTree(tree)) {
                val uri = Uri.parse(tree)
                DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            } else {
                DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download")
            }
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    .putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
                    .addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
                    ),
                REQUEST_WORKSPACE_FOLDER,
            )
        } catch (_: Exception) {
            pickerEnables = false
            folderMessage = "Android's folder picker could not be opened. Try again or see Folder help."
            renderWorkspace()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_WORKSPACE_FOLDER) return
        val enable = pickerEnables
        pickerEnables = false
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        scope.launch {
            val controller = workspaceController ?: WorkspaceRuntime.get(applicationContext)
            val result = controller.chooseFolder(uri.toString(), data.flags, enable)
            folderMessage = WorkspaceFolderHelp.selectionMessage(result)
            renderWorkspace()
        }
    }

    private fun workspaceStatus(): String {
        val ui = workspaceController?.state?.value ?: return "Loading…"
        val settings = ui.workspace.settings
        val index = ui.workspace.index
        val state = WorkspaceStatusText.state(index, ui.checking)
        return when {
            !settings.enabled -> "Off, cached files cleared"
            settings.treeUri.isEmpty() -> "Choose a folder to get started"
            index != null && state == "Ready" ->
                if (index.fileCount == 1) "1 file ready" else "${index.fileCount} files ready"
            else -> state
        }
    }

    private fun renderWorkspace() {
        val ui = workspaceController?.state?.value
        val settings = ui?.workspace?.settings
        val hasFolder = !settings?.treeUri.isNullOrEmpty()
        files.render(settings?.enabled == true)
        folderRow.value(if (hasFolder) settings?.folderName else "Choose")
        reindexRow.visibility = if (settings?.enabled == true && hasFolder) View.VISIBLE else View.GONE
        reindexRow.isEnabled = ui?.checking != true
        reindexRow.alpha = if (ui?.checking == true) 0.5f else 1f
        val detail = ui?.let(::describeWorkspace)
        workspaceDetail.text = detail.orEmpty()
        workspaceDetail.visibility = if (detail == null) View.GONE else View.VISIBLE
    }

    /** What the switch line has no room for: a problem to act on, or files that were left out. */
    private fun describeWorkspace(ui: WorkspaceUiState): String? {
        folderMessage?.let { return it }
        val state = ui.workspace
        if (!state.settings.enabled) return null
        val index = state.index
        return when {
            state.problem == WorkspaceProblem.FOLDER_UNAVAILABLE ->
                "Folder access is unavailable. Choose the folder again and tap Allow. See Folder help."
            state.problem != null -> "${state.problem.label} See Folder help."
            state.settings.treeUri.isEmpty() -> WorkspaceFolderHelp.SETUP_HINT
            index == null -> null
            workspacePromptBudget(authStore.combinedAssistantContextForPrompt()) <=
                WorkspaceRetriever.SOURCE_RULE.length + 40 ->
                "No prompt space left after Memory and notes"
            index.documents.isEmpty() -> "No supported readable documents, ${index.skippedFiles} skipped"
            else -> listOfNotNull(
                (WorkspaceStatusText.summary(index) + if (index.skippedFiles > 0) " · ${index.skippedFiles} skipped" else "")
                    .replace(" · ", ", ") + ".",
                leftOutReason(index.documents.map { it.status }.toSet()),
                "Indexed ${relativeAge(index.indexedAtMs)}.",
            ).joinToString(" ")
        }
    }

    private fun leftOutReason(found: Set<WorkspaceDocumentStatus>): String? = when {
        WorkspaceDocumentStatus.METADATA_UNAVAILABLE in found ->
            "Some files have no reliable modification time or size."
        found.any { it in UNEXTRACTED } -> "Some files could not be extracted within the limits."
        WorkspaceDocumentStatus.PROTECTED in found || WorkspaceDocumentStatus.NO_TEXT in found ->
            "Some files are password-protected or have no readable text."
        WorkspaceDocumentStatus.PENDING in found ->
            "Some files are still being read. Keep Assistant open or tap Re-index now."
        else -> null
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private companion object {
        const val REQUEST_WORKSPACE_FOLDER = 1202
        const val STATE_PICKER_ENABLES = "workspacePickerEnables"
        const val STATE_FOLDER_MESSAGE = "workspaceFolderMessage"
        val UNEXTRACTED = setOf(
            WorkspaceDocumentStatus.INVALID_TEXT,
            WorkspaceDocumentStatus.UNREADABLE,
            WorkspaceDocumentStatus.TOO_LARGE,
        )
    }
}
