package com.asghar.downloader

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.asghar.downloader.adapters.DownloadsAdapter
import com.asghar.downloader.databinding.ActivityMyDownloadsBinding
import com.asghar.downloader.services.DownloadService
import com.asghar.downloader.utils.DownloadStore
import com.asghar.downloader.utils.EdgeToEdge
import com.asghar.downloader.utils.YoutubeDLManager
import java.util.concurrent.Executors

class MyDownloadsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMyDownloadsBinding
    private lateinit var mainAdapter: DownloadsAdapter
    private val handler = Handler(Looper.getMainLooper())

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 600L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMyDownloadsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.apply(binding.root)

        val action: (DownloadStore.Task, String) -> Unit = { task, command ->
            val intent = Intent(this, DownloadService::class.java).apply {
                putExtra("ACTION", command)
                putExtra("TASK_ID", task.id)
            }
            startService(intent)
        }

        mainAdapter = DownloadsAdapter(this, action)
        binding.rvMain.layoutManager = LinearLayoutManager(this)
        binding.rvMain.adapter = mainAdapter
        binding.rvMain.itemAnimator = null
        binding.rvMain.setHasFixedSize(true)
        binding.rvMain.setItemViewCacheSize(6)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnUpdateYtDlp.setOnClickListener { onUpdateYtDlpClicked() }
        loadYtDlpVersion()
    }

    private val updateExecutor = Executors.newSingleThreadExecutor()

    private fun onUpdateYtDlpClicked() {
        binding.btnUpdateYtDlp.isEnabled = false
        Toast.makeText(this, "Checking for the latest YouTube engine…", Toast.LENGTH_SHORT).show()
        updateExecutor.execute {
            val result = YoutubeDLManager.updateToLatest(this)
            val version = YoutubeDLManager.installedVersion(this)
            runOnUiThread {
                binding.btnUpdateYtDlp.isEnabled = true
                val msg = when (result) {
                    YoutubeDLManager.UpdateResult.UPDATED -> "yt-dlp updated successfully. Latest version: $version"
                    YoutubeDLManager.UpdateResult.ALREADY_LATEST -> "Your yt-dlp is already up to date ($version)."
                    YoutubeDLManager.UpdateResult.NO_INTERNET -> "No internet connection. Connect and try again."
                    YoutubeDLManager.UpdateResult.FAILED -> "Update could not be completed. Please try again."
                }
                binding.tvYtDlpVersion.text = "Installed yt-dlp version: $version"
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }


    private fun loadYtDlpVersion() {
        binding.tvYtDlpVersion.text = "Installed yt-dlp version: Checking…"
        updateExecutor.execute {
            val version = YoutubeDLManager.installedVersion(this)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    binding.tvYtDlpVersion.text = "Installed yt-dlp version: $version"
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        handler.removeCallbacks(refreshRunnable)
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun refresh() {
        val all = DownloadStore.all(this)
        mainAdapter.submitAll(all)
        binding.tvEmpty.visibility =
            if (all.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    }
}
