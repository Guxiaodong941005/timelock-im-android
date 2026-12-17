package com.timelock.im.sdk.model

/**
 * 用户资料模型（对标环信 EMUserInfo，兼容 iOS UserInfoStore VIP 与星标好友映射）。
 */
data class TLIMUserInfo(
    var userId: String = "",
    var nickname: String = "",
    var avatarUrl: String = "",
    var phone: String = "",
    var birth: String = "",
    var gender: Int = 0,
    /** VIP 类型标识："101" 普通 VIP，"102" 超级 VIP，"0" 普通用户（对齐 iOS EMUserInfo.ext） */
    var vipType: String = "0",
    /** 是否星标好友（对齐 iOS EMUserInfo.sign == "1"） */
    var isStarFriend: Boolean = false
) {
    val isNormalVip: Boolean get() = vipType == VIP_NORMAL
    val isSuperVip: Boolean get() = vipType == VIP_SUPER

    companion object {
        const val VIP_NONE = "0"
        const val VIP_NORMAL = "101"
        const val VIP_SUPER = "102"
    }
}
