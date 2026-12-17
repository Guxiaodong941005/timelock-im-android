package com.timelock.im.uikit.chat.widget

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.timelock.im.uikit.R
import com.timelock.im.uikit.audio.TLIMAudioManager
import com.timelock.im.uikit.config.TLIMEmojiHelper
import kotlin.math.ceil

/**
 * 底部多功能聊天输入栏（100% 复刻最新 iOS `TLIMChatInputBar.m`）。
 *
 * - 支持文本输入/回车发送/多行自增高
 * - 支持语音/键盘切换、按住说话、上滑取消、60s 上限与最后 10s 倒计时
 * - 支持 35 项 Emoji 面板（带退格键与高亮发送按钮）
 * - 支持更多插件面板（照片、拍摄、锁计划）
 */
class TLIMChatInputBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    interface Listener {
        fun onSendText(text: String)
        fun onSendVoice(filePath: String, durationSeconds: Int)
        fun onTapAlbum()
        fun onTapCamera()
        fun onTapPlanCard()
        fun onRequestRecordAudioPermission(): Boolean
        fun onRecordError(message: String)
        fun onPanelVisibilityChanged() {}
    }

    var listener: Listener? = null
    var recordHudOverlay: TLIMRecordHudOverlay? = null
    var currentUserIdProvider: (() -> String?)? = null

    val inputEditText: EditText
    private val btnVoiceToggle: ImageButton
    private val btnSpeak: TextView
    private val btnEmoji: ImageButton
    private val btnMorePlugin: ImageButton
    private val emojiPanel: View
    private val pluginPanel: View
    private val recyclerEmoji: RecyclerView
    private val btnEmojiDelete: ImageButton
    private val btnEmojiSend: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isVoiceMode = false
    private var isPressingSpeak = false
    private var isDraggingCancel = false
    private var speakDownY = 0f

    private val meterRunnable = object : Runnable {
        override fun run() {
            val recorder = TLIMAudioManager.getInstance()
            if (!isPressingSpeak || !recorder.isRecording) return
            val elapsed = recorder.currentRecordDurationSeconds
            if (elapsed >= TLIMAudioManager.MAX_RECORD_DURATION_SECONDS) {
                finishVoiceTouch(cancelled = isDraggingCancel)
                return
            }
            if (!isDraggingCancel) {
                val power = recorder.currentNormalizedPower()
                val remaining = ceil(TLIMAudioManager.MAX_RECORD_DURATION_SECONDS - elapsed).toInt()
                if (remaining <= 10) {
                    recordHudOverlay?.updateCountdown(remaining, power)
                } else {
                    recordHudOverlay?.updateState(TLIMRecordHudOverlay.State.RECORDING, power)
                }
            }
            mainHandler.postDelayed(this, 100L)
        }
    }

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.tlim_view_chat_input_bar, this, true)

        btnVoiceToggle = findViewById(R.id.tlim_btn_voice_toggle)
        inputEditText = findViewById(R.id.tlim_et_input)
        btnSpeak = findViewById(R.id.tlim_btn_speak)
        btnEmoji = findViewById(R.id.tlim_btn_emoji)
        btnMorePlugin = findViewById(R.id.tlim_btn_more_plugin)
        emojiPanel = findViewById(R.id.tlim_emoji_panel)
        pluginPanel = findViewById(R.id.tlim_plugin_panel)
        recyclerEmoji = findViewById(R.id.tlim_recycler_emoji)
        btnEmojiDelete = findViewById(R.id.tlim_btn_emoji_delete)
        btnEmojiSend = findViewById(R.id.tlim_btn_emoji_send)

        setupInputActions()
        setupEmojiPanel()
        setupPluginPanel()
        setupVoiceTouch()
    }

    private fun setupInputActions() {
        btnVoiceToggle.setOnClickListener { toggleVoiceMode() }
        btnEmoji.setOnClickListener { toggleEmojiPanel() }
        btnMorePlugin.setOnClickListener { togglePluginPanel() }

        // 兼顾多行自动换行与键盘显示「发送」动作键
        inputEditText.setHorizontallyScrolling(false)
        inputEditText.maxLines = 4
        inputEditText.setRawInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)

        inputEditText.setOnClickListener {
            hideAllPanels()
        }
        inputEditText.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) hideAllPanels()
        }

        inputEditText.setOnEditorActionListener { _, actionId, event ->
            val isEnter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || isEnter) {
                sendCurrentText()
                true
            } else {
                false
            }
        }

        inputEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateEmojiSendButtonState()
            }
        })
    }

    private fun setupEmojiPanel() {
        recyclerEmoji.layoutManager = GridLayoutManager(context, 7)
        recyclerEmoji.adapter = EmojiGridAdapter(TLIMEmojiHelper.ALL_EMOJIS) { emoji ->
            val editable = inputEditText.text
            val start = inputEditText.selectionStart.coerceAtLeast(0)
            val end = inputEditText.selectionEnd.coerceAtLeast(0)
            val min = minOf(start, end)
            val max = maxOf(start, end)
            editable.replace(min, max, emoji)
            inputEditText.setSelection(min + emoji.length)
            updateEmojiSendButtonState()
        }

        btnEmojiDelete.setOnClickListener {
            inputEditText.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            updateEmojiSendButtonState()
        }

        btnEmojiSend.setOnClickListener {
            sendCurrentText()
        }
        updateEmojiSendButtonState()
    }

    private fun setupPluginPanel() {
        findViewById<View>(R.id.tlim_plugin_album).setOnClickListener { listener?.onTapAlbum() }
        findViewById<View>(R.id.tlim_plugin_camera).setOnClickListener { listener?.onTapCamera() }
        findViewById<View>(R.id.tlim_plugin_plan).setOnClickListener { listener?.onTapPlanCard() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupVoiceTouch() {
        val cancelThresholdPx = 70f * resources.displayMetrics.density
        btnSpeak.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val hasPerm = listener?.onRequestRecordAudioPermission() == true
                    if (!hasPerm) return@setOnTouchListener true
                    speakDownY = event.rawY
                    startVoiceTouch()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isPressingSpeak) return@setOnTouchListener true
                    val movedUp = (speakDownY - event.rawY) > cancelThresholdPx
                    if (movedUp != isDraggingCancel) {
                        isDraggingCancel = movedUp
                        if (isDraggingCancel) {
                            recordHudOverlay?.updateState(TLIMRecordHudOverlay.State.WILL_CANCEL, 0f)
                        } else {
                            val power = TLIMAudioManager.getInstance().currentNormalizedPower()
                            recordHudOverlay?.updateState(TLIMRecordHudOverlay.State.RECORDING, power)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isPressingSpeak) {
                        finishVoiceTouch(cancelled = isDraggingCancel)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (isPressingSpeak) {
                        finishVoiceTouch(cancelled = true)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun startVoiceTouch() {
        isPressingSpeak = true
        isDraggingCancel = false
        btnSpeak.setBackgroundResource(R.drawable.tlim_bg_input_pressed)
        btnSpeak.setText(R.string.tlim_release_to_finish)

        val result = TLIMAudioManager.getInstance().startRecording(context, currentUserIdProvider?.invoke())
        if (result.isFailure) {
            isPressingSpeak = false
            resetSpeakButton()
            listener?.onRecordError(result.exceptionOrNull()?.localizedMessage ?: "启动录音失败，请重试")
            return
        }

        recordHudOverlay?.show()
        recordHudOverlay?.updateState(TLIMRecordHudOverlay.State.RECORDING, 0f)
        mainHandler.removeCallbacks(meterRunnable)
        mainHandler.postDelayed(meterRunnable, 100L)
    }

    private fun finishVoiceTouch(cancelled: Boolean) {
        isPressingSpeak = false
        mainHandler.removeCallbacks(meterRunnable)
        resetSpeakButton()

        if (cancelled) {
            TLIMAudioManager.getInstance().cancelRecording()
            recordHudOverlay?.dismiss()
            return
        }

        val result = TLIMAudioManager.getInstance().stopRecording()
        if (result.success && !result.filePath.isNullOrEmpty()) {
            recordHudOverlay?.dismiss()
            listener?.onSendVoice(result.filePath, result.durationSeconds)
        } else if (result.errorMsg == "说话时间太短") {
            recordHudOverlay?.updateState(TLIMRecordHudOverlay.State.TOO_SHORT, 0f)
            mainHandler.postDelayed({ recordHudOverlay?.dismiss() }, 600L)
        } else {
            recordHudOverlay?.dismiss()
        }
    }

    private fun resetSpeakButton() {
        btnSpeak.setBackgroundResource(R.drawable.tlim_bg_input_field)
        btnSpeak.setText(R.string.tlim_hold_to_talk)
        isDraggingCancel = false
    }

    private fun toggleVoiceMode() {
        isVoiceMode = !isVoiceMode
        if (isVoiceMode) {
            btnVoiceToggle.setImageResource(R.drawable.tlim_ic_keyboard)
            btnEmoji.setImageResource(R.drawable.tlim_ic_emoji)
            inputEditText.visibility = View.GONE
            btnSpeak.visibility = View.VISIBLE
            hideKeyboard()
            hideAllPanels()
        } else {
            btnVoiceToggle.setImageResource(R.drawable.tlim_ic_voice_toggle)
            inputEditText.visibility = View.VISIBLE
            btnSpeak.visibility = View.GONE
            showKeyboard()
        }
    }

    private fun toggleEmojiPanel() {
        if (emojiPanel.visibility == View.VISIBLE) {
            emojiPanel.visibility = View.GONE
            btnEmoji.setImageResource(R.drawable.tlim_ic_emoji)
            showKeyboard()
        } else {
            switchOutOfVoiceMode()
            hideKeyboard()
            pluginPanel.visibility = View.GONE
            emojiPanel.visibility = View.VISIBLE
            btnEmoji.setImageResource(R.drawable.tlim_ic_keyboard)
            updateEmojiSendButtonState()
            listener?.onPanelVisibilityChanged()
        }
    }

    private fun togglePluginPanel() {
        if (pluginPanel.visibility == View.VISIBLE) {
            pluginPanel.visibility = View.GONE
            showKeyboard()
        } else {
            switchOutOfVoiceMode()
            hideKeyboard()
            emojiPanel.visibility = View.GONE
            btnEmoji.setImageResource(R.drawable.tlim_ic_emoji)
            pluginPanel.visibility = View.VISIBLE
            listener?.onPanelVisibilityChanged()
        }
    }

    private fun switchOutOfVoiceMode() {
        if (isVoiceMode) {
            isVoiceMode = false
            btnVoiceToggle.setImageResource(R.drawable.tlim_ic_voice_toggle)
            inputEditText.visibility = View.VISIBLE
            btnSpeak.visibility = View.GONE
        }
    }

    private fun sendCurrentText() {
        val text = inputEditText.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        listener?.onSendText(text)
        inputEditText.setText("")
        updateEmojiSendButtonState()
    }

    fun updateEmojiSendButtonState() {
        val enabled = !inputEditText.text?.toString()?.trim().isNullOrEmpty()
        btnEmojiSend.isEnabled = enabled
        if (enabled) {
            btnEmojiSend.setBackgroundResource(R.drawable.tlim_bg_emoji_send_enabled)
            btnEmojiSend.setTextColor(ContextCompat.getColor(context, android.R.color.white))
        } else {
            btnEmojiSend.setBackgroundResource(R.drawable.tlim_bg_emoji_send_disabled)
            btnEmojiSend.setTextColor(ContextCompat.getColor(context, R.color.tlim_text_read_status))
        }
    }

    fun hideAllPanels() {
        emojiPanel.visibility = View.GONE
        pluginPanel.visibility = View.GONE
        btnEmoji.setImageResource(R.drawable.tlim_ic_emoji)
    }

    fun dismissKeyboardAndPanels() {
        if (isPressingSpeak || TLIMAudioManager.getInstance().isRecording) {
            finishVoiceTouch(cancelled = true)
        }
        hideKeyboard()
        hideAllPanels()
    }

    private fun showKeyboard() {
        inputEditText.requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(inputEditText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        inputEditText.clearFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(inputEditText.windowToken, 0)
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(meterRunnable)
        super.onDetachedFromWindow()
    }

    private class EmojiGridAdapter(
        private val emojis: List<String>,
        private val onClick: (String) -> Unit
    ) : RecyclerView.Adapter<EmojiGridAdapter.VH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.tlim_item_emoji, parent, false)
            return VH(view as TextView)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val emoji = emojis[position]
            holder.textView.text = emoji
            holder.textView.setOnClickListener { onClick(emoji) }
        }

        override fun getItemCount(): Int = emojis.size

        class VH(val textView: TextView) : RecyclerView.ViewHolder(textView)
    }
}
