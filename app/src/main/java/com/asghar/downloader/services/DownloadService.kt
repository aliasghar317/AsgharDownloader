package com.asghar.downloader.services

import android.app.Service
import android.content.Intent
import android.os.IBinder

import com.asghar.downloader.utils.CookieStore
import com.asghar.downloader.utils.DownloadStorage
import com.asghar.downloader.utils.DownloadStore
import com.asghar.downloader.utils.LinkMetadataFetcher
import com.asghar.downloader.utils.LinkParser
import com.asghar.downloader.utils.YoutubeDLManager
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.concurrent.thread

class DownloadService : Service() {
    private val running = ConcurrentHashMap<String, String>()
    // Each start/resume of a task gets a new generation number, so a stale thread
    // (killed by Pause) can never mark the freshly resumed download as failed.
    private val generations = ConcurrentHashMap<String, Int>()

    companion object {
        private val PROGRESS_RE = Pattern.compile(
            """(\d+(?:\.\d+)?)%\s+of\s+~?\s*([\d.]+)\s*([KMGT]?i?B).*?(?:at\s+([\d.]+)\s*([KMGT]?i?B)/s)?.*?(?:ETA\s+(\d{1,2}:\d{2}(?::\d{2})?))?""",
            Pattern.CASE_INSENSITIVE
        )
        // Exact byte counters emitted by --progress-template (file name is the last field).
        private val EXACT_PROGRESS_RE = Regex(
            """ASGHAR_PROGRESS:([0-9]+)\|([0-9]+|NA)\|([0-9]+|NA)\|([0-9]+(?:\.[0-9]+)?|NA)\|([0-9]+|NA)(?:\|([^\r\n]*))?"""
        )
        private val DESTINATION_RE = Regex("""Destination:\s*(.+?)\s*$""")
        private val MERGE_RE = Regex("""Merging formats into\s+"(.+?)"""")
        private val ALREADY_RE = Regex("""\[download\]\s+(.+?)\s+has already been downloaded""")
        // Printed once by yt-dlp right after the formats are chosen and BEFORE any data is downloaded:
        // single size | first stream size | second stream size | thumbnail | title (title last: it may contain "|").
        private val INFO_RE = Regex("""ASGHAR_INFO:([^|\r\n]*)\|([^|\r\n]*)\|([^|\r\n]*)\|([^|\r\n]*)\|([^\r\n]*)""")
        private const val STARTING_TITLE = "Starting…"
        private const val TIMEOUT_MARK = "ASGHAR_TIMEOUT"
        private const val MODE_FILE = ".asghar_mode"
    }

    /** A yt-dlp pass failed. [transferStarted] tells whether any data had begun downloading. */
    private class PassFailure(val transferStarted: Boolean, cause: Throwable) : Exception(cause.message, cause)

    /**
     * Combines the per-stream numbers yt-dlp reports (video stream, then audio stream)
     * into one total/downloaded pair. Every stream is keyed by its own file name and only
     * counted once, so pausing and resuming can never add the same stream twice
     * (which used to turn 40.5MB into 81.0MB).
     */
    private class StreamTracker(seedDownloaded: Long, seedTotal: Long) {
        private val streams = LinkedHashMap<String, LongArray>() // name -> [downloaded, total]
        private var currentKey = "stream"
        private var bestDownloaded = seedDownloaded
        private var bestTotal = seedTotal

        private fun slot(name: String) = streams.getOrPut(name) { LongArray(2) }

        fun startStream(name: String) { currentKey = name; slot(name) }

        fun markComplete(name: String, size: Long) {
            if (size <= 0L) return
            currentKey = name
            val s = slot(name)
            if (size > s[0]) s[0] = size
            if (size > s[1]) s[1] = size
        }

        fun update(name: String?, downloaded: Long, total: Long) {
            val key = name?.takeIf { it.isNotBlank() } ?: currentKey
            currentKey = key
            val s = slot(key)
            if (downloaded > s[0]) s[0] = downloaded
            if (total > s[1]) s[1] = total
            if (s[1] < s[0]) s[1] = s[0]
        }

        fun setStreamTotal(total: Long) {
            val s = slot(currentKey)
            if (total > s[1]) s[1] = total
        }

        // Real combined size announced by yt-dlp before the download starts (video + audio).
        // When known, the total is fixed from the very first moment, so it can no longer
        // jump while the second stream (or a new estimate) shows up near the end.
        var expectedTotal: Long = 0L

        val hasData: Boolean get() = streams.values.any { it[0] > 0L || it[1] > 0L }

        // Display values never go backward.
        val downloaded: Long
            get() { bestDownloaded = maxOf(bestDownloaded, streams.values.sumOf { it[0] }); return bestDownloaded }
        val total: Long
            get() {
                val d = downloaded
                bestTotal = if (expectedTotal > 0L) maxOf(expectedTotal, d)
                else maxOf(bestTotal, streams.values.sumOf { it[1] }, d)
                return bestTotal
            }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.getStringExtra("ACTION")) {
            "PAUSE" -> pause(intent.getStringExtra("TASK_ID").orEmpty())
            "RESUME" -> resume(intent.getStringExtra("TASK_ID").orEmpty())
            else -> startNew(intent)
        }
        return START_NOT_STICKY
    }

