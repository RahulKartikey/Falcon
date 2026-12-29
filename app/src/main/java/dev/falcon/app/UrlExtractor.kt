package dev.falcon.app

import android.net.Uri

object UrlExtractor {

    private val urlRegex = Regex("""https?://[^\s<>"'`]+""", RegexOption.IGNORE_CASE)
    private val trailingTrimChars = charArrayOf('.', ',', ';', '!', '?', ')', ']', '}', '"', '\'')
    private val igShortcodeRegex = Regex(
        """instagram\.com/(?:[^/]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""",
        RegexOption.IGNORE_CASE
    )
    private val igStoryRegex = Regex(
        """instagram\.com/stories/(?:highlights/(\d+)|([^/?#]+)(?:/(\d+))?)""",
        RegexOption.IGNORE_CASE
    )
    private val igShareRegex = Regex(
        """instagram\.com/(?:share/(?:(?:p|reel|reels|tv|stories|[^/?#]+)/)?[A-Za-z0-9_-]+|s/[A-Za-z0-9_-]+)""",
        RegexOption.IGNORE_CASE
    )
    private val fbShareRegex = Regex(
        """facebook\.com/share/[^?\s#]+""",
        RegexOption.IGNORE_CASE
    )
    private val pinterestHostRegex = Regex("""^([a-z0-9-]+\.)?pinterest\.[a-z.]+$""")

    fun extract(raw: CharSequence?): String? = extractAll(raw).firstOrNull()

    fun extractAll(raw: CharSequence?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        for (match in urlRegex.findAll(raw)) {
            val cleaned = match.value.trimEnd(*trailingTrimChars)
            val uri = try {
                Uri.parse(cleaned)
            } catch (_: Throwable) {
                continue
            }
            val scheme = uri.scheme?.lowercase()
            val host = uri.host
            if ((scheme == "http" || scheme == "https") && !host.isNullOrBlank() && host.contains('.')) {
                seen.add(cleaned)
            }
        }
        return seen.toList()
    }

    fun hostLabel(url: String): String {
        return try {
            val host = Uri.parse(url).host.orEmpty().lowercase()
            host.removePrefix("www.").removePrefix("m.").removePrefix("mobile.")
        } catch (_: Throwable) {
            "link"
        }
    }

    fun isYouTubeUrl(url: String): Boolean {
        val h = hostLabel(url)
        return h == "youtu.be" || h.endsWith("youtube.com")
    }

    fun isInstagramUrl(url: String): Boolean {
        val h = hostLabel(url)
        return h == "instagram.com" || h.endsWith(".instagram.com") || h == "instagr.am"
    }

    fun isRedditUrl(url: String): Boolean {
        val h = hostLabel(url)
        return h == "reddit.com" || h.endsWith(".reddit.com") || h == "redd.it"
    }

    fun isPinterestUrl(url: String): Boolean {
        val h = hostLabel(url)
        return h == "pin.it" || pinterestHostRegex.matches(h)
    }

    fun isXUrl(url: String): Boolean {
        val h = hostLabel(url)
        return h == "x.com" || h == "twitter.com" || h.endsWith(".x.com") || h.endsWith(".twitter.com") ||
            h == "fxtwitter.com" || h == "vxtwitter.com"
    }

    /**
     * Extracts (username, tweetId) from X / Twitter status URLs, e.g.
     * https://x.com/SpaceX/status/1845442658397049011 -> ("SpaceX", "1845442658397049011").
     */
    fun extractXTweet(url: String): Pair<String, String>? {
        if (!isXUrl(url)) return null
        val m = Regex(
            """(?:x|twitter|fxtwitter|vxtwitter)\.com/([^/?#]+)/status(?:es)?/(\d+)""",
            RegexOption.IGNORE_CASE
        ).find(url) ?: return null
        val user = m.groupValues[1].ifBlank { "i" }
        val id = m.groupValues[2]
        return if (id.length >= 5) user to id else null
    }

    fun extractInstagramShortcode(url: String): String? =
        igShortcodeRegex.find(url)?.groupValues?.getOrNull(1)

    /**
     * Converts an Instagram post/reel shortcode (e.g. "Dha12rhyqex") to its numeric media_id
     * using Instagram's standard URL-safe base64 alphabet.
     */
    fun instagramShortcodeToMediaId(shortcode: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val clean = shortcode.substringBefore('_').trim()
        if (clean.isEmpty() || clean.length > 15) return null
        var id = java.math.BigInteger.ZERO
        val base = java.math.BigInteger.valueOf(64L)
        for (ch in clean) {
            val idx = alphabet.indexOf(ch)
            if (idx < 0) return null
            id = id.multiply(base).add(java.math.BigInteger.valueOf(idx.toLong()))
        }
        return id.toString()
    }

