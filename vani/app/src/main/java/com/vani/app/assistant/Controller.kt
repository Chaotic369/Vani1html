package com.vani.app.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import com.vani.app.data.*
import com.vani.app.executor.*
import com.vani.app.gemini.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class LogLine(val text: String, val state: Char /* ' ' pending, '>' running, 'v' ok, 'x' failed */)

/** A step list waiting for user approval before it runs (AI plans, risky actions, missing inputs). */
data class Pending(val title: String, val steps: List<Step>, val inputs: Map<String, String>, val missing: List<String>, val fromAi: Boolean, val risky: List<String>)

data class AssistantState(
    val listening: Boolean = false, val heard: String = "", val status: String = "Idle · tap the mic or use a trigger",
    val thinking: Boolean = false, val running: Boolean = false, val log: List<LogLine> = emptyList(),
    val pending: Pending? = null, val error: String? = null, val level: Float = 0f,
)

class Controller(private val ctx: Context, private val repo: Repo, private val settings: SettingsRepo, private val gemini: GeminiClient) {
    private val handler = CoroutineExceptionHandler { _, e ->
        android.util.Log.e("Vani", "Controller error", e)
        _state.update { it.copy(listening = false, thinking = false, running = false, status = "Idle", error = "Internal error: ${e.javaClass.simpleName}: ${e.message}") }
        onStatus?.invoke(null); onWakeResume?.invoke()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + handler)
    private val speech = Speech(ctx)
    private val _state = MutableStateFlow(AssistantState())
    val state: StateFlow<AssistantState> = _state
    private var runJob: Job? = null
    var onWakeResume: (() -> Unit)? = null     // lets WakeWordService re-open the mic afterwards
    var onWakePause: (() -> Unit)? = null
    var onStatus: ((String?) -> Unit)? = null  // floating pill

    private fun set(f: (AssistantState) -> AssistantState) = _state.update(f)

