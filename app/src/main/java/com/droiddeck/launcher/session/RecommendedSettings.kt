package com.droiddeck.launcher.session

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.gpu.VulkanInfo

/**
 * Рекомендуемые настройки. Выставляются один раз за всё время работы приложения
 * (при первом запуске) по характеристикам устройства. Дальше выбор за пользователем.
 */
object RecommendedSettings {
    private const val TAG = "RecommendedSettings"
    private const val FILE = "recommended"
    private const val DONE = "applied_v1"
    private const val MIN_RAM_BYTES = 4L * 1024 * 1024 * 1024
    private val WEAK_MALI = setOf(31, 51, 52, 57, 71, 72)

    fun maliModel(deviceName: String): Int? =
        Regex("""(?i)(?:mali|immortalis)[-\s]*g(\d{2,3})""").find(deviceName)?.groupValues?.get(1)?.toIntOrNull()

    /** true = слабое устройство (интерфейс Steam на CPU), false = обычное (GPU), null = не удалось определить. */
    fun steamUiOnCpu(totalRamBytes: Long, vulkanDevice: String): Boolean? {
        if (totalRamBytes in 1 until MIN_RAM_BYTES) return true
        val model = maliModel(vulkanDevice) ?: return null
        return model in WEAK_MALI
    }

    /** Выполняется один раз. [onApplied] вызывается в главном потоке, только если настройка была выставлена. */
    fun applyOnce(context: Context, onApplied: (cpu: Boolean) -> Unit) {
        val app = context.applicationContext
        val p = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (p.getBoolean(DONE, false)) return
        p.edit().putBoolean(DONE, true).apply()
        if (DeviceSupport.adreno()) return
        Thread {
            val mi = ActivityManager.MemoryInfo()
            (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
            val device = runCatching { VulkanInfo.query()["device"] }.getOrNull().orEmpty()
            val cpu = steamUiOnCpu(mi.totalMem, device)
            Log.i(TAG, "ram=${mi.totalMem} gpu='$device' -> steam ui " +
                when (cpu) { true -> "CPU"; false -> "GPU"; null -> "unchanged" })
            if (cpu == null) return@Thread
            SessionPrefs.setSteamUiCpu(app, cpu)
            Handler(Looper.getMainLooper()).post { onApplied(cpu) }
        }.start()
    }
}