    private fun startNew(intent: Intent?) {
        val url = intent?.getStringExtra("URL") ?: return
        val quality = intent.getStringExtra("QUALITY") ?: "720p"
        val id = "task-${System.currentTimeMillis()}"
        // Single consistent process id used for both execute and destroy (pause/resume).
        val processId = "dl-$id"
        val workDir = DownloadStorage.createWorkDirectory(this, id)

        DownloadStore.upsert(
            this,
            DownloadStore.Task(id, url, quality, STARTING_TITLE, 0, "queued", workDir.absolutePath, processId)
        )
        thread(name = "dl-$id") { executeTask(id, url, quality, workDir, processId, false) }
    }

    private fun resume(id: String) {
        val task = DownloadStore.get(this, id) ?: return
        if (task.status != "paused" && task.status != "failed") return
        val dir = File(task.workDir).apply { mkdirs() }
        // Keep the real title and the previous progress/bytes visible while resuming.
        DownloadStore.upsert(
            this,
            task.copy(
                status = "downloading",
                error = "",
                title = if (DownloadStore.isPlaceholderTitle(task.title)) STARTING_TITLE else task.title
            )
        )
        thread(name = "resume-$id") {
            executeTask(id, task.url, task.quality, dir, task.processId, true, task.progress)
        }
    }

    private fun pause(id: String) {
        val task = DownloadStore.get(this, id) ?: return
        val process = running[id] ?: task.processId
        DownloadStore.upsert(this, task.copy(status = "paused", speed = "", eta = ""))
        runCatching { YoutubeDL.getInstance().destroyProcessById(process) }
        running.remove(id)
    }

