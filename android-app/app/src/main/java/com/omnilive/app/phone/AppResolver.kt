package com.omnilive.app.phone

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings

data class InstalledAppEntry(
    val label: String,
    val packageName: String
)

data class ResolvedApp(
    val packageName: String,
    val label: String,
    val matchSource: String // "alias" | "package_name" | "installed_exact" | "installed_fuzzy"
)

/**
 * Pure, testable Android App Resolver & Protected-Process Guard (Phone Agent 3.0).
 * Combines 80+ high-frequency Chinese/English aliases with live PackageManager launcher scanning
 * and fuzzy character-overlap fallback so AI reliably finds & manages installed apps.
 */
object AppResolver {

    val aliasPackages: Map<String, String> = mapOf(
        // Messaging & Social
        "微信" to "com.tencent.mm",
        "wechat" to "com.tencent.mm",
        "qq" to "com.tencent.mobileqq",
        "企业微信" to "com.tencent.wework",
        "飞书" to "com.ss.android.lark",
        "lark" to "com.ss.android.lark",
        "钉钉" to "com.alibaba.android.rimet",
        "小红书" to "com.xingin.xhs",
        "xiaohongshu" to "com.xingin.xhs",
        "微博" to "com.sina.weibo",
        "知乎" to "com.zhihu.android",
        "豆瓣" to "com.douban.frodo",
        "领英" to "com.linkedin.android",
        "linkedin" to "com.linkedin.android",
        "telegram" to "org.telegram.messenger",
        "whatsapp" to "com.whatsapp",
        // Video & Music
        "抖音" to "com.ss.android.ugc.aweme",
        "douyin" to "com.ss.android.ugc.aweme",
        "快手" to "com.smile.gifmaker",
        "哔哩哔哩" to "tv.danmaku.bili",
        "b站" to "tv.danmaku.bili",
        "bilibili" to "tv.danmaku.bili",
        "爱奇艺" to "com.qiyi.video",
        "腾讯视频" to "com.tencent.qqlive",
        "优酷" to "com.youku.phone",
        "芒果tv" to "com.hunantv.imgo.activity",
        "youtube" to "com.google.android.youtube",
        "网易云音乐" to "com.netease.cloudmusic",
        "网易云" to "com.netease.cloudmusic",
        "qq音乐" to "com.tencent.qqmusic",
        "酷狗音乐" to "com.kugou.android",
        "喜马拉雅" to "com.ximalaya.ting.android",
        "spotify" to "com.spotify.music",
        // Commerce, Finance & Food
        "支付宝" to "com.eg.android.AlipayGphone",
        "alipay" to "com.eg.android.AlipayGphone",
        "淘宝" to "com.taobao.taobao",
        "京东" to "com.jingdong.app.mall",
        "拼多多" to "com.xunmeng.pinduoduo",
        "美团" to "com.sankuai.meituan",
        "饿了么" to "me.ele",
        "大众点评" to "com.dianping.v1",
        "闲鱼" to "com.taobao.idlefish",
        "得物" to "com.shizhuang.duapp",
        "盒马" to "com.wudaokou.hippo",
        "瑞幸咖啡" to "com.lucky.luckyclient",
        "瑞幸" to "com.lucky.luckyclient",
        "小米商城" to "com.xiaomi.shop",
        // Travel & Maps
        "高德地图" to "com.autonavi.minimap",
        "高德" to "com.autonavi.minimap",
        "百度地图" to "com.baidu.BaiduMap",
        "腾讯地图" to "com.tencent.map",
        "滴滴出行" to "com.sdu.didi.psnger",
        "滴滴" to "com.sdu.didi.psnger",
        "携程" to "ctrip.android.view",
        "携程旅行" to "ctrip.android.view",
        "12306" to "com.MobileTicket",
        "铁路12306" to "com.MobileTicket",
        "航旅纵横" to "com.umetrip.android.msky.app",
        "飞猪" to "com.taobao.trip",
        // Productivity & AI
        "wps" to "com.wps.moffice_eng",
        "wps office" to "com.wps.moffice_eng",
        "chatgpt" to "com.openai.chatgpt",
        "豆包" to "com.larus.nova",
        "deepseek" to "com.deepseek.chat",
        "kimi" to "com.moonshot.kimichat",
        "元宝" to "com.tencent.hunyuan.app.chat",
        "百度" to "com.baidu.searchbox",
        "夸克" to "com.quark.browser",
        // Games
        "王者荣耀" to "com.tencent.tmgp.sgame",
        "王者" to "com.tencent.tmgp.sgame",
        "honor of kings" to "com.tencent.tmgp.sgame",
        "王者营地" to "com.tencent.gamehelper.smoba",
        "和平精英" to "com.tencent.tmgp.pubgmhd",
        "吃鸡" to "com.tencent.tmgp.pubgmhd",
        "原神" to "com.miHoYo.Yuanshen",
        "崩坏星穹铁道" to "com.miHoYo.hkrpg",
        "星穹铁道" to "com.miHoYo.hkrpg",
        "金铲铲之战" to "com.tencent.jkchess",
        "金铲铲" to "com.tencent.jkchess",
        // System & OEM Utilities (safe to open/close; protected list blocks core system processes!)
        "设置" to "com.android.settings",
        "系统设置" to "com.android.settings",
        "settings" to "com.android.settings",
        "浏览器" to "com.android.browser",
        "chrome" to "com.android.chrome",
        "相机" to "com.android.camera",
        "计算器" to "com.miui.calculator",
        "calculator" to "com.miui.calculator",
        "笔记" to "com.miui.notes",
        "小米笔记" to "com.miui.notes",
        "便签" to "com.miui.notes",
        "时钟" to "com.android.deskclock",
        "闹钟" to "com.android.deskclock",
        "日历" to "com.android.calendar",
        "相册" to "com.miui.gallery",
        "图库" to "com.miui.gallery",
        "文件管理" to "com.android.fileexplorer"
    )

