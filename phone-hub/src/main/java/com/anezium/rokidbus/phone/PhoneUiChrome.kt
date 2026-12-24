package com.anezium.rokidbus.phone

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.anezium.rokidbus.client.ui.NexusUi

internal fun Activity.phoneTitleHeader(
    title: String,
    trailing: View? = null,
    useDivider: Boolean = false,
    backContentDescription: String? = null,
    onBack: () -> Unit = { finish() },
): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    NexusUi.dp(context, 10),
                    NexusUi.dp(context, 12),
                    NexusUi.dp(context, 22),
                    NexusUi.dp(context, 12),
                )
                addView(
                    NexusUi.backButton(context, onBack).apply {
                        if (backContentDescription != null) {
                            contentDescription = backContentDescription
                        }
                    },
                )
                addView(
                    NexusUi.metaLabel(context, title, NexusUi.INK).apply {
                        textSize = 12f
                        letterSpacing = 0.2f
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                if (trailing != null) {
                    addView(trailing)
                }
            },
            NexusUi.block(),
        )
        addView(
            if (useDivider) {
                NexusUi.divider(context)
            } else {
                View(context).apply {
                    setBackgroundColor(NexusUi.LINE)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        NexusUi.dp(context, 1),
                    )
                }
            },
        )
    }

internal fun Activity.phoneBackLink(
    label: String,
    onBack: () -> Unit = { finish() },
): TextView =
    NexusUi.metaLabel(this, label, NexusUi.INK3).apply {
        letterSpacing = 0.2f
        isClickable = true
        isFocusable = true
        setOnClickListener { onBack() }
        background = NexusUi.pressed(context, Color.TRANSPARENT, 12)
        setPadding(0, NexusUi.dp(context, 8), NexusUi.dp(context, 8), NexusUi.dp(context, 8))
    }