    private fun executeTask(
        id: String,
        url: String,
        quality: String,
        workDir: File,
        processId: String,
        isResume: Boolean,
        previousProgress: Int = 0
    ) {
        val gen = generations.merge(id, 1) { a, b -> a + b } ?: 1
        fun current() = generations[id] == gen
        fun paused() = DownloadStore.get(this, id)?.status == "paused"
        try {
            running[id] = processId
            if (paused()) return
            val platform = LinkParser.detectPlatform(url)

            if (!YoutubeDLManager.ready && !YoutubeDLManager.init(this))
                throw IllegalStateException("Downloader engine could not be initialized")

            val prev = DownloadStore.get(this, id)
            // The only stage text the person sees before the transfer begins is "Starting…".
            updateTask(
                id,
                title = if (prev == null || DownloadStore.isPlaceholderTitle(prev.title)) STARTING_TITLE else prev.title,
                progress = if (isResume) previousProgress else 0,
                status = "downloading",
                downloadedBytes = prev?.downloadedBytes ?: 0L,
                totalBytes = prev?.totalBytes ?: 0L,
                error = ""
            )

            // Thumbnail/title preview for social sites only; YouTube gets both from yt-dlp itself,
            // so no extra page is downloaded in the background before the real download begins.
            if (platform != "YouTube" && !isResume) {
                thread(name = "meta-$id", isDaemon = true) {
                    val meta = LinkMetadataFetcher.fetch(url)
                    val cleaned = DownloadStore.cleanTitle(meta.title)
                    val generic = cleaned.equals("facebook", true) || cleaned.equals("instagram", true) ||
                        cleaned.equals("youtube", true) || cleaned.equals("video", true)
                    if (meta.thumbnailUrl.isNotBlank() || (cleaned.isNotBlank() && !generic)) {
                        updateTask(id, title = cleaned.takeIf { it.isNotBlank() && !generic }, thumbnailUrl = meta.thumbnailUrl)
                    }
                }
            }

            // YouTube: try the FAST route first (no cookies, no JavaScript challenge: starts in seconds and
            // uses very little data). If YouTube refuses it before any data is received, fall back to the
            // full cookie route automatically. A resumed task keeps using the route it started with.
            val modeFile = File(workDir, MODE_FILE)
            val savedMode = if (isResume) runCatching { modeFile.readText().trim() }.getOrDefault("") else ""
            val plan = when {
                platform != "YouTube" -> listOf("normal")
                savedMode == "full" -> listOf("full")
                else -> listOf("fast", "full")
            }

            var finished = false
            for ((index, mode) in plan.withIndex()) {
                if (!current()) return
                runCatching { modeFile.writeText(mode) }
                try {
                    runPass(id, url, quality, workDir, processId, mode, prev?.downloadedBytes ?: 0L, prev?.totalBytes ?: 0L) { current() }
                    finished = true
                    break
                } catch (f: PassFailure) {
                    if (!current() || paused()) return
                    val canFallBack = index < plan.lastIndex && !f.transferStarted
                    if (!canFallBack) throw (f.cause as? Exception ?: f)
                    // Fast route was refused before any data arrived: start the full route from a clean folder.
                    workDir.listFiles()?.forEach { if (it.name != MODE_FILE) it.deleteRecursively() }
                    updateTask(
                        id, progress = 0, status = "downloading", downloadedBytes = 0L, totalBytes = 0L,
                        speed = "", eta = "", error = ""
                    )
                }
            }
            if (!finished || !current() || paused()) return

            val files = workDir.listFiles()?.filter {
                it.isFile && it.name != MODE_FILE && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".jpg", true) && !it.name.endsWith(".webp", true) &&
                    !it.name.endsWith(".png", true) && !it.name.endsWith(".json", true)
            }.orEmpty()
            val output = files.maxByOrNull { it.length() }
                ?: throw IllegalStateException("No downloaded file was produced")

            // Size and title are read BEFORE publishing: publishing moves the file out of the
            // work folder, which used to leave the size at 0 (so folders showed no MBs) and
            // sometimes left a status word such as "Merging" as the title.
            val finalSize = output.length()
            val stored = DownloadStore.get(this, id)?.title.orEmpty()
            val finalTitle = if (!DownloadStore.isPlaceholderTitle(stored)) DownloadStore.cleanTitle(stored) else ""
            val title = finalTitle.ifBlank {
                DownloadStore.titleFromFileName(output.name).ifBlank { "Downloaded video" }
            }
            val published = DownloadStorage.publishDownloadedFile(this, output)
            updateTask(
                id, title = title, progress = 100, status = "completed",
                outputPath = published?.toString() ?: "",
                downloadedBytes = finalSize, totalBytes = finalSize,
                sizeLabel = DownloadStore.formatBytes(finalSize),
                speed = "", eta = "", error = ""
            )
        } catch (e: Exception) {
            if (current()) {
                val cur = DownloadStore.get(this, id)
                if (cur != null && cur.status != "paused") {
                    updateTask(id, status = "failed", speed = "", eta = "", error = friendlyError(e.message, url))
                }
                runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
            }
        } finally {
            if (current()) {
                running.remove(id)
                if (DownloadStore.get(this, id)?.status == "completed") {
                    DownloadStorage.deleteWorkDirectory(workDir)
                }
                if (running.isEmpty()) stopSelf()
            }
        }
    }

    /** One yt-dlp run. Throws [PassFailure] on any failure (including a start timeout). */
    private fun runPass(
        id: String,
        url: String,
        quality: String,
        workDir: File,
        processId: String,
        mode: String,
        seedDownloaded: Long,
        seedTotal: Long,
        current: () -> Boolean
    ) {
        val request = buildRequest(url, quality, workDir, mode)
        val tracker = StreamTracker(seedDownloaded, seedTotal)
        var lastUiUpdate = 0L
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)

        // Start watchdog: a download must never sit on "Starting…" forever.
        //  - fast route: 60 s, then the full route takes over;
        //  - full route: after 30 s a helpful note appears, after 240 s it stops with a clear reason.
        val limitMs = if (mode == "fast") 60_000L else 240_000L
        val beganAt = System.currentTimeMillis()
        thread(name = "watchdog-$id", isDaemon = true) {
            var noted = false
            while (!finished.get() && !started.get() && current()) {
                val waited = System.currentTimeMillis() - beganAt
                if (waited > limitMs) {
                    timedOut.set(true)
                    runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
                    break
                }
                if (mode != "fast" && !noted && waited > 30_000L) {
                    noted = true
                    updateTask(id, error = startNote(url))
                }
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }

        try {
            YoutubeDL.getInstance().execute(request, processId) { _, _, line ->
                if (!current()) return@execute
                val text = line.orEmpty()
                var titleFromLine: String? = null
                var speedStr: String? = null
                var interesting = false

                if (text.isNotBlank()) {
                    INFO_RE.find(text)?.let { info ->
                        fun size(v: String) = v.trim().toDoubleOrNull()?.toLong() ?: 0L
                        val single = size(info.groupValues[1])
                        val first = size(info.groupValues[2])
                        val second = size(info.groupValues[3])
                        val thumb = info.groupValues[4].trim()
                        val infoTitle = DownloadStore.cleanTitle(info.groupValues[5])
                        val expected = when {
                            first > 0L && second > 0L -> first + second
                            first == 0L && second == 0L && single > 0L -> single
                            else -> 0L
                        }
                        if (expected > 0L) tracker.expectedTotal = expected
                        updateTask(
                            id,
                            title = infoTitle.takeIf { it.isNotBlank() && !DownloadStore.isPlaceholderTitle(it) },
                            totalBytes = if (expected > 0L) expected else null,
                            thumbnailUrl = smallThumbnail(thumb),
                            sizeLabel = if (expected > 0L) DownloadStore.formatBytes(expected) else null
                        )
                    }
                    DESTINATION_RE.find(text)?.groupValues?.getOrNull(1)?.let { dest ->
                        val file = File(dest.trim().trim('"'))
                        tracker.startStream(file.name)
                        DownloadStore.titleFromFileName(file.name).takeIf { it.isNotBlank() }?.let { titleFromLine = it }
                        started.set(true)
                        interesting = true
                    }
                    MERGE_RE.find(text)?.groupValues?.getOrNull(1)?.let { merged ->
                        DownloadStore.titleFromFileName(File(merged).name).takeIf { it.isNotBlank() }?.let { titleFromLine = it }
                    }
                    ALREADY_RE.find(text)?.groupValues?.getOrNull(1)?.let { done ->
                        val file = File(done.trim().trim('"').let { if (it.startsWith("/")) it else File(workDir, it).absolutePath })
                        tracker.markComplete(file.name, file.length())
                        started.set(true)
                        interesting = true
                    }
                    EXACT_PROGRESS_RE.find(text)?.let { exact ->
                        val downloaded = exact.groupValues[1].toLongOrNull() ?: 0L
                        val total = (exact.groupValues[2].toLongOrNull() ?: exact.groupValues[3].toLongOrNull()) ?: 0L
                        val fileName = exact.groupValues.getOrNull(6)?.let { File(it.trim()).name }
                        tracker.update(fileName, downloaded, total)
                        val rate = exact.groupValues[4].toDoubleOrNull() ?: 0.0
                        speedStr = if (rate > 0) "${DownloadStore.formatBytes(rate.toLong())}/s" else ""
                        started.set(true)
                        interesting = true
                    }
                    if (!interesting) {
                        // Fallback for builds that still print the normal "[download]  x% of y" line.
                        PROGRESS_RE.matcher(text).takeIf { it.find() }?.let { m ->
                            val value = m.group(2)?.toDoubleOrNull()
                            val unit = m.group(3)
                            if (value != null && unit != null) tracker.setStreamTotal(unitToBytes(value, unit))
                            val speedVal = m.group(4)?.toDoubleOrNull()
                            val speedUnit = m.group(5)
                            if (speedVal != null && speedUnit != null) speedStr = String.format("%.1f%s/s", speedVal, speedUnit)
                            started.set(true)
                            interesting = true
                        }
                    }
                }
                if (!interesting) return@execute

                val now = System.currentTimeMillis()
                if (now - lastUiUpdate < 350L && titleFromLine == null) return@execute
                lastUiUpdate = now

                val cur = DownloadStore.get(this, id) ?: return@execute
                if (cur.status == "paused") return@execute

                val downloaded = tracker.downloaded
                val total = tracker.total
                val speed = speedStr ?: cur.speed
                // Progress is derived from real bytes (the library's own percentage is not
                // reliable with a custom progress template and restarts for every stream).
                val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 99) else cur.progress
                val eta = if (total > downloaded && speed.isNotBlank()) {
                    val bytesPerSec = speedToBytes(speed)
                    if (bytesPerSec > 0) DownloadStore.formatEta(((total - downloaded) / bytesPerSec).toInt()) else ""
                } else ""
                updateTask(
                    id,
                    title = titleFromLine,
                    progress = maxOf(cur.progress, pct),
                    status = "downloading",
                    downloadedBytes = downloaded,
                    totalBytes = total,
                    speed = speed,
                    eta = eta,
                    sizeLabel = if (total > 0) DownloadStore.formatBytes(total) else cur.sizeLabel,
                    error = ""
                )
            }
        } catch (e: Exception) {
            if (timedOut.get()) throw PassFailure(started.get(), IllegalStateException(TIMEOUT_MARK))
            throw PassFailure(started.get(), e)
        } finally {
            finished.set(true)
        }
    }

    /** YouTube's default thumbnail is a big maxres image; the small one looks the same in the list and costs ~10 KB. */
    private fun smallThumbnail(raw: String): String? {
        val t = raw.trim()
        if (!t.startsWith("http")) return null
        return if (t.contains("ytimg.com"))
            t.replace("/vi_webp/", "/vi/").replace(Regex("/[A-Za-z0-9_]+\.(?:jpg|webp)(?:\?.*)?$"), "/mqdefault.jpg")
        else t
    }

    /** Note shown under "Starting…" when the start is slower than normal. */
    private fun startNote(url: String): String =
        if (LinkParser.detectPlatform(url) == "YouTube")
            "Still starting - YouTube is slow to respond. If a VPN is ON, turn it off. If this continues, check your cookies."
        else "Still starting - the site is slow to respond. Check your internet connection."

    private fun buildRequest(url: String, quality: String, workDir: File, mode: String = "normal"): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)
        val fast = mode == "fast"
        val h = when (quality) {
            "4k" -> 2160; "1080p" -> 1080; "720p" -> 720;
            "480p" -> 480; "360p" -> 360; "240p" -> 240; else -> 720
        }
        // Lowest height accepted by the fast route, so it can never silently give a much lower quality.
        val minH = when (h) { 2160 -> 1800; 1080 -> 900; 720 -> 600; 480 -> 400; 360 -> 300; else -> 200 }
        val platform = LinkParser.detectPlatform(url)
        when (quality) {
            "mp3" -> {
                request.addOption("-f", "ba/b")
                request.addOption("-x")
                request.addOption("--audio-format", "mp3")
                request.addOption("--audio-quality", "0")
            }
            else -> {
                if (platform == "YouTube" && fast) {
                    request.addOption(
                        "-f",
                        "bv*[vcodec^=avc1][height<=$h][height>=$minH]+ba[ext=m4a]/bv*[vcodec^=avc1][height<=$h][height>=$minH]+ba/b[vcodec^=avc1][height<=$h][height>=$minH]/b[ext=mp4][height<=$h][height>=$minH]"
                    )
                } else if (platform == "YouTube") {
                    // Strict mp4/avc1 preference for YouTube so merge is reliable.
                    request.addOption(
                        "-f",
                        "bv*[ext=mp4][vcodec^=avc1][height<=$h]+ba[ext=m4a]/bv*[ext=mp4][height<=$h]+ba[ext=m4a]/b[ext=mp4][height<=$h]/bv*[height<=$h]+ba/b[height<=$h]/b"
                    )
                } else {
                    // Facebook / Instagram / TikTok / others: flexible format so extracts succeed.
                    // Prefer mp4 under height cap, otherwise best available under height, else overall best.
                    request.addOption(
                        "-f",
                        "best[height<=$h][ext=mp4]/best[height<=$h]/bestvideo[height<=$h]+bestaudio/best[ext=mp4]/best"
                    )
                }
            }
        }
        request.addOption("--no-playlist")
        request.addOption("--cache-dir", File(filesDir, "ytdlp-cache").apply { mkdirs() }.absolutePath)
        request.addOption("--newline")
        request.addOption("--no-colors")
        request.addOption("--continue")
        request.addOption("--no-overwrites")
        request.addOption("--no-mtime")
        if (platform != "YouTube") {
            request.addOption("--no-warnings")
            // Social extractors benefit from a few extra retries on transient blocks.
            request.addOption("--retries", "25")
            request.addOption("--fragment-retries", "25")
            request.addOption("--socket-timeout", "30")
        } else if (fast) {
            request.addOption("--retries", "5")
            request.addOption("--fragment-retries", "10")
            request.addOption("--socket-timeout", "15")
        } else {
            request.addOption("--retries", "20")
            request.addOption("--fragment-retries", "20")
            request.addOption("--socket-timeout", "30")
        }
        request.addOption("--concurrent-fragments", "4")
        if (quality != "mp3") request.addOption("--merge-output-format", "mp4")
        if (platform == "YouTube" && fast) {
            // Fast route: the visionOS client needs neither cookies nor a JavaScript challenge, so there is no
            // ~3 MB player download and no slow challenge solving. Webpage/config/initial-data requests are
            // skipped too. This route is only used for the first attempt; the full route below is the fallback.
            request.addOption("--extractor-args", "youtube:player_client=visionos;player_skip=webpage,configs,initial_data")
        } else if (platform == "YouTube") {
            // youtubedl-android 0.18.1 bundles QuickJS support. Explicitly
            // enable it so yt-dlp can execute its bundled EJS challenge solver.
            request.addOption("--js-runtimes", "quickjs")
            // Real browser cookies = signed-in session. This is the most
            // reliable way to pass "Sign in to confirm you're not a bot".
            // activeCookiesFile() returns the person's own pasted cookies
            // when saved, otherwise the bundled default cookies, otherwise
            // null — in which case no --cookies flag is added at all.
            // Custom cookies are normalised to strict Netscape format by CookieStore before use.
            CookieStore.activeCookiesFile(this)?.let { file ->
                request.addOption("--cookies", file.absolutePath)
            }
            request.addOption("--add-header", "Accept-Language:en-US,en;q=0.9")
            request.addOption("--geo-bypass")
        }
        // Real sizes are announced once, before any data is downloaded (stable total, title, thumbnail).
        request.addOption("--no-quiet")
        request.addOption(
            "--print",
            "before_dl:ASGHAR_INFO:%(filesize,filesize_approx)s|%(requested_formats.0.filesize,requested_formats.0.filesize_approx)s|%(requested_formats.1.filesize,requested_formats.1.filesize_approx)s|%(thumbnail)s|%(title)s"
        )
        // Emit exact byte counters so the UI never fabricates MB values from %.
        request.addOption(
            "--progress-template",
            "download:ASGHAR_PROGRESS:%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s|%(progress.filename)s"
        )
        request.addOption("-o", "${workDir.absolutePath}/%(title).200B.%(ext)s")
        return request
    }

    /** Turns raw yt-dlp errors into a short message that tells the person what to do. */
    private fun friendlyError(raw: String?, url: String): String {
        val msg = raw?.replace('\n', ' ')?.replace('\r', ' ')?.trim().orEmpty()
        val l = msg.lowercase()
        val youtube = LinkParser.detectPlatform(url) == "YouTube"
        val hasCookies = CookieStore.hasCookies(this)
        val ownCookies = CookieStore.hasUserSavedCookies(this)
        return when {
            l.contains("__main__") || l.contains("libpython.so") ->
                "Downloader engine setup failed. Update the engine and try again."
            l.contains("yt-dlp version") && l.contains("warning") && !l.contains("error") ->
                "yt-dlp is outdated. Open Downloads and tap the update button, then retry."
            l.contains("asghar_timeout") ->
                if (youtube && !hasCookies) "Could not start: YouTube did not respond. If a VPN is ON, turn it off, or add cookies in YouTube Sign-in. Then tap Retry."
                else if (youtube) "Could not start: YouTube did not respond in time. Turn VPN off/on, or refresh your cookies (YouTube Sign-in). Then tap Retry."
                else "Could not start: the site did not respond in time. Check your internet connection and tap Retry."
            youtube && (l.contains("cookies are no longer valid") || l.contains("cookies have expired") ||
                l.contains("account cookies")) ->
                if (ownCookies) "Your cookies are expired (YouTube rotated them). Export fresh cookies from a private/incognito window, close it, then save them again."
                else "Built-in cookies have expired. Clear them and add your own cookies."
            youtube && (l.contains("sign in to confirm you") || l.contains("not a bot") ||
                l.contains("login_required") || l.contains("this video requires login")) ->
                when {
                    !hasCookies -> "YouTube blocked this connection and no cookies are added. If a VPN/proxy is ON, turn it off and retry, or add cookies in YouTube Sign-in."
                    ownCookies -> "YouTube blocked your cookies (expired, signed out or used with a VPN). Turn VPN off, export fresh cookies from a private/incognito window and save them again."
                    else -> "Built-in cookies are blocked or expired (a VPN can cause this). Turn VPN off and retry, or clear them and add your own cookies."
                }
            l.contains("netscape format") || l.contains("cookies file") || l.contains("cookiejar") ||
                l.contains("invalid cookie") || l.contains("failed to load cookies") ->
                "Cookies format is invalid. Open YouTube Sign-in, clear and paste cookies again (Netscape format)."
            youtube && l.contains("confirm your age") ->
                if (hasCookies) "This video is age-restricted. Add cookies from a signed-in adult account."
                else "This video is age-restricted. Add cookies from a signed-in account first."
            l.contains("private video") -> "This video is private."
            l.contains("members-only") || l.contains("join this channel") -> "This video is for channel members only."
            l.contains("video unavailable") || (l.contains("is not available") && !l.contains("format")) ->
                "This video is unavailable (removed or blocked in your region)."
            l.contains("requested format is not available") ->
                "This quality is not available for this video. Choose another quality and retry."
            l.contains("http error 403") || l.contains("forbidden") ->
                "The site refused the download (403). Update yt-dlp or refresh cookies, then retry."
            l.contains("http error 429") || l.contains("too many requests") ->
                "Too many requests. Wait a little and retry."
            l.contains("no space left") -> "Not enough storage space on the phone."
            l.contains("unable to resolve host") || l.contains("name resolution") || l.contains("timed out") ||
                l.contains("network is unreachable") || l.contains("connection reset") || l.contains("urlopen error") ->
                "Network problem. Check your internet connection and retry."
            msg.isBlank() -> "Download failed. Please try again."
            else -> msg.replace(Regex("/data/(?:app|user)/[^\\s]+"), "app runtime")
                .removePrefix("ERROR:").trim().take(150)
        }
    }

    private fun speedToBytes(value: String): Long {
        val m = Regex("([0-9.]+)\\s*([KMGT]?i?B)/s", RegexOption.IGNORE_CASE).find(value) ?: return 0L
        val number = m.groupValues[1].toDoubleOrNull() ?: return 0L
        return unitToBytes(number, m.groupValues[2])
    }

    private fun unitToBytes(value: Double, unit: String): Long = when (val u = unit.uppercase()) {
        "GB" -> (value * 1024 * 1024 * 1024).toLong()
        "MB" -> (value * 1024 * 1024).toLong()
        "KB" -> (value * 1024).toLong()
        "TB" -> (value * 1024L * 1024 * 1024 * 1024).toLong()
        else -> if (u.startsWith("GI")) (value * 1024 * 1024 * 1024).toLong()
        else if (u.startsWith("MI")) (value * 1024 * 1024).toLong()
        else if (u.startsWith("KI")) (value * 1024).toLong()
        else if (u.startsWith("TI")) (value * 1024L * 1024 * 1024 * 1024).toLong()
        else value.toLong()
    }

    private fun updateTask(
        id: String, title: String? = null, progress: Int? = null, status: String? = null,
        outputPath: String? = null, downloadedBytes: Long? = null, totalBytes: Long? = null,
        speed: String? = null, eta: String? = null, sizeLabel: String? = null,
        thumbnailUrl: String? = null, error: String? = null
    ) {
        val old = DownloadStore.get(this, id) ?: return
        // Never let a blank, WARNING or status-word title (e.g. "Merging") overwrite a real title.
        val safeTitle = when {
            title == null -> old.title
            title.isBlank() -> old.title
            DownloadStore.isPlaceholderTitle(title) && !DownloadStore.isPlaceholderTitle(old.title) -> old.title
            else -> title
        }
        DownloadStore.upsert(this, old.copy(
            title = safeTitle,
            progress = progress ?: old.progress,
            status = status ?: old.status,
            outputPath = outputPath ?: old.outputPath,
            downloadedBytes = downloadedBytes ?: old.downloadedBytes,
            totalBytes = totalBytes ?: old.totalBytes,
            speed = speed ?: old.speed,
            eta = eta ?: old.eta,
            sizeLabel = sizeLabel ?: old.sizeLabel,
            thumbnailUrl = thumbnailUrl ?: old.thumbnailUrl,
            error = error ?: old.error
        ))
    }
}
