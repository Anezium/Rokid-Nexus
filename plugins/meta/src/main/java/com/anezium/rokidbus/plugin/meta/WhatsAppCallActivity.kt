package com.anezium.rokidbus.plugin.meta

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.anezium.rokidbus.client.ui.NexusUi
import com.anezium.rokidbus.plugin.meta.nativebridge.whatsapp.Call
import org.json.JSONObject

/** Audio belongs to this visible screen. Leaving it never leaves an open microphone or a call. */
class WhatsAppCallActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var manager: AudioManager
    private lateinit var status: TextView
    private lateinit var select: Button
    private lateinit var end: Button
    private var screen: Any? = null
    private var request: DialRequest? = null
    private var pendingPermission: MetaChat? = null
    private var activeCall: Call? = null
    private var audio: WhatsAppCallAudio? = null
    private var focus: AudioFocusRequest? = null
    private var previousAudioMode: Int? = null
    private val poll = Runnable { renderCall() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = getSystemService(AudioManager::class.java)
        val content = NexusUi.contentColumn(this, topDp = 14)
        val card = NexusUi.card(this)
        status = NexusUi.cardBody(this, "Checking linked WhatsApp…")
        card.addView(status, NexusUi.block())
        select = NexusUi.pillButton(this, "Choose contact").apply {
            isEnabled = false
            setOnClickListener { chooseContact() }
        }
        end = NexusUi.outlinePillButton(this, "End call").apply {
            visibility = View.GONE
            setOnClickListener { endCall("Call ended") }
        }
        card.addView(select, NexusUi.block())
        card.addView(end, NexusUi.block())
        content.addView(card, NexusUi.block())
        setContentView(MetaUi.screen(this, "WhatsApp calls", "Experimental · Phone audio", content) { finish() })
    }

    override fun onStart() {
        super.onStart()
        val owner = Any()
        screen = owner
        WhatsMeowSession.acquire(owner)
        status.text = "Checking linked WhatsApp…"
        WhatsMeowSession.call(this, owner, { JSONObject(it.awaitLogin(8_000)).optBoolean("loggedIn") }) { result ->
            val ready = result.getOrDefault(false)
            status.text = if (ready) "Choose a contact to call." else "Link WhatsApp and check your connection."
            select.isEnabled = ready
        }
    }

    private fun chooseContact() {
        val owner = screen ?: return
        select.isEnabled = false
        WhatsMeowSession.call(this, owner, { engine ->
            MetaChats.whatsApp(engine, 1).filter { !it.group && it.supported }
        }) { result ->
            select.isEnabled = true
            val contacts = result.getOrNull()
            if (contacts.isNullOrEmpty()) {
                status.text = if (contacts == null) "Could not load contacts." else "No direct conversations available."
                return@call
            }
            AlertDialog.Builder(this)
                .setTitle("Choose WhatsApp contact")
                .setItems(contacts.map { it.title }.toTypedArray()) { _, index -> confirm(contacts[index]) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun confirm(chat: MetaChat) {
        AlertDialog.Builder(this)
            .setMessage("Voice call to ${chat.title}? Nexus will use this phone's microphone and audio.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Call") { _, _ ->
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    dial(chat)
                } else {
                    pendingPermission = chat
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_PERMISSION)
                }
            }
            .show()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != MIC_PERMISSION) return
        val target = pendingPermission
        pendingPermission = null
        if (target == null || screen == null) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) dial(target)
        else status.text = "Microphone permission is required for voice calls."
    }

    private fun dial(chat: MetaChat) {
        if (screen == null || request != null) return
        val owner = DialRequest()
        request = owner
        WhatsMeowSession.acquire(owner)
        select.visibility = View.GONE
        end.visibility = View.VISIBLE
        status.text = "Calling ${chat.title}…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WhatsMeowSession.call(this, owner, { engine ->
            owner.start { engine.startCall(chat.id) }
        }) { result ->
            val call = result.getOrNull()
            if (call == null) endCall("Could not start the WhatsApp call.")
            else {
                activeCall = call
                renderCall()
            }
        }
    }

    private fun renderCall() {
        val call = activeCall ?: return
        when (call.state()) {
            "dialing" -> Unit
            "ringing" -> status.text = "Ringing…"
            "connecting" -> status.text = "Connecting audio…"
            "active" -> {
                if (audio == null && !startAudio(call)) {
                    endCall("Phone audio is unavailable.")
                    return
                }
                status.text = "In call · Phone audio"
            }
            "no_answer" -> return endCall("No answer")
            "failed" -> return endCall("Could not connect the WhatsApp call.")
            else -> return endCall("Call ended")
        }
        main.postDelayed(poll, 180)
    }

    private fun startAudio(call: Call): Boolean = runCatching {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(WhatsAppCallAudio.attributes)
            .setOnAudioFocusChangeListener({ change ->
                if (change < 0 && activeCall === call) endCall("Audio was interrupted.")
            }, main)
            .build()
        check(manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        focus = request
        previousAudioMode = manager.mode
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        audio = WhatsAppCallAudio.open(call) {
            main.post { if (activeCall === call) endCall("Phone audio was interrupted.") }
        }
    }.isSuccess

    private fun endCall(message: String) {
        main.removeCallbacks(poll)
        activeCall?.hangup()
        activeCall = null
        audio?.close()
        audio = null
        previousAudioMode?.let { if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = it }
        previousAudioMode = null
        focus?.let(manager::abandonAudioFocusRequest)
        focus = null
        request?.let { it.cancel(); WhatsMeowSession.release(it) }
        request = null
        end.visibility = View.GONE
        select.visibility = View.VISIBLE
        select.isEnabled = screen != null
        status.text = message
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStop() {
        pendingPermission = null
        val owner = screen
        screen = null
        endCall("Call ended")
        owner?.let(WhatsMeowSession::release)
        super.onStop()
    }

    // The session drops callbacks from a closed screen. This object still owns
    // and stops a handle created while its callback was being invalidated.
    private class DialRequest {
        private var closed = false
        private var call: Call? = null

        @Synchronized fun start(dial: () -> Call): Call {
            check(!closed)
            return dial().also { call = it }
        }

        @Synchronized fun cancel() {
            closed = true
            call?.hangup()
            call = null
        }
    }

    private companion object {
        const val MIC_PERMISSION = 28
    }
}
