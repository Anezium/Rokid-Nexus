package com.anezium.rokidbus.plugin.kakaotalk

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.client.ui.NexusUi
import com.anezium.rokidbus.plugin.kakaotalk.nativebridge.mobile.Mobile
import com.anezium.rokidbus.plugin.kakaotalk.nativebridge.mobile.Pairing
import com.anezium.rokidbus.plugin.kakaotalk.nativebridge.mobile.PairingListener
import java.io.File
import java.util.concurrent.Executors

internal fun kakaoProfilePath(context: Context): String = File(context.noBackupFilesDir, "kakao-session").absolutePath

class KakaoSettingsActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var dot: View
    private lateinit var title: TextView
    private lateinit var body: TextView
    private lateinit var qr: ImageView
    private lateinit var pin: TextView
    private lateinit var link: Button
    private lateinit var cancel: Button
    private lateinit var forget: Button
    private var pairing: Pairing? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.statusBarColor = NexusUi.BG
        window.navigationBarColor = NexusUi.BG

        val content = NexusUi.contentColumn(this, topDp = 14)
        status = NexusUi.statusLine(this)
        dot = NexusUi.dot(this)
        content.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(dot, LinearLayout.LayoutParams(NexusUi.dp(context, 8), NexusUi.dp(context, 8)).apply {
                marginEnd = NexusUi.dp(context, 10)
            })
            addView(status)
        }, NexusUi.block())
        section(content, "Account")
        content.addView(NexusUi.card(this).apply {
            title = NexusUi.cardTitle(context, "KakaoTalk")
            body = NexusUi.cardBody(context, "")
            qr = ImageView(context).apply {
                contentDescription = "KakaoTalk device pairing QR code"
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
            }
            pin = NexusUi.cardTitle(context, "").apply { visibility = View.GONE }
            link = NexusUi.pillButton(context, "Show pairing QR").apply { setOnClickListener { pair() } }
            cancel = NexusUi.outlinePillButton(context, "Cancel pairing").apply { setOnClickListener { cancelPairing() } }
            addView(title, NexusUi.block())
            addView(BusTheme.gap(context, 6))
            addView(body, NexusUi.block())
            addView(qr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, NexusUi.dp(context, 220)))
            addView(pin, NexusUi.block())
            addView(BusTheme.gap(context, 12))
            addView(link, NexusUi.block())
            addView(cancel, NexusUi.block())
        }, NexusUi.block())
        content.addView(NexusUi.rowSub(this, "Unofficial preview. Link a test account from KakaoTalk on a second device."), NexusUi.block())
        section(content, "On the glasses")
        content.addView(NexusUi.card(this).apply {
            addView(NexusUi.cardTitle(context, "Applications › KakaoTalk Messages"), NexusUi.block())
            addView(NexusUi.cardBody(context, "Open a conversation, dictate or type, review the recipient and tap Send. Dictation uses the Nexus phone hub's speech settings."), NexusUi.block())
        }, NexusUi.block())
        section(content, "Plugin")
        forget = NexusUi.outlinePillButton(this, "Forget this connection").apply { setOnClickListener { confirmForget() } }
        content.addView(forget, NexusUi.block())
        content.addView(NexusUi.outlinePillButton(this, "Open-source licenses").apply { setOnClickListener { showLicenses() } }, NexusUi.block())
        content.addView(NexusUi.uninstallCard(this, "KakaoTalk Messages") {
            startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
        }, NexusUi.block())
        setContentView(NexusUi.fixedRoot(this).apply {
            addView(NexusUi.pluginHeader(context, NexusUi.iconTileImage(context, R.drawable.ic_kakao, 48),
                "KakaoTalk Messages", "Experimental · Personal account", ::finish), NexusUi.block())
            addView(NexusUi.screen(context, content), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        })
        render(linked = false, busy = true, note = "Checking linked account…")
        val dir = kakaoProfilePath(this)
        worker.execute {
            val linked = Mobile.hasProfile(dir)
            runOnUiThread { if (!isDestroyed) render(linked) }
        }
    }

    private fun section(column: LinearLayout, label: String) {
        column.addView(BusTheme.gap(this, 24))
        column.addView(NexusUi.sectionRow(this, label, null), NexusUi.block())
        column.addView(BusTheme.gap(this, 10))
    }

    private fun pair() {
        if (pairing != null) return
        val attempt = Mobile.newPairing()
        pairing = attempt
        val dir = kakaoProfilePath(this)
        render(linked = false, busy = true, note = "Requesting a QR code from KakaoTalk…")
        worker.execute {
            val success = runCatching {
                attempt.run(dir, object : PairingListener {
                    override fun onQR(png: ByteArray) {
                        val image = BitmapFactory.decodeByteArray(png, 0, png.size)
                        runOnUiThread {
                            if (pairing !== attempt || isDestroyed) return@runOnUiThread
                            body.text = "Scan with KakaoTalk on your other device, then approve Rokid Nexus Preview."
                            qr.setImageBitmap(image)
                            qr.visibility = View.VISIBLE
                        }
                    }

                    override fun onCode(code: String) {
                        runOnUiThread {
                            if (pairing !== attempt || isDestroyed) return@runOnUiThread
                            clearPairingViews()
                            body.text = "Enter this code on the primary KakaoTalk device."
                            pin.text = code
                            pin.visibility = View.VISIBLE
                        }
                    }
                })
            }.isSuccess
            val linked = Mobile.hasProfile(dir)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val cancelled = pairing !== attempt
                if (!cancelled) pairing = null
                render(linked, note = if (!success && !cancelled && !linked) "Pairing did not complete. Request a fresh QR code." else null)
            }
        }
    }

    private fun cancelPairing() {
        val attempt = pairing ?: return
        pairing = null
        attempt.cancel()
        render(linked = false, busy = true, note = "Closing the pairing request…")
        cancel.visibility = View.GONE
    }

    override fun onStop() {
        cancelPairing()
        super.onStop()
    }

    private fun clearPairingViews() {
        qr.setImageDrawable(null)
        qr.visibility = View.GONE
        pin.text = ""
        pin.visibility = View.GONE
    }

    private fun render(linked: Boolean, busy: Boolean = false, note: String? = null) {
        clearPairingViews()
        status.text = when {
            linked -> "Account linked"
            busy -> "Working…"
            note != null -> "Pairing unavailable"
            else -> "Not linked"
        }
        NexusUi.setDotColor(dot, when {
            linked -> NexusUi.GREEN
            busy -> NexusUi.AMBER
            note != null -> NexusUi.DANGER
            else -> NexusUi.INK3
        })
        title.text = if (linked) "Ready on the glasses" else "Link a test account"
        body.text = note ?: if (linked) "Open or reopen KakaoTalk Messages on the glasses to connect."
            else "Generate a one-time QR code. Nexus never asks for your KakaoTalk password."
        link.visibility = if (linked || busy) View.GONE else View.VISIBLE
        cancel.visibility = if (busy && pairing != null) View.VISIBLE else View.GONE
        forget.visibility = if (linked && !busy) View.VISIBLE else View.GONE
    }

    private fun confirmForget() {
        AlertDialog.Builder(this).setTitle("Forget this connection?")
            .setMessage("Remove the local session. Remove Rokid Nexus Preview from KakaoTalk's linked devices to revoke it there.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Forget") { _, _ ->
                forget.isEnabled = false
                val dir = kakaoProfilePath(this)
                worker.execute {
                    val forgotten = Mobile.forgetProfile(dir)
                    val linked = Mobile.hasProfile(dir)
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        forget.isEnabled = true
                        render(linked, note = if (!forgotten) "Close KakaoTalk Messages on the glasses, then try again." else null)
                    }
                }
            }.show()
    }

    private fun showLicenses() {
        val notice = assets.open("licenses/NOTICE.txt").bufferedReader().use { it.readText() }
        AlertDialog.Builder(this).setTitle("Open-source licenses").setMessage(notice).setPositiveButton("Close", null).show()
    }

    private companion object {
        val worker = Executors.newSingleThreadExecutor()
    }
}
