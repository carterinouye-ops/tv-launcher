package com.carter.glasslauncher.ui

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.carter.glasslauncher.data.HuluAccountClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Private TV experiment: authorize once, then inspect real account history before integration. */
class HuluAccountActivity : AppCompatActivity() {
    private lateinit var client: HuluAccountClient
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private var work: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = HuluAccountClient(this)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(100, 42, 100, 42)
            setBackgroundColor(Color.rgb(16, 21, 25))
        }
        setContentView(ScrollView(this).apply { isFillViewport = true; addView(content) })
        showStart()
    }

    private fun title(value: String) {
        content.removeAllViews()
        content.addView(TextView(this).apply {
            text = value; textSize = 28f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        })
        status = TextView(this).apply {
            textSize = 18f; setTextColor(Color.LTGRAY); gravity = Gravity.CENTER
            setPadding(0, 20, 0, 20)
        }
        content.addView(status)
    }

    private fun button(label: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = label; textSize = 17f; isAllCaps = false
            setOnClickListener { action() }
            content.addView(this, LinearLayout.LayoutParams(600, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun showStart() {
        work?.cancel()
        title("Connect Hulu")
        status.text = "Experimental account sync, running entirely on this TV.\nReads Keep Watching without starting videos or changing progress.\nYou sign in on Hulu's own website; this launcher never asks for your password."
        work = lifecycleScope.launch {
            try {
                if (client.isConnected()) {
                    button("Choose profile and check Keep Watching") { showProfiles() }.requestFocus()
                    button("Disconnect Hulu") {
                        work?.cancel()
                        work = lifecycleScope.launch { client.disconnect(); showStart() }
                    }
                } else button("Get activation code") { startLink() }.requestFocus()
                button("Back to launcher") { finish() }
            } catch (e: Exception) { showError(e) }
        }
    }

    private fun startLink() {
        work?.cancel()
        title("Connect Hulu")
        status.text = "Requesting a code from Hulu…"
        button("Cancel") { showStart() }.requestFocus()
        work = lifecycleScope.launch {
            try {
                val link = client.beginLink()
                status.text = "On your phone, visit\nhulu.com/activate\n\n${link.code}\n\nLink your account there. This TV will connect automatically."
                status.textSize = 24f
                repeat(180) {
                    delay(5_000)
                    if (client.completeLink(link)) {
                        showProfiles()
                        return@launch
                    }
                }
                status.text = "The code expired. Go back and request a new one."
            } catch (e: Exception) { showError(e) }
        }
    }

    private fun showProfiles() {
        work?.cancel()
        title("Choose your Hulu profile")
        status.text = "Loading profiles…"
        work = lifecycleScope.launch {
            try {
                val profiles = client.profiles()
                status.text = "Choose the profile whose viewing history you want to check."
                profiles.forEachIndexed { index, profile ->
                    val choice = button(profile.name) { readHistory(profile) }
                    if (index == 0) choice.requestFocus()
                }
                if (profiles.isEmpty()) status.text = "Hulu didn't return any profiles."
                button("Back") { showStart() }
            } catch (e: Exception) { showError(e) }
        }
    }

    private fun readHistory(profile: HuluAccountClient.Profile) {
        work?.cancel()
        title("Hulu · ${profile.name}")
        status.text = "Reading Keep Watching from your account…"
        button("Back") { showProfiles() }.requestFocus()
        work = lifecycleScope.launch {
            try {
                client.selectProfile(profile)
                val items = client.keepWatching()
                status.text = if (items.isEmpty()) "Connected. Hulu returned no unfinished titles for this profile."
                else items.take(8).joinToString("\n\n") { item ->
                    val subtitle = item.subtitle?.takeIf { it != item.title }?.let { "$it · " }.orEmpty()
                    val progress = item.progressPercent?.let { " · ${it.toInt()}% watched" }.orEmpty()
                    "$subtitle${item.title}$progress"
                }
            } catch (e: Exception) { showError(e) }
        }
    }

    private fun showError(error: Exception) {
        if (error is CancellationException) throw error
        status.text = error.message ?: "Couldn't contact Hulu. Try again later."
        button("Back") { showStart() }.requestFocus()
    }
}
