package com.asghar.downloader

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.asghar.downloader.utils.CookieStore

class YouTubeCookiesActivity : AppCompatActivity() {

    private lateinit var etCookies: EditText
    private lateinit var btnSave: Button
    private lateinit var btnClear: Button
    private lateinit var cookieStatusContainer: LinearLayout
    private lateinit var tvCookieStatus: TextView
    private lateinit var tvCookieStatusSub: TextView
    private lateinit var tvCookieBadge: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_youtube_cookies)

        etCookies = findViewById(R.id.etCookies)
        btnSave = findViewById(R.id.btnSave)
        btnClear = findViewById(R.id.btnClear)
        cookieStatusContainer = findViewById(R.id.cookieStatusContainer)
        tvCookieStatus = findViewById(R.id.tvCookieStatus)
        tvCookieStatusSub = findViewById(R.id.tvCookieStatusSub)
        tvCookieBadge = findViewById(R.id.tvCookieBadge)

        findViewById<ImageButton>(R.id.btnClose).setOnClickListener { finish() }

        val help = findViewById<TextView>(R.id.tvHelp)
        help.text = buildString {
            append("1. Open youtube.com in Chrome/Firefox on desktop\n")
            append("2. Install browser extension: \"EditThisCookie\" or \"Get cookies.txt\"\n")
            append("3. Go to youtube.com, log in, click the extension icon\n")
            append("4. Export as \"Netscape\" format\n")
            append("5. Paste the entire file content in the box and Save\n")
            append("6. Delete cookies after 7 days and re-export (they expire)")
        }

        refreshStatus()

        btnSave.setOnClickListener {
            val text = etCookies.text.toString()
            if (text.isBlank()) {
                Toast.makeText(this, "Paste cookies first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val result = CookieStore.saveCookies(this, text)
            Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
            if (result.ok) refreshStatus()
        }

        btnClear.setOnClickListener {
            CookieStore.clearCookies(this)
            etCookies.setText("")
            Toast.makeText(this, "Cookies cleared. Paste fresh cookies whenever you have them.", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
    }

    /**
     * Shows the green "COOKIES ADDED✅" status (covering the paste box)
     * whenever any cookies — the person's own pasted ones, or the bundled
     * default — are active for YouTube downloads. Otherwise shows the red
     * "NO COOKIES❌" status and reveals the paste box so the person can
     * add their own.
     */
    private fun refreshStatus() {
        val active = CookieStore.hasCookies(this)
        val userSaved = CookieStore.hasUserSavedCookies(this)

        if (active) {
            tvCookieBadge.text = "COOKIES ADDED✅"
            tvCookieBadge.setTextColor(0xFF22C55E.toInt())
            cookieStatusContainer.visibility = View.VISIBLE
            etCookies.visibility = View.GONE
            tvCookieStatus.text = "COOKIES ADDED✅"
            tvCookieStatus.setTextColor(0xFF22C55E.toInt())
            tvCookieStatusSub.text = if (userSaved) {
                "Your pasted cookies are active for YouTube downloads"
            } else {
                "Built-in cookies are active for YouTube downloads"
            }
            // Keep the box populated with whatever the user last saved, so
            // if they tap into it later (box only reappears after Clear)
            // their own text isn't lost in the meantime.
            if (userSaved) etCookies.setText(CookieStore.getCookies(this))
        } else {
            tvCookieBadge.text = "NO COOKIES❌"
            tvCookieBadge.setTextColor(0xFFEF4444.toInt())
            cookieStatusContainer.visibility = View.GONE
            etCookies.visibility = View.VISIBLE
            etCookies.setText("")
        }
    }
}