    fun startListening(source: String) {
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            set { it.copy(error = "Microphone permission is missing. Grant it in Settings > Permissions.") }; return
        }
        scope.launch {
            val silence = settings.prefs.first().silenceSec
            onWakePause?.invoke()
            set { it.copy(listening = true, heard = "", error = null, status = "Listening… ($source)", pending = null) }
            onStatus?.invoke("Listening…")
            speech.start(silence, object : Speech.Cb {
                override fun onPartial(text: String) = set { it.copy(heard = text) }
                override fun onLevel(rms: Float) = set { it.copy(level = rms) }
                override fun onFinal(text: String) { set { it.copy(listening = false, heard = text) }; onWakeResume?.invoke(); handle(text) }
                override fun onError(msg: String) { set { it.copy(listening = false, error = msg, status = "Idle") }; onStatus?.invoke(null); onWakeResume?.invoke() }
            })
        }
    }
    fun cancelListening() { speech.stop(); set { it.copy(listening = false, status = "Idle") }; onStatus?.invoke(null); onWakeResume?.invoke() }

    /** Entry point for voice and typed commands. Local first; Gemini only when nothing local matches. */
    fun handle(command: String) {
        scope.launch {
            set { it.copy(heard = command, error = null, status = "Understanding…", log = emptyList()) }
            val (apps, actions, aliases) = repo.snapshot()
            when (val m = IntentMatcher(apps, actions, aliases).match(command)) {
                is LocalIntent.RunAction -> stage(m.action.name, m.action.steps, m.inputs, m.action, false)
                is LocalIntent.NeedInputs -> stage(m.action.name, m.action.steps, m.known, m.action, false)
                is LocalIntent.NeedsSetup -> set { it.copy(status = "Idle", error = "“${m.action.name}” has no steps yet. Open Actions and tap Set up.") }
                is LocalIntent.OpenApp -> stage("Open ${m.app.label}", listOf(Step(StepType.LAUNCH, value = m.app.packageName)), emptyMap(), null, false)
                is LocalIntent.CallContact -> call(m.alias)
                LocalIntent.None -> askGemini(command, apps)
            }
        }
    }

    private suspend fun stage(title: String, steps: List<Step>, inputs: Map<String, String>, a: ActionDef?, fromAi: Boolean) {
        val risky = if (settings.prefs.first().confirmRisky) Safety.riskyWords(title, steps) else emptyList()
        val missing = InputTemplate.variablesIn(steps).filter { inputs[it].isNullOrBlank() }
        // Local, safe, complete actions run directly; AI plans, risky ones and missing inputs wait for the user.
        if (!fromAi && risky.isEmpty() && missing.isEmpty()) { execute(title, steps, inputs); return }
        set { it.copy(pending = Pending(title, steps, inputs, missing, fromAi, risky), status = "Waiting for your approval") }
    }

    fun approve(extraInputs: Map<String, String>) {
        val p = _state.value.pending ?: return
        val all = p.inputs + extraInputs
        val miss = InputTemplate.missing(p.steps, all)
        if (miss.isNotEmpty()) { set { it.copy(error = "Fill in: ${miss.joinToString()}") }; return }
        set { it.copy(pending = null) }
        execute(p.title, p.steps, all)
    }
    fun reject() = set { it.copy(pending = null, status = "Idle") }

    /** Runs steps via the AccessibilityService. [stop] cancels the coroutine, which aborts at the next suspension point. */
    fun execute(title: String, steps: List<Step>, inputs: Map<String, String>) {
        val svc = VaniAccessibilityService.instance
        if (svc == null) { set { it.copy(error = "Accessibility service is off. Enable it in Settings > Permissions.", status = "Idle") }; return }
        runJob?.cancel()
        runJob = scope.launch {
            set { it.copy(running = true, error = null, status = "Running: $title", log = steps.map { s -> LogLine(describeStep(InputTemplate.apply(s, inputs)), ' ') }) }
            onStatus?.invoke("Running: $title")
            var failure: String? = null
            try {
                failure = StepExecutor(svc.driver()).run(steps, inputs) { ev ->
                    when (ev) {
                        is StepEvent.Started -> mark(ev.index, '>')
                        is StepEvent.Done -> mark(ev.index, 'v')
                        is StepEvent.Failed -> mark(ev.index, 'x')
                        StepEvent.Finished -> {}
                    }
                }
            } catch (e: CancellationException) {
                failure = "Stopped by you"
                withContext(NonCancellable) { repo.log(title, false, failure!!) }
                set { it.copy(running = false, status = "Stopped") }; onStatus?.invoke(null); throw e
            }
            repo.log(title, failure == null, failure ?: "Completed ${steps.size} steps")
            set { it.copy(running = false, status = if (failure == null) "Done: $title" else "Failed", error = failure) }
            onStatus?.invoke(null)
        }
    }
    private fun mark(i: Int, c: Char) = set { s -> s.copy(log = s.log.mapIndexed { j, l -> if (j == i) l.copy(state = c) else l }) }

    fun stop() { runJob?.cancel(); speech.stop(); set { it.copy(listening = false, thinking = false) }; onStatus?.invoke(null) }

    private suspend fun call(a: ContactAlias) {
        val perm = ctx.checkSelfPermission(android.Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val i = Intent(if (perm) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(a.number))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }.onFailure { e -> set { it.copy(error = "Could not start the call: ${e.message}") }; return }
        repo.log("Call ${a.contactName}", true, if (perm) "Dialed" else "Opened dialer (CALL_PHONE not granted)")
        set { it.copy(status = if (perm) "Calling ${a.contactName}" else "Dialer opened for ${a.contactName}") }
    }

    private suspend fun askGemini(command: String, apps: List<AppDef>) {
        set { it.copy(thinking = true, status = "Asking Gemini…") }
        try {
            val plan = gemini.plan(command, apps, settings.prefs.first().model)
            when (val v = PlanValidator.validate(plan, apps.map { it.packageName }.toSet())) {
                is PlanResult.Ok -> { set { it.copy(thinking = false) }; stage(plan.summary.ifBlank { command }, v.steps, emptyMap(), null, true) }
                is PlanResult.Invalid -> set { it.copy(thinking = false, status = "Idle", error = "Gemini's plan was rejected: " + v.errors.joinToString(" ")) }
            }
        } catch (e: GeminiException) {
            set { it.copy(thinking = false, status = "Idle", error = e.message + (e.retryAfterSec?.let { " Retry in ${it}s." } ?: "")) }
        }
    }
    fun clearError() = set { it.copy(error = null) }
    fun setNotice(msg: String) = set { it.copy(error = msg) }
}