    private val coreProtectedPackages = setOf(
        "com.omnilive.app",
        "android",
        "com.android.systemui",
        "com.android.phone",
        "com.android.telecom",
        "com.android.server.telecom",
        "com.android.incallui",
        "com.miui.home",
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
        "com.oppo.launcher",
        "com.bbk.launcher2",
        "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.android.launcher3",
        "com.miui.securitycenter"
    )

    private val protectedKeywords = listOf(
        "omnilive", "系统桌面", "桌面", "systemui", "输入法", "电话", "通话服务"
    )

    /**
     * Pure JVM-testable resolution across installed launcher apps + alias map.
     * Prefer actually-installed packages when an alias maps to an OEM-specific variant
     * (e.g. "计算器" -> `com.miui.calculator` on Xiaomi, `com.google.android.calculator` on Pixel).
     */
    fun resolvePure(
        query: String,
        installedApps: List<InstalledAppEntry>
    ): ResolvedApp? {
        val raw = query.trim()
        if (raw.isEmpty()) return null
        val norm = normalize(raw)
        val installedByPkg = installedApps.associateBy { it.packageName.lowercase() }

        // 1. Direct package name passed by caller
        if ('.' in raw && ' ' !in raw) {
            val found = installedByPkg[raw.lowercase()]
            return ResolvedApp(
                packageName = found?.packageName ?: raw,
                label = found?.label ?: raw,
                matchSource = "package_name"
            )
        }

        // 2. Exact match on actually installed launcher app label (beats static OEM alias!)
        installedApps.firstOrNull { normalize(it.label) == norm }?.let {
            return ResolvedApp(it.packageName, it.label, "installed_exact")
        }

        // 3. Alias dictionary match (verified against installed list when list is non-empty, or fallback)
        val aliasPkg = aliasPackages[raw.lowercase()]
            ?: aliasPackages[norm]
            ?: aliasPackages.entries.firstOrNull { normalize(it.key) == norm }?.value
        if (aliasPkg != null) {
            val inst = installedByPkg[aliasPkg.lowercase()]
            if (inst != null || installedApps.isEmpty()) {
                return ResolvedApp(inst?.packageName ?: aliasPkg, inst?.label ?: raw, "alias")
            }
        }

        // 4. Substring match on installed apps (prefer shortest label difference)
        val subMatches = installedApps.filter {
            val ln = normalize(it.label)
            ln.isNotEmpty() && (ln.contains(norm) || (norm.length >= 2 && norm.contains(ln)))
        }.sortedBy { kotlin.math.abs(normalize(it.label).length - norm.length) }
        if (subMatches.isNotEmpty()) {
            val best = subMatches.first()
            return ResolvedApp(best.packageName, best.label, "installed_fuzzy")
        }

        // 5. Alias substring fallback (only if that package is installed or list is empty)
        val aliasSub = aliasPackages.entries.firstOrNull { (k, _) ->
            val kn = normalize(k)
            kn.isNotEmpty() && (norm.contains(kn) || kn.contains(norm))
        }?.value
        if (aliasSub != null) {
            val inst = installedByPkg[aliasSub.lowercase()]
            if (inst != null || installedApps.isEmpty()) {
                return ResolvedApp(inst?.packageName ?: aliasSub, inst?.label ?: raw, "alias")
            }
        }

        // 6. Character-overlap fuzzy match (>= 65% overlap for Chinese typos like "小笔记" -> "笔记")
        if (norm.length >= 2) {
            val fuzzyBest = installedApps.mapNotNull { entry ->
                val ln = normalize(entry.label)
                if (ln.length < 2) return@mapNotNull null
                val overlap = norm.count { it in ln }.toFloat() / maxOf(norm.length, ln.length).toFloat()
                if (overlap >= 0.65f) entry to overlap else null
            }.maxByOrNull { it.second }?.first
            if (fuzzyBest != null) {
                return ResolvedApp(fuzzyBest.packageName, fuzzyBest.label, "installed_fuzzy")
            }
        }

        return null
    }

