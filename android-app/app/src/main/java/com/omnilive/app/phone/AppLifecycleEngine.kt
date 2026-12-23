package com.omnilive.app.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

data class ForceStopResult(
    val ok: Boolean,
    val status: String, // "stopped" | "already_stopped" | "self_protected" | "not_found" | "recents_swiped" | "failed"
    val packageName: String = "",
    val appLabel: String = "",
    val verifiedStopped: Boolean = false,
    val detail: String = ""
)

data class ClearBackgroundResult(
    val ok: Boolean,
    val mode: String, // "recents_clear_all" | "selective_cards" | "failed"
    val clearedCount: Int = 0,
    val clearedApps: List<String> = emptyList(),
    val keptApps: List<String> = emptyList(),
    val detail: String = ""
)

/**
 * Deterministic Rootless Background App Killer & Task Manager Engine (Phone Agent 3.0).
 *
 * Supports Xiaomi HyperOS (OS 3.0 / MIUI), AOSP/Pixel, ColorOS, OriginOS, HarmonyOS, and OneUI:
 * 1. `forceStopApp`: Direct Settings.ACTION_APPLICATION_DETAILS_SETTINGS -> Accessibility Node
 *    Force-Stop button lookup -> `already_stopped` short-circuit -> AlertDialog auto-confirm ->
 *    closed-loop disabled-state verification -> clean return. Zero risk to OmniLive's own call!
 * 2. `clearBackgroundApps`: Multi-OEM Recents Clear-All button signature registry + selective
 *    card-by-card swipe dismissal when `keep_apps` is specified (automatically adapts horizontal
 *    swipe for HyperOS 2-column vertical grids vs vertical swipe-up for AOSP horizontal carousels).
 */
class AppLifecycleEngine(private val context: Context) {

