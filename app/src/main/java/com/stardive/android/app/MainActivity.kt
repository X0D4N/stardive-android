package com.stardive.android.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.stardive.android.phone.StardiveAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The app's one screen: what Stardive heard and is doing, the button that starts and stops a
 * session, and the two permissions Android asks for before it can act. The iOS screen's
 * counterpart is `App/ContentView.swift`.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var statusLabel: TextView
    private lateinit var heardLabel: TextView
    private lateinit var problemLabel: TextView
    private lateinit var transcript: LinearLayout
    private lateinit var logView: TextView
    private lateinit var level: ProgressBar
    private lateinit var talkButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SessionController.init(applicationContext)
        setContentView(buildScreen())
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        scope.launch {
            SessionController.state.collect { render(it) }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        render(SessionController.state.value)
    }

    private fun buildScreen(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(48, 48, 48, 32)
        }
        val title = TextView(this).apply {
            text = "Stardive"
            textSize = 32f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        statusLabel = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#7BE7F0"))
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
        }
        heardLabel = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#AAAAAA"))
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 0)
        }
        level = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            setPadding(0, 24, 0, 24)
        }
        transcript = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(transcript)
        }
        problemLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#FF6B6B"))
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 12)
        }
        logView = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#666666"))
            setPadding(0, 12, 0, 12)
        }
        talkButton = Button(this).apply {
            text = "Talk"
            setOnClickListener { toggleSession() }
        }
        column.addView(title)
        column.addView(statusLabel)
        column.addView(heardLabel)
        column.addView(level)
        column.addView(scroll)
        column.addView(problemLabel)
        column.addView(logView)
        column.addView(talkButton)
        column.addView(row("Accessibility", "Allow overlays", "API keys"))
        return column
    }

    private fun row(vararg labels: String): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (label in labels) {
            val button = Button(this).apply {
                text = label
                textSize = 11f
                setOnClickListener {
                    when (label) {
                        "Accessibility" -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        "Allow overlays" -> startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName"),
                            ),
                        )
                        "API keys" -> showKeysDialog()
                    }
                }
            }
            row.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return row
    }

    private fun toggleSession() {
        scope.launch {
            if (SessionController.state.value.running) {
                SessionController.stop()
            } else {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
                    return@launch
                }
                if (!StardiveAccessibilityService.isConnected) {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    return@launch
                }
                SessionController.start()
            }
        }
    }

    private fun showKeysDialog() {
        val fields = listOf(
            SecretStore.Name.openrouter to "OpenRouter key",
            SecretStore.Name.cerebras to "Cerebras key (optional)",
            SecretStore.Name.gmi to "GMI Cloud key (optional)",
            SecretStore.Name.soniox to "Soniox key",
        )
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }
        val inputs = mutableListOf<Pair<SecretStore.Name, EditText>>()
        for ((name, label) in fields) {
            val stored = SecretStore.get(applicationContext, name)
            val field = EditText(this).apply {
                hint = if (stored != null) "$label (saved)" else label
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            column.addView(field)
            inputs += name to field
        }
        AlertDialog.Builder(this)
            .setTitle("API keys")
            .setView(column)
            .setPositiveButton("Save") { _, _ ->
                for ((name, field) in inputs) {
                    val value = field.text.toString().trim()
                    if (value.isNotEmpty()) SecretStore.set(applicationContext, name, value)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun render(state: SessionController.UiState) {
        statusLabel.text = if (state.running) state.label else "Tap Talk, then leave the app and speak."
        heardLabel.text = if (state.running) state.heard else ""
        level.progress = (state.level * 100).toInt()
        problemLabel.text = state.problem
        talkButton.text = if (state.running) "Stop" else "Talk"
        transcript.removeAllViews()
        for (utterance in state.utterances) {
            transcript.addView(
                TextView(this).apply {
                    text = utterance
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(24, 16, 24, 16)
                    setBackgroundColor(Color.parseColor("#1A1A1E"))
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = 12
                },
            )
        }
        logView.text = state.log.takeLast(8).joinToString("\n")
    }

    private companion object {
        const val REQUEST_MICROPHONE = 1
        const val REQUEST_NOTIFICATIONS = 2
    }
}
