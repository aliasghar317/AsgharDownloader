package com.asghar.downloader.utils

import android.content.Context
import java.io.File

/**
 * Two-tier cookie store used for YouTube's --cookies flag in yt-dlp.
 *
 * Tier 1 — user-saved cookies (highest priority): pasted by the person
 * in YouTubeCookiesActivity and written to filesDir/youtube_cookies.txt.
 * These are used whenever present.
 *
 * Tier 2 — bundled default cookies (fallback): shipped inside the APK at
 * assets/cookies/default_youtube_cookies.txt. These are copied into
 * filesDir/default_youtube_cookies.txt on first use (yt-dlp needs a real
 * file path, not an asset stream) and used automatically whenever no
 * custom cookies have been saved — so YouTube downloads work out of the
 * box, including while a VPN is active, with zero setup.
 *
 * When the bundled default cookies eventually expire or get blocked by
 * YouTube, the person taps Clear in the cookies screen: this removes the
 * user-saved file AND marks the bundled default as "retired" so it is no
 * longer offered either, after which they can paste fresh custom cookies
 * of their own.
 */
object CookieStore {
    private const val USER_COOKIES_FILE = "youtube_cookies.txt"
    private const val DEFAULT_COOKIES_FILE = "default_youtube_cookies.txt"
    private const val DEFAULT_COOKIES_ASSET = "cookies/default_youtube_cookies.txt"
    private const val PREFS = "cookie_store_prefs"
    private const val KEY_DEFAULT_RETIRED = "default_cookies_retired"

    private fun userCookiesFile(ctx: Context): File = File(ctx.filesDir, USER_COOKIES_FILE)
    private fun defaultCookiesFile(ctx: Context): File = File(ctx.filesDir, DEFAULT_COOKIES_FILE)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun isDefaultRetired(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_DEFAULT_RETIRED, false)

    private fun hasUserCookies(ctx: Context): Boolean {
        val f = userCookiesFile(ctx)
        if (!f.exists() || f.length() <= 50) return false
        return repairUserCookiesFile(f)
    }

    /**
     * Makes sure the saved custom cookies are in the exact format yt-dlp reads (7 TAB-separated
     * fields, LF line endings). Cookies pasted from a phone keyboard or a browser extension often
     * arrive with spaces instead of tabs, Windows line endings or as JSON - yt-dlp then fails or
     * silently ignores them. Returns false when the file holds no usable cookie line at all.
     */
    private fun repairUserCookiesFile(f: File): Boolean {
        return runCatching {
            val raw = f.readText()
            val data = normalize(raw) ?: return@runCatching false
            val existing = raw.replace("\r\n", "\n").replace('\r', '\n').lines()
                .filter { it.isNotBlank() && !(it.startsWith("#") && !it.startsWith("#HttpOnly_")) }
            if (existing != data) {
                f.writeText(buildFile(data))
            }
            true
        }.getOrDefault(false)
    }

    private fun buildFile(dataLines: List<String>): String {
        val sb = StringBuilder()
        sb.append("# Netscape HTTP Cookie File\n")
        sb.append("# This is a generated file. Do not edit.\n\n")
        dataLines.forEach { sb.append(it).append('\n') }
        return sb.toString()
    }

    private fun isBool(v: String) = v.equals("TRUE", true) || v.equals("FALSE", true)

