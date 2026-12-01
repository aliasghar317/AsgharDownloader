package com.asghar.downloader.utils

import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException

/**
 * Owns the youtubedl-android runtime lifecycle.
 *
 * IMPORTANT: yt-dlp is managed by youtubedl-android itself. That library
 * bundles a Python-compatible, Android-prepared yt-dlp package. A generic
 * upstream standalone yt-dlp zipapp must NOT be copied over its private
 * runtime file: doing so breaks the embedded Python launcher and produces
 * errors such as "libpython.so: can't find '__main__' module".
 */
object YoutubeDLManager {
    private const val TAG = "YoutubeDLManager"

    @Volatile
    var ready: Boolean = false
        private set

    enum class UpdateResult { UPDATED, ALREADY_LATEST, NO_INTERNET, FAILED }

    @Synchronized
    fun init(context: Context): Boolean {
        if (ready) return true
        val app = context.applicationContext
        return try {
            YoutubeDL.getInstance().init(app)
            runCatching { FFmpeg.getInstance().init(app) }
                .onFailure { Log.w(TAG, "FFmpeg initialization failed", it) }
            ready = true
            Log.i(TAG, "youtubedl-android initialized; yt-dlp=${installedVersion(app)}")
            true
        } catch (e: YoutubeDLException) {
            Log.e(TAG, "Downloader initialization failed", e)
            ready = false
            false
        } catch (e: Throwable) {
            Log.e(TAG, "Unexpected downloader initialization failure", e)
            ready = false
            false
        }
    }

    /**
     * Returns the actual version reported by the embedded runtime.
     * Tries a few strategies so the UI does not stay on "Version unavailable"
     * when the engine is actually ready.
     */
    fun installedVersion(context: Context): String {
        val app = context.applicationContext
        if (!ready) {
            // Best-effort init so version can be read on the Downloads screen
            // even if MainActivity has not finished prepareEngine yet.
            runCatching { init(app) }
        }
        if (!ready) return "Version unavailable"

        // Primary API from the library.
        val fromApi = runCatching {
            YoutubeDL.getInstance().versionName(app)
                ?.trim()
                ?.takeIf { it.isNotBlank() && !it.equals("unknown", true) && !it.equals("null", true) }
        }.getOrNull()
        if (!fromApi.isNullOrBlank()) return fromApi

        // Fallback: some library builds expose version via version() / versionName variants.
        val alt = runCatching {
            val inst = YoutubeDL.getInstance()
            val m = inst.javaClass.methods.firstOrNull {
                it.name.equals("versionName", true) || it.name.equals("version", true) || it.name.equals("getVersionName", true)
            }
            (m?.invoke(inst, app) as? String)?.trim()
                ?.takeIf { it.isNotBlank() && !it.equals("unknown", true) && !it.equals("null", true) }
        }.getOrNull()
        if (!alt.isNullOrBlank()) return alt

        Log.w(TAG, "Could not read yt-dlp version after init")
        return "Version unavailable"
    }

    /** Update through the library's supported updater so Python and yt-dlp stay compatible. */
    fun updateToLatest(context: Context): UpdateResult {
        val app = context.applicationContext
        if (!ready && !init(app)) return UpdateResult.FAILED
        if (!hasInternet(app)) return UpdateResult.NO_INTERNET
        // One retry: the first call sometimes fails right after a cold init on slow networks.
        repeat(2) { attempt ->
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    app,
                    YoutubeDL.UpdateChannel._NIGHTLY
                )
                when (status.toString()) {
                    "DONE" -> return UpdateResult.UPDATED
                    "ALREADY_UP_TO_DATE" -> return UpdateResult.ALREADY_LATEST
                    else -> {
                        Log.w(TAG, "yt-dlp updater returned (attempt ${attempt + 1}): $status")
                        if (attempt == 0) Thread.sleep(1200)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "yt-dlp update failed (attempt ${attempt + 1})", e)
                if (attempt == 0) {
                    // Re-init once then retry — clears a stuck internal state after data clear / first open.
                    ready = false
                    init(app)
                    Thread.sleep(800)
                }
            }
        }
        return UpdateResult.FAILED
    }

    private fun hasInternet(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)
}
