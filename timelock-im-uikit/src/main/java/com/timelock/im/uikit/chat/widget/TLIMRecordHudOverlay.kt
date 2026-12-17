package com.timelock.im.uikit.chat.widget

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.timelock.im.uikit.R
import kotlin.math.roundToInt

/**
 * 居中录音浮层 HUD（100% 复刻 iOS `TLIMRecordHUD.m`）。
 */
class TLIMRecordHudOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    enum class State {
        RECORDING,
        WILL_CANCEL,
        TOO_SHORT
    }

    private val cardView: View
    private val iconView: ImageView
    private val volumeBar: View
    private val titleView: TextView

    init {
        LayoutInflater.from(context).inflate(R.layout.tlim_view_record_hud, this, true)
        cardView = findViewById(R.id.tlim_hud_card)
        iconView = findViewById(R.id.tlim_hud_icon)
        volumeBar = findViewById(R.id.tlim_hud_volume_bar)
        titleView = findViewById(R.id.tlim_hud_title)
        visibility = View.GONE
    }

    fun show() {
        animate().cancel()
        alpha = 0f
        visibility = View.VISIBLE
        animate().alpha(1f).setDuration(180).start()
    }

    fun updateState(state: State, peakPower: Float) {
        when (state) {
            State.RECORDING -> {
                cardView.setBackgroundResource(R.drawable.tlim_bg_hud_recording)
                iconView.setImageResource(R.drawable.tlim_ic_mic)
                titleView.setText(R.string.tlim_hud_slide_up_cancel)
                titleView.setTextColor(ContextCompat.getColor(context, android.R.color.white))
                volumeBar.visibility = View.VISIBLE
                updateVolumeBarWidth(peakPower)
            }
            State.WILL_CANCEL -> {
                cardView.setBackgroundResource(R.drawable.tlim_bg_hud_cancel)
                iconView.setImageResource(R.drawable.tlim_ic_undo)
                titleView.setText(R.string.tlim_hud_release_cancel)
                titleView.setTextColor(ContextCompat.getColor(context, R.color.tlim_hud_cancel_text))
                volumeBar.visibility = View.GONE
            }
            State.TOO_SHORT -> {
                cardView.setBackgroundResource(R.drawable.tlim_bg_hud_recording)
                iconView.setImageResource(R.drawable.tlim_ic_exclamation)
                titleView.setText(R.string.tlim_hud_too_short)
                titleView.setTextColor(ContextCompat.getColor(context, android.R.color.white))
                volumeBar.visibility = View.GONE
            }
        }
    }

    fun updateCountdown(remainingSeconds: Int, peakPower: Float) {
        cardView.setBackgroundResource(R.drawable.tlim_bg_hud_recording)
        iconView.setImageResource(R.drawable.tlim_ic_mic)
        titleView.text = "还可以说 ${remainingSeconds.coerceAtLeast(1)} 秒"
        titleView.setTextColor(ContextCompat.getColor(context, android.R.color.white))
        volumeBar.visibility = View.VISIBLE
        updateVolumeBarWidth(peakPower)
    }

    fun dismiss() {
        animate().cancel()
        animate().alpha(0f).setDuration(180).withEndAction {
            visibility = View.GONE
        }.start()
    }

    private fun updateVolumeBarWidth(peakPower: Float) {
        val density = resources.displayMetrics.density
        val widthDp = (20f + peakPower.coerceIn(0f, 1f) * 60f)
        val lp = volumeBar.layoutParams
        lp.width = (widthDp * density).roundToInt()
        volumeBar.layoutParams = lp
    }
}