    /**
     * Checks whether terminating [packageName] or [appLabel] would kill OmniLive itself,
     * the system launcher, SystemUI, or active IME.
     */
    fun isProtectedTarget(
        packageName: String?,
        appLabel: String = "",
        selfPackage: String = "com.omnilive.app",
        launcherPackage: String? = null,
        activeImePackage: String? = null
    ): Boolean {
        val pkgLow = packageName?.trim()?.lowercase().orEmpty()
        if (pkgLow.isNotEmpty()) {
            if (pkgLow == selfPackage.lowercase()) return true
            if (pkgLow in coreProtectedPackages) return true
            if (!launcherPackage.isNullOrBlank() && pkgLow == launcherPackage.lowercase()) return true
            if (!activeImePackage.isNullOrBlank() && pkgLow == activeImePackage.lowercase()) return true
            if (pkgLow.contains("inputmethod") || pkgLow.contains("keyboard") || pkgLow.endsWith(".launcher")) return true
        }
        val labelNorm = normalize(appLabel)
        if (labelNorm.isNotEmpty() && protectedKeywords.any { labelNorm.contains(it) }) {
            return true
        }
        return false
    }

    fun queryInstalledApps(context: Context): List<InstalledAppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrNull().orEmpty()
        val seen = LinkedHashMap<String, InstalledAppEntry>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            val lbl = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault(pkg)
            if (!seen.containsKey(pkg)) {
                seen[pkg] = InstalledAppEntry(label = lbl.ifEmpty { pkg }, packageName = pkg)
            }
        }
        return seen.values.sortedBy { it.label.lowercase() }
    }

    fun resolve(context: Context, query: String): ResolvedApp? {
        val installed = queryInstalledApps(context)
        val hit = resolvePure(query, installed)
        if (hit != null) return hit
        // Last resort: check if package exists even without launcher activity (e.g. com.android.settings)
        val alias = aliasPackages[query.trim().lowercase()]
        if (alias != null) {
            val exists = runCatching { context.packageManager.getApplicationInfo(alias, 0) }.isSuccess
            if (exists) return ResolvedApp(alias, query.trim(), "alias")
        }
        return null
    }

    fun getDefaultLauncherPackage(context: Context): String? {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return runCatching {
            context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()
    }

    fun getActiveImePackage(context: Context): String? {
        return runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.substringBefore("/")
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun filterInstalledApps(
        installedApps: List<InstalledAppEntry>,
        query: String = "",
        limit: Int = 40
    ): List<InstalledAppEntry> {
        val clean = normalize(query)
        val filtered = if (clean.isEmpty()) {
            installedApps
        } else {
            installedApps.filter {
                normalize(it.label).contains(clean) || it.packageName.lowercase().contains(clean)
            }
        }
        return filtered.take(limit.coerceIn(1, 100))
    }

    private fun normalize(raw: String): String =
        raw.trim().lowercase().replace(Regex("[\\s\\-_·•]+"), "")
}
