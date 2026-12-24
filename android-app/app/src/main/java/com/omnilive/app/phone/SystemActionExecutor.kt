package com.omnilive.app.phone

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Phone Agent 4.0 Native Android System Executor (v5.0.0):
 * Deterministic 0.1-second OS API / Intent tools that bypass fragile UI tapping:
 * - Flashlight (CameraManager.setTorchMode)
 * - Alarm & Timer (AlarmClock Intents)
 * - Volume control (AudioManager music/alarm/call/ring)
 * - Direct Turn-by-Turn Navigation (Amap / Baidu / standard geo URI)
 */
class SystemActionExecutor(private val context: Context) {

    fun toggleFlashlight(enabled: Boolean): JSONObject {
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facingBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && facingBack
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (camId == null) {
                JSONObject().put("ok", false).put("error", "no_flashlight").put("message", "当前设备未检测到可用闪光灯。")
            } else {
                cm.setTorchMode(camId, enabled)
                JSONObject()
                    .put("ok", true)
                    .put("enabled", enabled)
                    .put("message", if (enabled) "已打开手机手电筒" else "已关闭手机手电筒")
            }
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("error", "torch_failed")
                .put("message", "手电筒切换失败（如正在使用摄像头可能被占用）：${err.message}")
        }
    }

    fun setAlarm(hour: Int, minute: Int, label: String): JSONObject {
        val (h, m) = clampAlarmTime(hour, minute)
        val cleanLabel = label.trim().ifBlank { "OmniLive 闹钟" }
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, h)
                putExtra(AlarmClock.EXTRA_MINUTES, m)
                putExtra(AlarmClock.EXTRA_MESSAGE, cleanLabel)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val timeStr = "%02d:%02d".format(h, m)
            JSONObject()
                .put("ok", true)
                .put("time", timeStr)
                .put("label", cleanLabel)
                .put("message", "已设定 $timeStr 闹钟（$cleanLabel）")
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("error", "alarm_failed").put("message", "设定闹钟失败：${err.message}")
        }
    }

    fun setTimer(seconds: Int, label: String): JSONObject {
        val sec = clampTimerSeconds(seconds)
        val cleanLabel = label.trim().ifBlank { "OmniLive 倒计时" }
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, sec)
                putExtra(AlarmClock.EXTRA_MESSAGE, cleanLabel)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            JSONObject()
                .put("ok", true)
                .put("seconds", sec)
                .put("label", cleanLabel)
                .put("message", "已启动 ${formatDuration(sec)} 倒计时（$cleanLabel）")
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("error", "timer_failed").put("message", "启动倒计时失败：${err.message}")
        }
    }

    fun setVolume(streamName: String, percent: Int): JSONObject {
        val pct = clampVolumePercent(percent)
        val (streamType, streamLabel) = resolveStream(streamName)
        return runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
            val targetIdx = ((maxVol * pct) / 100f).toInt().coerceIn(0, maxVol)
            am.setStreamVolume(streamType, targetIdx, AudioManager.FLAG_SHOW_UI)
            JSONObject()
                .put("ok", true)
                .put("stream", streamName)
                .put("percent", pct)
                .put("level", targetIdx)
                .put("max_level", maxVol)
                .put("message", "已将${streamLabel}音量调整为 $pct%")
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("error", "volume_failed").put("message", "调节音量失败：${err.message}")
        }
    }

    fun navigate(destination: String, mode: String): JSONObject {
        val cleanDest = destination.trim()
        if (cleanDest.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "empty_destination").put("message", "目的地不能为空")
        }
        val pm = context.packageManager
        val hasAmap = runCatching { pm.getLaunchIntentForPackage("com.autonavi.minimap") != null }.getOrDefault(false)
        val hasBaidu = runCatching { pm.getLaunchIntentForPackage("com.baidu.BaiduMap") != null }.getOrDefault(false)
        val uriStr = buildNavigationUri(cleanDest, mode, hasAmap = hasAmap, hasBaidu = hasBaidu)
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val provider = when {
                uriStr.startsWith("amapuri:") -> "高德地图"
                uriStr.startsWith("baidumap:") -> "百度地图"
                else -> "系统地图"
            }
            JSONObject()
                .put("ok", true)
                .put("destination", cleanDest)
                .put("map_app", provider)
                .put("uri", uriStr)
                .put("message", "已通过${provider}发起前往「$cleanDest」的导航")
        }.getOrElse { err ->
            // Fallback to generic geo URI if custom map URI scheme failed
            runCatching {
                val fallback = buildNavigationUri(cleanDest, mode, hasAmap = false, hasBaidu = false)
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallback)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                JSONObject().put("ok", true).put("destination", cleanDest).put("uri", fallback)
                    .put("message", "已通过系统地图发起前往「$cleanDest」的导航")
            }.getOrElse {
                JSONObject().put("ok", false).put("error", "nav_failed").put("message", "拉起导航失败：${err.message}")
            }
        }
    }

    companion object {
        fun clampAlarmTime(hour: Int, minute: Int): Pair<Int, Int> =
            hour.coerceIn(0, 23) to minute.coerceIn(0, 59)

        fun clampTimerSeconds(seconds: Int): Int = seconds.coerceIn(5, 86400)

        fun clampVolumePercent(percent: Int): Int = percent.coerceIn(0, 100)

        fun resolveStream(streamName: String): Pair<Int, String> = when (streamName.trim().lowercase()) {
            "alarm", "闹钟" -> AudioManager.STREAM_ALARM to "闹钟"
            "call", "voice", "通话" -> AudioManager.STREAM_VOICE_CALL to "通话"
            "ring", "notification", "铃声" -> AudioManager.STREAM_RING to "铃声"
            else -> AudioManager.STREAM_MUSIC to "媒体"
        }

        fun formatDuration(seconds: Int): String {
            val h = seconds / 3600
            val m = (seconds % 3600) / 60
            val s = seconds % 60
            return buildString {
                if (h > 0) append("${h}小时")
                if (m > 0) append("${m}分钟")
                if (s > 0 || isEmpty()) append("${s}秒")
            }
        }

        fun buildNavigationUri(destination: String, mode: String, hasAmap: Boolean, hasBaidu: Boolean): String {
            val enc = URLEncoder.encode(destination.trim(), "UTF-8")
            val normMode = mode.trim().lowercase()
            return when {
                hasAmap -> {
                    val t = when (normMode) {
                        "walk", "walking", "步行" -> "2"
                        "transit", "bus", "subway", "公交", "地铁" -> "1"
                        "bike", "cycling", "骑行" -> "3"
                        else -> "0" // driving
                    }
                    "amapuri://route/plan/?sourceApplication=OmniLive&dname=$enc&dev=0&t=$t"
                }
                hasBaidu -> {
                    val m = when (normMode) {
                        "walk", "walking", "步行" -> "walking"
                        "transit", "bus", "subway", "公交", "地铁" -> "transit"
                        "bike", "cycling", "骑行" -> "riding"
                        else -> "driving"
                    }
                    "baidumap://map/direction?destination=$enc&mode=$m&src=OmniLive"
                }
                else -> "geo:0,0?q=$enc"
            }
        }
    }
}