    /**
     * Extracts the 11-character YouTube video ID from watch, youtu.be, shorts, live, or embed URLs.
     */
    fun extractYouTubeVideoId(url: String): String? {
        if (!isYouTubeUrl(url)) return null
        return try {
            val uri = Uri.parse(url)
            val host = uri.host.orEmpty().lowercase()
            val segs = uri.pathSegments.orEmpty()
            val candidate = when {
                host == "youtu.be" || host.endsWith(".youtu.be") -> segs.firstOrNull()
                segs.firstOrNull() == "watch" -> uri.getQueryParameter("v")
                segs.size >= 2 && segs[0] in setOf("shorts", "live", "embed", "v") -> segs[1]
                else -> uri.getQueryParameter("v")
            }?.trim()
            if (candidate != null && Regex("^[A-Za-z0-9_-]{11}$").matches(candidate)) candidate else null
        } catch (_: Throwable) {
            null
        }
    }

    fun isInstagramPostPath(url: String): Boolean =
        isInstagramUrl(url) && (url.contains("/p/", ignoreCase = true) || url.contains("/share/p/", ignoreCase = true))

    fun isInstagramStoryUrl(url: String): Boolean =
        isInstagramUrl(url) && igStoryRegex.containsMatchIn(url)

    data class IgStoryTarget(
        val highlightId: String?,
        val username: String?,
        val storyPk: String?
    )

    fun extractInstagramStoryTarget(url: String): IgStoryTarget? {
        if (!isInstagramUrl(url)) return null
        val m = igStoryRegex.find(url) ?: return null
        val hid = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
        val user = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() && !it.equals("highlights", true) }
        val pk = m.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() }
        return if (hid != null || user != null) IgStoryTarget(hid, user, pk) else null
    }

    fun isInstagramShareUrl(url: String): Boolean =
        isInstagramUrl(url) && igShareRegex.containsMatchIn(url)

    fun isFacebookShareUrl(url: String): Boolean {
        val h = hostLabel(url)
        if (h == "fb.watch") return true
        return (h == "facebook.com" || h.endsWith(".facebook.com")) && fbShareRegex.containsMatchIn(url)
    }

    /**
     * Pure playlist / channel / album URLs where there is no single watch video (`v=...`).
     * These MUST be inspected with `--flat-playlist` so yt-dlp returns fast instead of hanging!
     */
    fun isPurePlaylistUrl(url: String): Boolean {
        return try {
            val uri = Uri.parse(url)
            val path = uri.path.orEmpty().lowercase()
            val list = uri.getQueryParameter("list")
            val hasWatchVideo = !uri.getQueryParameter("v").isNullOrBlank()
            if (isYouTubeUrl(url)) {
                if (path.startsWith("/playlist") && !list.isNullOrBlank()) return true
                if (!hasWatchVideo && !list.isNullOrBlank()) return true
                if (path.endsWith("/videos") || path.endsWith("/shorts") || path.endsWith("/streams")) return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Any URL that contains a playlist context (either a pure playlist OR a video inside a playlist).
     */
    fun isPlaylistUrl(url: String): Boolean {
        if (isPurePlaylistUrl(url)) return true
        return try {
            val uri = Uri.parse(url)
            val list = uri.getQueryParameter("list")
            !list.isNullOrBlank() && !list.startsWith("RD")
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Normalizes user-entered trim timestamps (e.g. "90", "1:30", "01:02:30") into clean
     * `HH:MM:SS` or `MM:SS` format, returning null if invalid.
     */
    fun parseSeconds(raw: String): Long? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        val parts = clean.split(':')
        if (parts.size > 3 || parts.any { it.isEmpty() || it.any { ch -> !ch.isDigit() } }) return null
        return try {
            when (parts.size) {
                1 -> parts[0].toLong()
                2 -> parts[0].toLong() * 60L + parts[1].toLong()
                3 -> parts[0].toLong() * 3600L + parts[1].toLong() * 60L + parts[2].toLong()
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun formatTimestamp(totalSec: Long): String {
        val s = totalSec.coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        return if (h > 0L) String.format("%d:%02d:%02d", h, m, sec) else String.format("%02d:%02d", m, sec)
    }
}
