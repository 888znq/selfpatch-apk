package com.selfpatch.app.vani

import android.content.Context
import android.content.Intent

object AppResolver {
    data class App(val pkg: String, val label: String)

    @Volatile private var cache: List<App> = emptyList()
    @Volatile private var cacheAt = 0L

    private val generic = mapOf(
        "music" to Intent.CATEGORY_APP_MUSIC, "music player" to Intent.CATEGORY_APP_MUSIC,
        "gana" to Intent.CATEGORY_APP_MUSIC, "gaana" to Intent.CATEGORY_APP_MUSIC,
        "gallery" to Intent.CATEGORY_APP_GALLERY, "browser" to Intent.CATEGORY_APP_BROWSER,
        "email" to Intent.CATEGORY_APP_EMAIL, "mail" to Intent.CATEGORY_APP_EMAIL,
        "maps" to Intent.CATEGORY_APP_MAPS, "map" to Intent.CATEGORY_APP_MAPS,
        "calendar" to Intent.CATEGORY_APP_CALENDAR, "calculator" to Intent.CATEGORY_APP_CALCULATOR,
        "contacts" to Intent.CATEGORY_APP_CONTACTS,
        "messages" to Intent.CATEGORY_APP_MESSAGING, "messaging" to Intent.CATEGORY_APP_MESSAGING, "sms" to Intent.CATEGORY_APP_MESSAGING,
    )

    private val alias = mapOf(
        "wa" to "whatsapp", "whats app" to "whatsapp", "watsapp" to "whatsapp",
        "insta" to "instagram", "yt" to "youtube", "you tube" to "youtube",
        "crome" to "chrome", "krome" to "chrome",
        "gpay" to "google pay", "g pay" to "google pay",
        "fb" to "facebook", "tg" to "telegram",
        "setting" to "settings", "ext os" to "ext os", "extos" to "ext os",
    )

    fun installed(ctx: Context, fresh: Boolean = false): List<App> {
        val now = System.currentTimeMillis()
        if (!fresh && cache.isNotEmpty() && now - cacheAt < 60_000) return cache
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = try {
            pm.queryIntentActivities(i, 0)
                .map { App(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
                .distinctBy { it.pkg }
                .sortedBy { it.label.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
        cache = list
        cacheAt = now
        return list
    }

    private fun clean(s: String) =
        s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    fun resolve(ctx: Context, query: String): String? {
        var q = clean(query)
            .replace(Regex("^(the|my|app|application)\\s+"), "")
            .replace(Regex("\\s+app$"), "")
            .trim()
        if (q.isBlank()) return null
        alias[q]?.let { q = it }
        val all = installed(ctx)
        all.firstOrNull { it.pkg.equals(query.trim(), true) }?.let { return it.pkg }
        all.firstOrNull { clean(it.label) == q }?.let { return it.pkg }
        generic[q]?.let { cat ->
            val pkg = runCatching {
                ctx.packageManager.resolveActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, cat), 0)
                    ?.activityInfo?.packageName
            }.getOrNull()
            if (!pkg.isNullOrBlank()) return pkg
        }
        all.firstOrNull { clean(it.label).startsWith(q) }?.let { return it.pkg }
        all.firstOrNull { clean(it.label).contains(q) }?.let { return it.pkg }
        all.firstOrNull { q.length >= 3 && it.pkg.lowercase().contains(q.replace(" ", "")) }?.let { return it.pkg }
        return null
    }
}
