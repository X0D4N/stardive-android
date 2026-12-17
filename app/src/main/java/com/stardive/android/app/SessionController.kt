package com.stardive.android.app

import android.content.Context
import com.stardive.android.protocol.ActionModel
import com.stardive.android.actionmodels.ChatCompletionsActionModel
import com.stardive.android.actionmodels.FallbackActionModel
import com.stardive.android.actionmodels.Presets
import com.stardive.android.actionmodels.RetryingActionModel
import com.stardive.android.agentloop.AgentLoop
import com.stardive.android.agentloop.TaskMetrics
import com.stardive.android.phone.AccessibilityPhoneControl
import com.stardive.android.phone.StardiveAccessibilityService
import com.stardive.android.protocol.AgentPhase
import com.stardive.android.protocol.AgentStatus
import com.stardive.android.protocol.SpeechEvent
import com.stardive.android.speech.SonioxSpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * One voice session: microphone and speech in, actions on the phone, status surface out. Ported
 * from `App/SessionController.swift`.
 */
object SessionController {

    data class UiState(
        val running: Boolean = false,
        val phase: AgentPhase = AgentPhase.listening,
        val label: String = "Idle",
        val heard: String = "",
        val utterances: List<String> = emptyList(),
        val problem: String = "",
        val level: Float = 0f,
        val log: List<String> = emptyList(),
    )

    sealed class Failure(message: String) : Exception(message) {
        class MicrophoneDenied : Failure("Microphone access was denied.")
        class NoModelKey : Failure("No model API key is stored. Add an OpenRouter key in API keys.")
        class NoSonioxKey : Failure("No Soniox API key is stored. Add one in API keys.")
        class NoAccessibility : Failure("Turn on Stardive in Settings, Accessibility, Installed apps.")
    }

    val state = MutableStateFlow(UiState())

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mic = MicCapture()
    private val log = SessionLog()
    private var loop: AgentLoop? = null
    private var recognizer: SonioxSpeechRecognizer? = null
    private var jobs = mutableListOf<Job>()
    private var surface: StatusSurface? = null
    private var running = false
    private var startedAt = 0L
    private var modelName = ""

    fun init(context: Context) {
        if (!::appContext.isInitialized) appContext = context.applicationContext
    }

    // MARK: - Lifecycle

    suspend fun start() {
        if (running) return
        init(appContext)
        update { it.copy(problem = "", utterances = emptyList(), phase = AgentPhase.thinking, label = "Starting", heard = "") }
        log.add("session started")
        try {
            val model = makeModel() ?: throw Failure.NoModelKey()
            val service = StardiveAccessibilityService.instance ?: throw Failure.NoAccessibility()
            val phone = AccessibilityPhoneControl(service)
            val loop = AgentLoop(LoggedPhone(phone, log), model)
            this.loop = loop
            modelName = model.name
            StardiveService.start(appContext)
            surface = StatusSurface(appContext)

            val sonioxKey = SecretStore.get(appContext, SecretStore.Name.soniox) ?: throw Failure.NoSonioxKey()
            val recognizer = SonioxSpeechRecognizer(apiKey = sonioxKey)
            this.recognizer = recognizer

            jobs += scope.launch {
                recognizer.events.collect { event -> receive(event) }
            }
            jobs += scope.launch {
                loop.statuses.collect { status -> applyStatus(status) }
            }
            jobs += scope.launch {
                loop.metrics.collect { metrics -> noteMetrics(metrics) }
            }
            recognizer.start(MicCapture.OUTPUT_SAMPLE_RATE.toDouble())
            mic.onAudio = { bytes -> recognizer.append(bytes) }
            mic.start(scope)

            running = true
            startedAt = System.currentTimeMillis()
            update { it.copy(running = true) }
            jobs += scope.launch {
                while (true) {
                    delay(100)
                    update { it.copy(level = mic.stats.second) }
                }
            }
        } catch (error: Exception) {
            val text = error.message ?: error.toString()
            log.add("session failed to start: $text")
            update { it.copy(problem = text, label = "Idle", phase = AgentPhase.listening, running = false) }
            teardown()
        }
    }

    suspend fun stop() {
        if (!running) return
        running = false
        teardown()
        update { it.copy(running = false, label = "Idle", phase = AgentPhase.listening, level = 0f) }
    }

    private suspend fun teardown() {
        jobs.forEach { it.cancel() }
        jobs = mutableListOf()
        mic.stop()
        loop?.stop()
        loop?.shutdown()
        loop = null
        recognizer?.stop()
        recognizer = null
        surface?.hide()
        surface = null
        StardiveService.stop(appContext)
    }

