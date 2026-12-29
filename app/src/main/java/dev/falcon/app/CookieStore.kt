package dev.falcon.app

import android.content.Context
import android.webkit.CookieManager
import java.io.File

/**
 * Optional local-only Netscape cookies.txt store (Seal-style).
 * Strictly on-device inside app private filesDir; never uploaded or shared.
 * Unlocks authenticated features the user explicitly signs in for (e.g. Instagram Stories/Highlights
 * or age-restricted YouTube videos).
 */
object CookieStore {

    const val WEBVIEW_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    enum class Site(
        val id: String,
        val displayName: String,
        val loginUrl: String,
        val cookieDomains: List<String>,
        val authCookieNames: Set<String>
    ) {
        INSTAGRAM(
            id = "instagram",
            displayName = "Instagram",
            loginUrl = "https://www.instagram.com/accounts/login/",
            cookieDomains = listOf(
                "https://www.instagram.com",
                "https://instagram.com",
                "https://i.instagram.com",
                "https://m.instagram.com"
            ),
            authCookieNames = setOf("sessionid")
        ),
        YOUTUBE(
            id = "youtube",
            displayName = "YouTube",
            loginUrl = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F",
            cookieDomains = listOf("https://www.youtube.com", "https://m.youtube.com", "https://youtube.com", "https://accounts.google.com"),
            authCookieNames = setOf("SID", "SAPISID", "__Secure-3PSID", "LOGIN_INFO")
        );

        companion object {
            fun fromId(id: String?): Site = entries.firstOrNull { it.id == id } ?: INSTAGRAM
        }
    }

    private fun cookieFile(context: Context, site: Site): File {
        val dir = File(context.applicationContext.filesDir, "cookies").apply { mkdirs() }
        return File(dir, "${site.id}.txt")
    }

    fun hasCookies(context: Context, site: Site): Boolean {
        val f = cookieFile(context, site)
        return f.exists() && f.length() > 40L
    }

    fun cookieFileIfPresent(context: Context, site: Site): File? {
        val f = cookieFile(context, site)
        return if (f.exists() && f.length() > 40L) f else null
    }

    fun cookieFileForUrl(context: Context, url: String): File? {
        return when {
            UrlExtractor.isInstagramUrl(url) -> cookieFileIfPresent(context, Site.INSTAGRAM)
            UrlExtractor.isYouTubeUrl(url) -> cookieFileIfPresent(context, Site.YOUTUBE)
            else -> null
        }
    }

    fun hasWebViewAuthCookie(site: Site): Boolean {
        val cm = try {
            CookieManager.getInstance()
        } catch (_: Throwable) {
            return false
        }
        return site.cookieDomains.any { url ->
            val raw = cm.getCookie(url).orEmpty()
            raw.split(';').any { part ->
                val name = part.substringBefore('=').trim()
                val value = part.substringAfter('=', "").trim()
                name in site.authCookieNames && value.isNotEmpty()
            }
        }
    }

    /**
     * Exports cookies from Android WebView CookieManager into standard Netscape format
     * readable by `yt-dlp --cookies <file>`. Returns count of cookies saved.
     */
    fun saveFromWebView(context: Context, site: Site): Int {
        val cm = CookieManager.getInstance()
        cm.flush()
        val dedup = LinkedHashMap<Pair<String, String>, String>() // (domain, name) -> value

        for (url in site.cookieDomains) {
            val raw = cm.getCookie(url) ?: continue
            val host = android.net.Uri.parse(url).host.orEmpty().lowercase()
            val domain = when {
                host.endsWith("instagram.com") -> ".instagram.com"
                host.endsWith("youtube.com") -> ".youtube.com"
                host.endsWith("google.com") -> ".google.com"
                else -> ".$host"
            }
            raw.split(';').forEach { entry ->
                val idx = entry.indexOf('=')
                if (idx > 0) {
                    val name = entry.substring(0, idx).trim()
                    val value = entry.substring(idx + 1).trim()
                    if (name.isNotEmpty() && value.isNotEmpty()) {
                        dedup[domain to name] = value
                    }
                }
            }
        }

        if (dedup.isEmpty()) return 0

        val expiry = (System.currentTimeMillis() / 1000L) + 365L * 24L * 3600L
        val sb = StringBuilder("# Netscape HTTP Cookie File\n# Local on-device session for Falcon\n\n")
        for ((key, value) in dedup) {
            val (domain, name) = key
            // domain, include_subdomains, path, secure, expires, name, value
            sb.append(domain).append('\t')
                .append("TRUE\t/\tTRUE\t")
                .append(expiry).append('\t')
                .append(name).append('\t')
                .append(value).append('\n')
        }
        cookieFile(context, site).writeText(sb.toString(), Charsets.UTF_8)
        return dedup.size
    }

    fun clear(context: Context, site: Site) {
        try {
            cookieFile(context, site).delete()
        } catch (_: Throwable) {
        }
        try {
            val cm = CookieManager.getInstance()
            for (url in site.cookieDomains) {
                val raw = cm.getCookie(url) ?: continue
                val host = android.net.Uri.parse(url).host.orEmpty().lowercase()
                val domains = LinkedHashSet<String>().apply {
                    if (host.isNotBlank()) add(host)
                    when {
                        host.endsWith("instagram.com") -> add(".instagram.com")
                        host.endsWith("youtube.com") -> add(".youtube.com")
                        host.endsWith("google.com") -> add(".google.com")
                        host.isNotBlank() -> add(".$host")
                    }
                }
                raw.split(';').forEach { part ->
                    val name = part.substringBefore('=').trim()
                    if (name.isNotEmpty()) {
                        cm.setCookie(url, "$name=; Max-Age=0; Path=/")
                        cm.setCookie(url, "$name=; Max-Age=0; Path=/; Secure")
                        for (domain in domains) {
                            cm.setCookie(url, "$name=; Domain=$domain; Path=/; Max-Age=0; Secure")
                            cm.setCookie(url, "$name=; Domain=$domain; Path=/; Max-Age=0")
                        }
                    }
                }
            }
            cm.flush()
        } catch (_: Throwable) {
        }
    }
}
