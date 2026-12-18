package dev.freefall.android

/** What the agent sees on one step. Coordinates in [elements] are screen pixels. */
data class Observation(
    val packageName: String?,
    val elements: List<UiElement>,
    val jpegBase64: String?,
    /** Screenshot size sent to the model, and screen pixels per screenshot pixel. */
    val imageWidth: Int,
    val imageHeight: Int,
    val scale: Double,
)

/** The phone, as the agent uses it (the accessibility service; a fake in tests). */
interface Device {
    fun observe(): Observation
    /** Performs the action; returns what happened, in words for the model. */
    fun perform(action: Action, obs: Observation): String
    /** Asks the user; blocks until they answer. false when they say no or stop. */
    fun confirm(question: String): Boolean
    /** Shows where a step points (the companion marker), in screen pixels. */
    fun mark(x: Int, y: Int, label: String)
    fun status(text: String)
    val stopped: Boolean
}

fun interface Planner {
    fun complete(p: Prompt): String
}

sealed class Outcome {
    data class Done(val answer: String) : Outcome()
    data class NeedsUser(val question: String) : Outcome()
    data class Planned(val step: String) : Outcome()
    object Stopped : Outcome()
    data class Failed(val why: String) : Outcome()
}

/**
 * The loop: look, ask the model for one step, check it with the gate, act,
 * and look again. Model replies that do not parse are sent back with the
 * reason, up to three times in a row.
 */
class Agent(
    private val planner: Planner,
    private val device: Device,
    private val mode: Mode,
    private val maxSteps: Int,
    private val log: (String) -> Unit,
) {
    fun run(request: String): Outcome {
        val history = mutableListOf<String>()
        var badReplies = 0
        var refusedInARow = 0
        for (n in 1..maxSteps) {
            if (device.stopped) return Outcome.Stopped
            device.status("Step $n: looking")
            val obs = try {
                device.observe()
            } catch (e: Exception) {
                return Outcome.Failed("cannot read the screen: ${e.message}")
            }
            if (device.stopped) return Outcome.Stopped
            device.status("Step $n: thinking")
            val text = Prompts.step(request, history, obs.packageName, obs.elements, obs.imageWidth, obs.imageHeight)
            val reply = try {
                planner.complete(Prompt(Prompts.SYSTEM, text, obs.jpegBase64))
            } catch (e: Exception) {
                return Outcome.Failed(e.message ?: "the model call failed")
            }
            if (device.stopped) return Outcome.Stopped
            val step = try {
                Protocol.parse(reply)
            } catch (e: IllegalArgumentException) {
                badReplies++
                log("Model reply not understood (${e.message})")
                if (badReplies >= 3) return Outcome.Failed("the model's replies could not be read three times in a row")
                history += "(your last reply was not valid: ${e.message}; reply with one JSON object)"
                continue
            }
            badReplies = 0
            val action = toScreen(step.action, obs.scale)
            if (step.thought.isNotBlank()) log("💭 ${step.thought}")
            when (action) {
                is Action.Done -> return Outcome.Done(action.answer)
                is Action.Ask -> return Outcome.NeedsUser(action.question)
                else -> {}
            }
            point(action, obs)?.let { (x, y) -> device.mark(x, y, action.describe()) }
            if (mode == Mode.DRY_RUN) {
                log("Would ${action.describe()}")
                return Outcome.Planned(action.describe())
            }
            when (val v = Safety.check(action, obs.elements, mode, obs.packageName)) {
                is Verdict.Refuse -> {
                    log("⛔ ${action.describe()}: ${v.why}")
                    history += "${action.describe()} -> refused: ${v.why}"
                    if (++refusedInARow >= 3) return Outcome.Failed("three steps in a row were refused: ${v.why}")
                    continue
                }
                is Verdict.Confirm -> {
                    device.status("Waiting for you")
                    if (!device.confirm(v.why)) {
                        if (device.stopped) return Outcome.Stopped
                        log("✋ Skipped: ${action.describe()}")
                        return Outcome.Stopped
                    }
                }
                Verdict.Allow -> {}
            }
            refusedInARow = 0
            device.status("Step $n: ${action.describe()}")
            val result = try {
                device.perform(action, obs)
            } catch (e: Exception) {
                "failed: ${e.message}"
            }
            log("▶ ${action.describe()} → $result")
            history += "${step.thought.ifBlank { "-" }} | ${action.describe()} -> $result"
        }
        return Outcome.Failed("stopped after $maxSteps steps without finishing")
    }

    companion object {
        /** Screenshot pixels from the model to screen pixels. */
        fun toScreen(a: Action, scale: Double): Action {
            fun s(v: Int?) = v?.let { (it * scale).toInt() }
            return when (a) {
                is Action.Tap -> if (a.id == null) a.copy(x = s(a.x), y = s(a.y)) else a
                is Action.LongPress -> if (a.id == null) a.copy(x = s(a.x), y = s(a.y)) else a
                is Action.Swipe -> Action.Swipe(s(a.x1)!!, s(a.y1)!!, s(a.x2)!!, s(a.y2)!!)
                else -> a
            }
        }

        /** Where on screen an action points, for the marker. */
        fun point(a: Action, obs: Observation): Pair<Int, Int>? {
            val el = Safety.target(a, obs.elements)
            return when {
                el != null -> el.box.centerX to el.box.centerY
                a is Action.Tap && a.x != null && a.y != null -> a.x to a.y
                a is Action.LongPress && a.x != null && a.y != null -> a.x to a.y
                a is Action.Swipe -> a.x1 to a.y1
                else -> null
            }
        }
    }
}
