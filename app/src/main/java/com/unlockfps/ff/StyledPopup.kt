package com.unlockfps.ff

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat

data class PopupButton(
    val label: String,
    val isPrimary: Boolean = false,
    val dismissOnClick: Boolean = true,
    val onClick: (() -> Unit)? = null
)

private class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, cappedSpec)
    }
}

object StyledPopup {

    fun show(
        activity: Activity,
        title: String,
        message: String? = null,
        customView: View? = null,
        buttons: List<PopupButton>,
        cancelable: Boolean = true
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null

        val dm = activity.resources.displayMetrics
        val density = dm.density
        fun dp(v: Int): Int = (v * density).toInt()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(cancelable)
        dialog.setCanceledOnTouchOutside(cancelable)

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(activity, R.drawable.bg_popup_card)
            setPadding(dp(22), dp(22), dp(22), dp(20))
        }

        val titleTv = TextView(activity).apply {
            text = title
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F4F4F5"))
            setPadding(0, 0, 0, if (message != null || customView != null) dp(10) else dp(4))
        }
        card.addView(
            titleTv,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        if (!message.isNullOrBlank()) {
            val maxScrollH = (dm.heightPixels * 0.42f).toInt()
            val scroll = MaxHeightScrollView(activity, maxScrollH).apply {
                isVerticalScrollBarEnabled = true
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            }
            val msgTv = TextView(activity).apply {
                text = message
                textSize = 14f
                setTextColor(Color.parseColor("#C8C8CC"))
                setLineSpacing(dp(3).toFloat(), 1.0f)
            }
            scroll.addView(
                msgTv,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            card.addView(
                scroll,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        if (customView != null) {
            card.addView(
                customView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = if (!message.isNullOrBlank()) dp(8) else 0
                }
            )
        }

        if (buttons.isNotEmpty()) {
            val btnWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            buttons.forEachIndexed { index, btn ->
                val btnView = TextView(activity).apply {
                    text = btn.label
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    setTextColor(
                        Color.parseColor(if (btn.isPrimary) "#1E1E1E" else "#E5E5E5")
                    )
                    background = ContextCompat.getDrawable(
                        activity,
                        if (btn.isPrimary) R.drawable.bg_popup_btn_primary else R.drawable.bg_popup_btn_secondary
                    )
                    setOnClickListener {
                        btn.onClick?.invoke()
                        if (btn.dismissOnClick) {
                            dialog.dismiss()
                        }
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(48)
                ).apply {
                    if (index > 0) topMargin = dp(10)
                }
                btnWrap.addView(btnView, lp)
            }
            card.addView(
                btnWrap,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(18)
                }
            )
        }

        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.62f)
            val targetWidth = (dm.widthPixels - dp(40)).coerceAtMost(dp(420))
            setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        return dialog
    }
}