    /** Stops the session from outside the app, such as the notification's Stop button. */
    fun requestStop() {
        scope.launch { stop() }
    }

    /** Cancels a countdown from outside the app. */
    fun requestCancelConfirmation() {
        val loop = loop ?: return
        scope.launch { loop.cancelPendingConfirmation() }
    }

    // MARK: - Parts

    /**
     * With an OpenRouter key: DeepSeek V4.1 Flash, asked twice if it answers with nothing, then
     * Terra on OpenAI's priority tier. Without one: Inkling on Cerebras, then Terra on GMI Cloud.
     */
    private fun makeModel(): ActionModel? {
        fun logged(model: ChatCompletionsActionModel) = LoggedActionModel(model, log)
        val openRouter = SecretStore.get(appContext, SecretStore.Name.openrouter)
        val primary: ActionModel?
        val secondary: ActionModel?
        if (openRouter != null) {
            primary = RetryingActionModel(logged(Presets.deepSeekFlash(openRouter)))
            secondary = logged(Presets.terraFast(openRouter))
        } else {
            val cerebras = SecretStore.get(appContext, SecretStore.Name.cerebras)
            val gmi = SecretStore.get(appContext, SecretStore.Name.gmi)
            primary = cerebras?.let { RetryingActionModel(logged(Presets.inkling(it))) }
            secondary = gmi?.let { logged(Presets.terra(it)) }
        }
        return when {
            primary != null && secondary != null -> FallbackActionModel(primary, secondary)
            primary != null -> primary
            secondary != null -> secondary
            else -> null
        }
    }

    // MARK: - Events

    private suspend fun receive(event: SpeechEvent) {
        val loop = loop ?: return
        when (event) {
            is SpeechEvent.Partial -> {
                if (state.value.phase == AgentPhase.listening) show(AgentPhase.listening, "Listening", event.text)
                loop.handlePartial(event.text)
            }
            is SpeechEvent.Utterance -> {
                update { it.copy(utterances = it.utterances + event.text) }
                log.add("heard: ${event.text}")
                loop.handle(event.text)
            }
            is SpeechEvent.Failed -> {
                log.add("speech failed: ${event.reason}")
                update { it.copy(problem = event.reason) }
            }
        }
    }

    /** Sends text through the loop as if it had been spoken. */
    suspend fun inject(utterance: String) {
        val loop = loop ?: return
        if (utterance.isEmpty()) return
        update { it.copy(utterances = it.utterances + utterance) }
        log.add("injected: $utterance")
        loop.handle(utterance)
    }

    private fun noteMetrics(metrics: TaskMetrics) {
        val outcome = when (val value = metrics.outcome) {
            is TaskMetrics.Outcome.Done -> "done"
            is TaskMetrics.Outcome.Failed -> "failed (${value.detail})"
            TaskMetrics.Outcome.Interrupted -> "interrupted"
        }
        val early = if (metrics.startedEarlyBy > 0) {
            String.format(
                ", started %.2f s before the sentence ended (%d early calls)",
                metrics.startedEarlyBy,
                metrics.earlyModelCalls,
            )
        } else {
            ""
        }
        log.add(
            "task $outcome: ${metrics.actions} actions, ${metrics.modelCalls} model calls, " +
                "${String.format("%.2f", metrics.totalTime)} s after the sentence$early",
        )
        update { it.copy(log = log.recent.takeLast(60)) }
    }

    private fun applyStatus(status: AgentStatus) {
        val detail = if (status.detail.isEmpty()) state.value.utterances.lastOrNull() ?: "" else status.detail
        show(status.phase, status.label, detail, status.countdown?.let { Math.ceil(it).toInt() })
    }

    private fun show(phase: AgentPhase, label: String, detail: String, countdown: Int? = null) {
        update { it.copy(phase = phase, label = label, heard = detail) }
        surface?.update(AgentStatus(phase, label, detail, countdown?.toDouble()))
        StardiveService.update(appContext, if (countdown != null) "$label $countdown" else label, detail)
    }

    private fun update(change: (UiState) -> UiState) {
        state.value = change(state.value)
    }

    /** A snapshot for the app's status view. */
    fun status(): Map<String, Any> = mapOf(
        "running" to running,
        "phase" to state.value.phase.name,
        "label" to state.value.label,
        "heard" to state.value.heard,
        "utterances" to state.value.utterances,
        "problem" to state.value.problem,
        "audio_level" to state.value.level,
        "model" to modelName,
        "uptime_s" to if (running) (System.currentTimeMillis() - startedAt) / 1000.0 else 0.0,
        "secrets" to SecretStore.present(appContext),
        "log" to log.recent,
    )
}