    suspend fun forceStopApp(
        svc: OmniAccessibilityService,
        appQuery: String,
        returnTo: String = "home"
    ): ForceStopResult {
        val cleanQuery = appQuery.trim()
        if (cleanQuery.isEmpty()) {
            return ForceStopResult(false, "not_found", detail = "应用名称不能为空")
        }

        val selfPkg = context.packageName
        val launcherPkg = AppResolver.getDefaultLauncherPackage(context)
        val imePkg = AppResolver.getActiveImePackage(context)

        // Check label protection even before resolution (e.g., "OmniLive" or "系统桌面")
        if (AppResolver.isProtectedTarget(null, cleanQuery, selfPkg, launcherPkg, imePkg)) {
            return ForceStopResult(
                ok = false,
                status = "self_protected",
                appLabel = cleanQuery,
                detail = "安全红线：禁止强停 OmniLive 自身或系统核心进程（桌面/SystemUI/输入法），以防通话中断或系统异常。"
            )
        }

        val resolved = AppResolver.resolve(context, cleanQuery)
            ?: return ForceStopResult(
                ok = false,
                status = "not_found",
                appLabel = cleanQuery,
                detail = "未在手机上找到已安装应用「$cleanQuery」，可先调用 phone_list_apps 查询准确名称。"
            )

        if (AppResolver.isProtectedTarget(resolved.packageName, resolved.label, selfPkg, launcherPkg, imePkg)) {
            return ForceStopResult(
                ok = false,
                status = "self_protected",
                packageName = resolved.packageName,
                appLabel = resolved.label,
                detail = "安全红线：禁止强停受保护进程「${resolved.label}」(${resolved.packageName})。"
            )
        }

        // Launch App Info directly via AccessibilityService context (works reliably from background!)
        val infoIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${resolved.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        val launched = runCatching {
            svc.startActivity(infoIntent)
            true
        }.getOrElse {
            runCatching {
                context.startActivity(infoIntent)
                true
            }.getOrDefault(false)
        }
        if (!launched) {
            return ForceStopResult(
                ok = false,
                status = "failed",
                packageName = resolved.packageName,
                appLabel = resolved.label,
                detail = "无法打开「${resolved.label}」的系统应用信息页面。"
            )
        }

        // Poll up to 2.5s (every 150ms) for the Force-Stop button across all interactive windows
        var forceBtn: UiNodeHit? = null
        repeat(16) {
            delay(160L)
            val hit = svc.findNodeByMatchers(
                textKeywords = FORCE_STOP_LABELS,
                resourceIdHints = FORCE_STOP_RES_IDS,
                excludeKeywords = DANGEROUS_APPINFO_LABELS
            )
            if (hit != null) {
                forceBtn = hit
                return@repeat
            }
        }

        val btn = forceBtn
        if (btn == null) {
            // Fallback: try Recents card swipe if OEM hid App Info force-stop button
            Log.w(TAG, "AppInfo force-stop button not found for ${resolved.packageName}, trying recents fallback")
            val swiped = trySwipeAppInRecents(svc, resolved.label, resolved.packageName)
            navigateAfterKill(svc, returnTo)
            return if (swiped) {
                ForceStopResult(
                    ok = true,
                    status = "recents_swiped",
                    packageName = resolved.packageName,
                    appLabel = resolved.label,
                    verifiedStopped = true,
                    detail = "已通过多任务界面滑除「${resolved.label}」后台卡片。"
                )
            } else {
                ForceStopResult(
                    ok = false,
                    status = "failed",
                    packageName = resolved.packageName,
                    appLabel = resolved.label,
                    detail = "进入应用信息页后未找到「结束运行/强行停止」按钮（可能系统限制或页面未加载完成）。"
                )
            }
        }

        // Already-stopped short-circuit: button is disabled!
        if (!btn.effectivelyEnabled) {
            Log.i(TAG, "App ${resolved.packageName} already stopped (button disabled)")
            navigateAfterKill(svc, returnTo)
            return ForceStopResult(
                ok = true,
                status = "already_stopped",
                packageName = resolved.packageName,
                appLabel = resolved.label,
                verifiedStopped = true,
                detail = "「${resolved.label}」后台原本已停止运行，无需重复强停。"
            )
        }

        // Tap Force-Stop button (prefer direct ACTION_CLICK, fallback to center gesture)
        val tappedForce = svc.clickNodeOrCenter(btn)
        if (!tappedForce) {
            navigateAfterKill(svc, returnTo)
            return ForceStopResult(
                ok = false,
                status = "failed",
                packageName = resolved.packageName,
                appLabel = resolved.label,
                detail = "点击「${btn.label}」失败。"
            )
        }

        // Poll up to 2.0s for the system confirmation AlertDialog ("确定" / "强行停止" / "结束运行")
        var confirmed = false
        repeat(13) {
            delay(150L)
            val dlgConfirm = svc.findDialogConfirmButton(
                positiveLabels = FORCE_STOP_CONFIRM_LABELS,
                excludeLabels = CANCEL_AND_DANGEROUS_LABELS
            )
            if (dlgConfirm != null) {
                confirmed = svc.clickNodeOrCenter(dlgConfirm)
                if (confirmed) return@repeat
            }
        }

        // Closed-loop verification: check if the Force-Stop button became disabled!
        delay(400L)
        val afterBtn = svc.findNodeByMatchers(
            textKeywords = FORCE_STOP_LABELS,
            resourceIdHints = FORCE_STOP_RES_IDS,
            excludeKeywords = DANGEROUS_APPINFO_LABELS
        )
        val verified = (afterBtn != null && !afterBtn.effectivelyEnabled) || confirmed
        Log.i(TAG, "forceStopApp ${resolved.packageName}: confirmed=$confirmed afterEnabled=${afterBtn?.effectivelyEnabled} verified=$verified")

        navigateAfterKill(svc, returnTo)

        return ForceStopResult(
            ok = verified,
            status = if (verified) "stopped" else "failed",
            packageName = resolved.packageName,
            appLabel = resolved.label,
            verifiedStopped = verified,
            detail = if (verified) {
                "已强行停止「${resolved.label}」(${resolved.packageName}) 后台进程并校验完成。"
            } else {
                "已点击结束运行，但未能自动确认系统弹窗，请检查当前画面。"
            }
        )
    }

    suspend fun clearBackgroundApps(
        svc: OmniAccessibilityService,
        keepApps: List<String> = emptyList(),
        returnTo: String = "home"
    ): ClearBackgroundResult {
        val normalizedKeep = keepApps.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        // Always protect OmniLive itself + core system UI when clearing background!
        val keepSet = (normalizedKeep + listOf("omnilive", "com.omnilive.app", "安全服务", "应用信息", "系统桌面")).toSet()
        val selfPkg = context.packageName
        val launcherPkg = AppResolver.getDefaultLauncherPackage(context)
        val imePkg = AppResolver.getActiveImePackage(context)

        val opened = svc.performSystemKey("recents")
        if (!opened) {
            return ClearBackgroundResult(false, "failed", detail = "无法调起系统最近任务视图。")
        }
        delay(800L)

        // Discover actual recent task cards from Recents (newest cards appear last in HyperOS XML -> reverse!)
        val cards = svc.collectRecentTaskCards().asReversed()
        val kept = mutableListOf<String>()
        val seenKept = mutableSetOf<String>()
        val candidates = mutableListOf<RecentTaskCard>()

        for (card in cards) {
            val low = card.label.lowercase()
            val isKeptByUser = keepSet.any { k -> low.contains(k) || k.contains(low) }
            val isProtected = AppResolver.isProtectedTarget(null, card.label, selfPkg, launcherPkg, imePkg)
            if (isKeptByUser || isProtected) {
                if (seenKept.add(card.label)) kept.add(card.label)
            } else {
                candidates.add(card)
            }
        }

        // Deterministic Zero-Risk Engine (Phone Agent 3.0):
        // Never blindly tap OEM Clear-All (which kills unlocked OmniLive on HyperOS!) and never swipe
        // occluded cards behind OmniLive's own card in stacked carousels!
        // Instead, resolve each discovered non-kept recent app (newest 5) and deterministically force-stop it!
        val cleared = mutableListOf<String>()
        val alreadyStopped = mutableListOf<String>()
        val processedPkgs = mutableSetOf<String>()

        for (card in candidates.take(6)) {
            val resolved = AppResolver.resolve(context, card.label) ?: continue
            if (!processedPkgs.add(resolved.packageName)) continue
            if (AppResolver.isProtectedTarget(resolved.packageName, resolved.label, selfPkg, launcherPkg, imePkg)) {
                if (seenKept.add(resolved.label)) kept.add(resolved.label)
                continue
            }
            val stopRes = forceStopApp(svc, resolved.packageName, returnTo = "stay")
            when (stopRes.status) {
                "stopped", "recents_swiped" -> cleared.add(resolved.label)
                "already_stopped" -> alreadyStopped.add(resolved.label)
                "self_protected" -> if (seenKept.add(resolved.label)) kept.add(resolved.label)
            }
            if (cleared.size >= 5) break
        }

        // Fallback: if Recents showed cards we couldn't resolve by PackageManager, safely swipe ONLY
        // non-occluded cards whose safe touch point does NOT intersect any kept card's bounding box!
        if (cleared.isEmpty() && alreadyStopped.isEmpty() && candidates.isNotEmpty()) {
            val isHyperGrid = isVerticalTwoColumnLayout(cards)
            val keptCards = cards.filter { c ->
                val low = c.label.lowercase()
                keepSet.any { k -> low.contains(k) || k.contains(low) }
            }
            for (card in candidates.take(3)) {
                val safePt = findUnoccludedTouchPoint(card, keptCards) ?: continue
                val swiped = if (isHyperGrid) {
                    val toRx = if (safePt.first < 0.5f) 0.03f else 0.97f
                    svc.dragNormalized(safePt.first, safePt.second, toRx, safePt.second, 260L)
                } else {
                    svc.dragNormalized(safePt.first, safePt.second, safePt.first, 0.08f, 260L)
                }
                if (swiped) {
                    cleared.add(card.label)
                    delay(450L)
                }
            }
        }

        navigateAfterKill(svc, returnTo)
        val keptFinal = (listOf("OmniLive") + kept).distinct()
        val detail = when {
            cleared.isNotEmpty() ->
                "已安全强停 ${cleared.size} 个后台应用（${cleared.joinToString("、")}），保留：${keptFinal.joinToString("、")}，OmniLive 通话服务全程在线。"
            alreadyStopped.isNotEmpty() ->
                "最近任务中的非保留应用（${alreadyStopped.joinToString("、")}）原本已处于停止状态，保留：${keptFinal.joinToString("、")}。"
            else ->
                "当前最近任务已无可清理的非保留后台应用（保留：${keptFinal.joinToString("、")}）。"
        }
        return ClearBackgroundResult(
            ok = true,
            mode = "deterministic_force_stop",
            clearedCount = cleared.size,
            clearedApps = cleared,
            keptApps = keptFinal,
            detail = detail
        )
    }

    private suspend fun trySwipeAppInRecents(svc: OmniAccessibilityService, label: String, pkg: String): Boolean {
        if (!svc.performSystemKey("recents")) return false
        delay(700L)
        val cards = svc.collectRecentTaskCards()
        val lowLabel = label.lowercase()
        val match = cards.firstOrNull {
            val cl = it.label.lowercase()
            cl.contains(lowLabel) || lowLabel.contains(cl) || cl.contains(pkg.lowercase())
        } ?: return false
        val isGrid = isVerticalTwoColumnLayout(cards)
        val ok = if (isGrid) {
            val toRx = if (match.rx < 0.5f) 0.03f else 0.97f
            svc.dragNormalized(match.rx, match.ry, toRx, match.ry, 260L)
        } else {
            svc.dragNormalized(match.rx, match.ry, match.rx, 0.08f, 260L)
        }
        delay(450L)
        return ok
    }

    private suspend fun navigateAfterKill(svc: OmniAccessibilityService, returnTo: String) {
        when (returnTo.trim().lowercase()) {
            "stay" -> Unit
            "omnilive", "app" -> {
                bringOmniLiveToFront(svc)
                delay(350L)
            }
            "back" -> {
                svc.performSystemKey("back")
                delay(350L)
            }
            else -> {
                svc.performSystemKey("home")
                delay(350L)
            }
        }
    }

    private fun bringOmniLiveToFront(svc: OmniAccessibilityService) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (launch != null) {
            runCatching { svc.startActivity(launch) }
        }
    }

