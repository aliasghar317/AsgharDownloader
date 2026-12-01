package com.asghar.downloader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.RadioButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.asghar.downloader.databinding.ActivityMainBinding
import com.asghar.downloader.services.DownloadService
import com.asghar.downloader.utils.EdgeToEdge
import com.asghar.downloader.utils.LinkParser
import com.asghar.downloader.utils.YoutubeDLManager
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private var engineReady = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.apply(binding.root)

        binding.btnDownload.setOnClickListener { startSelectedDownload() }
        binding.btnYoutubeSignIn.setOnClickListener { startActivity(Intent(this, YouTubeCookiesActivity::class.java)) }
        binding.btnWhatsapp.setOnClickListener { openUrl("https://wa.me/923093472919") }
        binding.btnTelegram.setOnClickListener { openUrl("https://t.me/FsOfFullMargin") }
        binding.btnDownloads.setOnClickListener { startActivity(Intent(this, MyDownloadsActivity::class.java)) }

        showOpeningMessage()
        prepareEngine()
    }

    private fun showOpeningMessage() {
        // Reuse the same animated gradient view used for the home-screen
        // title, so the welcome dialog's heading animates exactly like it
        // used to (colorful gradient sweep + lightning glow), instead of a
        // plain static TextView.
        val density = resources.displayMetrics.density
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((22 * density).toInt(), (14 * density).toInt(), (22 * density).toInt(), (4 * density).toInt())
        }
        val titleView = com.asghar.downloader.views.GradientTextView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                (58 * density).toInt()
            )
        }
        val messageView = android.widget.TextView(this).apply {
            text = "Welcome to Asghar Downloader\n\nPaste a video link, choose your preferred quality, and tap Download.\n\nPlease download only content you own or have permission to save."
            setTextColor(0xFF20202A.toInt())
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.START
            setLineSpacing(2f, 1.05f)
            setPadding((4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt(), (12 * density).toInt())
        }
        content.addView(titleView)
        content.addView(messageView)
        val dialog = AlertDialog.Builder(this)
            .setView(content)
            .setPositiveButton("GET STARTED") { _, _ -> requestRequiredPermissions() }
            .setCancelable(false)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                setTextColor(0xFF8B5CF6.toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            // Safety net: force the gradient title to (re)start its
            // animation once the dialog window is actually visible, in
            // case onAttachedToWindow fired before the window was ready
            // to animate.
            titleView.restartAnimation()
        }
        dialog.show()
    }

    /** Initialize yt-dlp/FFmpeg once while the home screen is open so the first download does not wait. */
    private fun prepareEngine() {
        engineReady = false
        binding.tvEngineStatus.text = "Preparing YouTube engine…"
        binding.btnDownload.isEnabled = false
        thread(name = "engine-init") {
            // Startup is strictly offline: only initialize the bundled engine.
            val initialized = YoutubeDLManager.init(this@MainActivity)
            val ok = initialized && YoutubeDLManager.ready
            runOnUiThread {
                engineReady = ok
                binding.tvEngineStatus.text = if (ok) "Downloader ready" else "Downloader unavailable"
                binding.btnDownload.isEnabled = ok
            }
        }
    }

    private fun startSelectedDownload() {
        if (!engineReady) {
            Toast.makeText(this, "Downloader is still preparing", Toast.LENGTH_SHORT).show()
            return
        }
        val url = binding.etUrl.text.toString().trim()
        if (url.isEmpty()) {
            binding.etUrl.error = "Paste a video link"
            return
        }
        if (LinkParser.detectPlatform(url) == "Unknown") {
            Toast.makeText(this, "Invalid or unsupported URL", Toast.LENGTH_SHORT).show()
            return
        }
        val selectedId = binding.rgQuality.checkedRadioButtonId
        if (selectedId == -1) {
            Toast.makeText(this, "Select a quality first", Toast.LENGTH_SHORT).show()
            return
        }
        val quality = findViewById<RadioButton>(selectedId).tag?.toString() ?: "1080p"
        val intent = Intent(this, DownloadService::class.java).apply {
            putExtra("ACTION", "START")
            putExtra("URL", url)
            putExtra("QUALITY", quality)
        }
        startService(intent)
        binding.etUrl.setText("")
        Toast.makeText(this, "Download added to progress list", Toast.LENGTH_SHORT).show()
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestRequiredPermissions() {
        // Downloads are written through MediaStore.Downloads on Android 10+, so no
        // runtime storage permission is required on those versions. The legacy
        // WRITE_EXTERNAL_STORAGE permission is only needed on Android 9 and below.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
    }
}
