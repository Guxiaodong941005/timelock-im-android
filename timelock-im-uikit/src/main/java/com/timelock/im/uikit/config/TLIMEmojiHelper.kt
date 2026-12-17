package com.timelock.im.uikit.config

/**
 * 表情工具类（与 iOS `EaseEmojiHelper.m` 35 个表情及环信历史编码映射 100% 一致）。
 */
object TLIMEmojiHelper {
    @JvmField
    val ALL_EMOJIS: List<String> = listOf(
        "😊", "😃", "😉", "😮", "😋", "😎", "😡",
        "😖", "😳", "😞", "😭", "😐", "😇", "😬",
        "😆", "😱", "🎅", "😴", "😕", "😷", "😯",
        "😏", "😑", "💖", "💔", "🌙", "🌟", "🌞",
        "🌈", "😍", "😚", "💋", "🌹", "🍂", "👍"
    )

    private val LEGACY_EMOJI_MAP: Map<String, String> = linkedMapOf(
        "[):]" to "😊",
        "[:D]" to "😃",
        "[;)]" to "😉",
        "[:-o]" to "😮",
        "[:p]" to "😋",
        "[(H)]" to "😎",
        "[:@]" to "😡",
        "[:s]" to "😖",
        "[:$]" to "😳",
        "[:(]" to "😞",
        "[:'(]" to "😭",
        "[:|]" to "😐",
        "[(a)]" to "😇",
        "[8o|]" to "😬",
        "[8-|]" to "😆",
        "[+o(]" to "😱",
        "[<o)]" to "🎅",
        "[|-)]" to "😴",
        "[*-)]" to "😕",
        "[:-#]" to "😷",
        "[:-*]" to "😯",
        "[^o)]" to "😏",
        "[8-)]" to "😑",
        "[(|)]" to "💖",
        "[(u)]" to "💔",
        "[(S)]" to "🌙",
        "[(*)]" to "🌟",
        "[(#)]" to "🌞",
        "[(R)]" to "🌈",
        "[(})]" to "😚",
        "[({)]" to "😍",
        "[(k)]" to "💋",
        "[(F)]" to "🌹",
        "[(W)]" to "🍂",
        "[(D)]" to "👍"
    )

    /**
     * 将环信历史文本表情符（如 `[):]`）转换为标准 Unicode Emoji，兼容历史跨端消息。
     */
    @JvmStatic
    fun convertLegacyEmoji(raw: String?): String {
        if (raw.isNullOrEmpty() || !raw.contains("[")) return raw.orEmpty()
        var result: String = raw
        for ((token, emoji) in LEGACY_EMOJI_MAP) {
            if (result.contains(token)) {
                result = result.replace(token, emoji)
            }
        }
        return result
    }
}
