package com.timelock.im.sdk

import android.os.Build
import java.util.Locale

/**
 * 国内 Android 厂商离线推送通道。wireName 为与服务端约定的稳定标识（全小写），
 * 客户端 AUTH 上报后由服务端路由到对应厂商推送服务。
 *
 * 仅支持国内厂商通道，不支持 FCM。各通道凭证由宿主在服务端配置（im.push.<channel>.*）。
 */
enum class TLIMPushChannel(val wireName: String) {
    HUAWEI("huawei"),
    XIAOMI("xiaomi"),
    OPPO("oppo"),
    VIVO("vivo"),
    HONOR("honor"),
    MEIZU("meizu");

    companion object {
        /**
         * 按设备厂商推测推送通道，仅作为默认参考：
         * - 集成哪家厂商推送 SDK 应以宿主 App 的实际选择为准，能用哪家通道取决于
         *   设备是否搭载对应厂商服务框架（如华为设备无 HMS Core 时华为推送不可用）
         * - 无法识别时返回 null（如刷机/海外 ROM/小众品牌），此时离线推送不可用
         */
        @JvmStatic
        fun fromManufacturer(manufacturer: String? = Build.MANUFACTURER): TLIMPushChannel? {
            val normalized = manufacturer?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when {
                normalized.startsWith("huawei") -> HUAWEI
                normalized.startsWith("honor") -> HONOR
                normalized.startsWith("xiaomi") || normalized.startsWith("redmi") -> XIAOMI
                normalized.startsWith("oppo") || normalized.startsWith("realme") || normalized.startsWith("oneplus") -> OPPO
                normalized.startsWith("vivo") || normalized.startsWith("iqoo") -> VIVO
                normalized.startsWith("meizu") -> MEIZU
                else -> null
            }
        }
    }
}