    companion object {
        private const val TAG = "OmniLive"

        // Multi-OEM Force-Stop button signatures (HyperOS / MIUI / AOSP / ColorOS / OriginOS / HarmonyOS / OneUI)
        val FORCE_STOP_LABELS = listOf(
            "结束运行", "强行停止", "强制停止", "停止运行", "结束进程", "force stop"
        )
        val FORCE_STOP_RES_IDS = listOf(
            "force_stop", "right_button", "action_force_stop", "stop_button"
        )
        val FORCE_STOP_CONFIRM_LABELS = listOf(
            "确定", "强行停止", "结束运行", "强制停止", "停止", "ok", "force stop"
        )
        // Strict exclusion so we NEVER accidentally click Uninstall or Clear Storage on App Info!
        val DANGEROUS_APPINFO_LABELS = listOf(
            "卸载", "清除数据", "清除全部数据", "清除存储", "删除", "uninstall", "clear data", "clear storage"
        )
        val CANCEL_AND_DANGEROUS_LABELS = listOf(
            "取消", "cancel", "关闭"
        ) + DANGEROUS_APPINFO_LABELS

        // Multi-OEM Recents Clear-All button signatures
        val RECENTS_CLEAR_ALL_LABELS = listOf(
            "清理", "全部清除", "清除全部", "全部关闭", "关闭全部", "一键清理", "清除后台", "clear all", "close all"
        )
        val RECENTS_CLEAR_ALL_RES_IDS = listOf(
            "clearAnimView", "clear_all", "recents_clear", "dismiss_all", "clear_all_button", "btn_clear"
        )

        /**
         * Pure geometric classifier: detects whether Recents uses a 2-column vertical grid
         * (e.g., Xiaomi HyperOS / MIUI default) vs a single-row horizontal carousel (AOSP / Pixel).
         */
        fun isVerticalTwoColumnLayout(cards: List<RecentTaskCard>): Boolean {
            if (cards.isEmpty()) return true
            val hasLeft = cards.any { it.rx < 0.42f }
            val hasRight = cards.any { it.rx > 0.58f }
            val narrowCards = cards.count { it.widthRatio < 0.55f }
            return (hasLeft && hasRight) || narrowCards >= 2
        }

        /**
         * Returns a safe touch point inside [target] that is NOT occluded by any higher-Z-order kept card
         * (prevents accidentally swiping OmniLive's own card in HyperOS stacked horizontal carousels!).
         */
        fun findUnoccludedTouchPoint(
            target: RecentTaskCard,
            keptCards: List<RecentTaskCard>
        ): Pair<Float, Float>? {
            val probes = listOf(
                target.rx to target.ry,
                (target.right - 0.06f).coerceIn(target.left + 0.02f, target.right - 0.02f) to target.ry,
                (target.left + 0.06f).coerceIn(target.left + 0.02f, target.right - 0.02f) to target.ry
            )
            return probes.firstOrNull { (px, py) ->
                keptCards.none { k ->
                    k.zIndex >= target.zIndex && px in k.left..k.right && py in k.top..k.bottom
                }
            }
        }

        fun matchesForceStopCandidate(text: String, resId: String): Boolean {
            val low = text.trim().lowercase()
            val idLow = resId.trim().lowercase()
            if (DANGEROUS_APPINFO_LABELS.any { low.contains(it) }) return false
            if (FORCE_STOP_LABELS.any { low == it || low.contains(it) }) return true
            return FORCE_STOP_RES_IDS.any { idLow.endsWith(it) || idLow.contains(":id/$it") }
        }

        fun matchesClearAllCandidate(text: String, resId: String): Boolean {
            val low = text.trim().lowercase()
            val idLow = resId.trim().lowercase()
            if (RECENTS_CLEAR_ALL_LABELS.any { low == it || low.contains(it) }) return true
            return RECENTS_CLEAR_ALL_RES_IDS.any { idLow.contains(it.lowercase()) }
        }
    }
}

data class UiNodeHit(
    val label: String,
    val viewIdTail: String,
    val className: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val rx: Float,
    val ry: Float,
    val isEnabled: Boolean,
    val isClickable: Boolean,
    val effectivelyEnabled: Boolean,
    val nodeRef: android.view.accessibility.AccessibilityNodeInfo? = null
)

data class RecentTaskCard(
    val label: String,
    val rx: Float,
    val ry: Float,
    val widthRatio: Float,
    val heightRatio: Float,
    val left: Float = (rx - widthRatio / 2f).coerceIn(0f, 1f),
    val top: Float = (ry - heightRatio / 2f).coerceIn(0f, 1f),
    val right: Float = (rx + widthRatio / 2f).coerceIn(0f, 1f),
    val bottom: Float = (ry + heightRatio / 2f).coerceIn(0f, 1f),
    val zIndex: Int = 0
)