    /** Converts pasted cookie text (Netscape with tabs/spaces, or a JSON export) into clean Netscape lines. */
    private fun normalize(input: String): List<String>? {
        var text = input.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (text.isEmpty()) return null
        if (text.startsWith("[") || text.startsWith("{")) {
            text = runCatching { jsonToNetscape(text) }.getOrNull() ?: return null
        }
        val out = ArrayList<String>()
        for (rawLine in text.lines()) {
            val line = rawLine.trimEnd('\n', '\r', ' ')
            val t = line.trim()
            if (t.isEmpty()) continue
            if (t.startsWith("#") && !t.startsWith("#HttpOnly_")) continue
            val fields: List<String> =
                if (line.contains('\t')) line.trimStart().split('\t').map { it.trim() }.toMutableList().also {
                    if (it.size == 6) it.add("")           // cookie with an empty value
                }
                else {
                    val parts = t.split(Regex("\\s+"))
                    if (parts.size >= 7) parts.take(6) + parts.drop(6).joinToString(" ") else continue
                }
            if (fields.size < 7) continue
            val domain = fields[0]; val flag = fields[1]; val path = fields[2]
            val secure = fields[3]; val expiry = fields[4]; val name = fields[5]
            val value = fields.drop(6).joinToString(" ")
            if (domain.isEmpty() || path.isEmpty() || name.isEmpty()) continue
            // Some exporters write the expiry as a decimal (e.g. 1830481272.5); yt-dlp needs an integer.
            val expiryInt = (expiry.toLongOrNull() ?: expiry.toDoubleOrNull()?.toLong())?.coerceAtLeast(0L) ?: continue
            if (!isBool(flag) || !isBool(secure)) continue
            out += listOf(domain, flag.uppercase(), path, secure.uppercase(), expiryInt.toString(), name, value).joinToString("\t")
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun jsonToNetscape(json: String): String {
        val arr = if (json.trimStart().startsWith("[")) org.json.JSONArray(json)
        else org.json.JSONObject(json).optJSONArray("cookies") ?: org.json.JSONArray()
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val domain = o.optString("domain")
            val name = o.optString("name")
            if (domain.isEmpty() || name.isEmpty()) continue
            val expiry = when {
                o.has("expirationDate") -> o.optDouble("expirationDate", 0.0).toLong()
                o.has("expires") -> o.optDouble("expires", 0.0).toLong()
                o.has("expiry") -> o.optDouble("expiry", 0.0).toLong()
                else -> 0L
            }.coerceAtLeast(0L)
            val prefix = if (o.optBoolean("httpOnly", false)) "#HttpOnly_" else ""
            sb.append(prefix).append(domain).append('\t')
                .append(if (domain.startsWith(".")) "TRUE" else "FALSE").append('\t')
                .append(o.optString("path", "/").ifEmpty { "/" }).append('\t')
                .append(if (o.optBoolean("secure", false)) "TRUE" else "FALSE").append('\t')
                .append(expiry).append('\t').append(name).append('\t')
                .append(o.optString("value")).append('\n')
        }
        return sb.toString()
    }

    /** Result of saving custom cookies: [ok] false means nothing was saved. */
    data class SaveResult(val ok: Boolean, val message: String)

    /**
     * Copies the bundled default cookies asset into internal storage the
     * first time it is needed, so it has a real file path for --cookies.
     * Returns the file, or null if the asset is missing, unreadable, or
     * has been retired via Clear.
     */
    private fun materializeDefaultCookies(ctx: Context): File? {
        if (isDefaultRetired(ctx)) return null
        val target = defaultCookiesFile(ctx)
        if (target.exists() && target.length() > 50) return target
        return runCatching {
            ctx.assets.open(DEFAULT_COOKIES_ASSET).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.takeIf { it.length() > 50 }
        }.getOrNull()
    }

    /**
     * The actual file passed to yt-dlp's --cookies flag: user-saved
     * cookies when present, otherwise the bundled default (unless it has
     * been retired by Clear), otherwise null.
     */
    fun activeCookiesFile(ctx: Context): File? {
        if (hasUserCookies(ctx)) return userCookiesFile(ctx)
        return materializeDefaultCookies(ctx)
    }

    /** True when yt-dlp will have cookies available (user-saved or bundled default). */
    fun hasCookies(ctx: Context): Boolean = activeCookiesFile(ctx) != null

    /** True only when the person has pasted their own custom cookies. */
    fun hasUserSavedCookies(ctx: Context): Boolean = hasUserCookies(ctx)

    /**
     * Content to display in the cookies screen: the user's own pasted
     * cookies if they saved any, otherwise empty (the bundled default is
     * never shown back to the user — it's an internal fallback, not
     * something they typed).
     */
    fun getCookies(ctx: Context): String {
        if (!hasUserCookies(ctx)) return ""
        return userCookiesFile(ctx).takeIf { it.exists() }?.readText().orEmpty()
    }

    fun saveCookies(ctx: Context, text: String): SaveResult {
        val lines = normalize(text)
            ?: return SaveResult(
                false,
                "Cookies not recognised. Paste the full Netscape cookies.txt export (or the JSON export) from youtube.com."
            )
        val parsed = lines.map { it.removePrefix("#HttpOnly_").split('\t') }
        if (parsed.none { it[0].contains("youtube.com") || it[0].contains("google.com") }) {
            return SaveResult(false, "These cookies are not from youtube.com. Export them while on youtube.com.")
        }
        val now = System.currentTimeMillis() / 1000
        val alive = parsed.count { (it[4].toLongOrNull() ?: 0L).let { e -> e == 0L || e > now } }
        if (alive == 0) {
            return SaveResult(false, "These cookies have already expired. Export fresh cookies and paste again.")
        }
        val signInNames = setOf("SID", "__Secure-1PSID", "__Secure-3PSID", "SAPISID", "LOGIN_INFO")
        val signedIn = parsed.any { it[5] in signInNames }
        userCookiesFile(ctx).writeText(buildFile(lines))
        return if (signedIn) SaveResult(true, "Cookies saved! YouTube downloads will use them.")
        else SaveResult(true, "Cookies saved, but no sign-in cookies were found. Log in to YouTube before exporting.")
    }

    /**
     * Clears whichever cookies are currently active: the user's own
     * pasted cookies, and/or the bundled default. Once cleared, the
     * bundled default is marked retired so it is never silently reused —
     * the person must paste fresh custom cookies afterward.
     */
    fun clearCookies(ctx: Context) {
        userCookiesFile(ctx).writeText("")
        defaultCookiesFile(ctx).delete()
        prefs(ctx).edit().putBoolean(KEY_DEFAULT_RETIRED, true).apply()
    }
}
