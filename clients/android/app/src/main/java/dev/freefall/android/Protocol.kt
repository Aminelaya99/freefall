package dev.freefall.android

import org.json.JSONObject

/** A box in screen pixels. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
    fun area(): Long = width.toLong().coerceAtLeast(0) * height.toLong().coerceAtLeast(0)
}

/** One control on screen, as the model sees it (the id is its number in the list). */
data class UiElement(
    val id: Int,
    val kind: String,
    val text: String,
    val description: String,
    val hint: String,
    val viewId: String,
    val box: Box,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val password: Boolean,
    val focused: Boolean,
) {
    /** Every word that names it: what the safety check reads. */
    val label: String get() = listOf(text, description, hint, viewId.substringAfterLast('/')).filter { it.isNotBlank() }.joinToString(" ")

    /** One line for the model. A password field's text is never shown. */
    fun line(): String {
        val flags = buildList {
            if (clickable) add("click")
            if (editable) add("edit")
            if (scrollable) add("scroll")
            if (checkable) add(if (checked) "checked" else "unchecked")
            if (password) add("password")
            if (focused) add("focused")
        }.joinToString(",")
        val shown = if (password) "" else text
        val parts = buildList {
            add("[$id] $kind")
            if (shown.isNotBlank()) add("\"${clip(shown, 80)}\"")
            if (description.isNotBlank() && description != shown) add("desc=\"${clip(description, 60)}\"")
            if (hint.isNotBlank() && hint != shown) add("hint=\"${clip(hint, 40)}\"")
            if (viewId.isNotBlank()) add("id=${viewId.substringAfterLast('/')}")
            if (flags.isNotEmpty()) add("{$flags}")
            add("@(${box.centerX},${box.centerY})")
        }
        return parts.joinToString(" ")
    }
}

fun clip(s: String, n: Int): String {
    val one = s.replace('\n', ' ').replace('"', '\'').trim()
    return if (one.length <= n) one else one.take(n - 1) + "…"
}

/** What the model asks for in one step. */
sealed class Action {
    data class Tap(val id: Int?, val x: Int?, val y: Int?) : Action()
    data class LongPress(val id: Int?, val x: Int?, val y: Int?) : Action()
    data class Type(val id: Int?, val text: String, val submit: Boolean) : Action()
    data class Scroll(val direction: String, val id: Int?) : Action()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : Action()
    data class OpenApp(val name: String) : Action()
    data class Global(val name: String) : Action()
    data class Wait(val seconds: Double) : Action()
    data class Done(val answer: String) : Action()
    data class Ask(val question: String) : Action()

    fun describe(): String = when (this) {
        is Tap -> if (id != null) "tap [$id]" else "tap ($x,$y)"
        is LongPress -> if (id != null) "long press [$id]" else "long press ($x,$y)"
        is Type -> "type \"${clip(text, 60)}\"" + (if (id != null) " into [$id]" else "") + (if (submit) " and press Enter" else "")
        is Scroll -> "scroll $direction" + (if (id != null) " in [$id]" else "")
        is Swipe -> "swipe ($x1,$y1)→($x2,$y2)"
        is OpenApp -> "open $name"
        is Global -> name
        is Wait -> "wait ${seconds}s"
        is Done -> "done: ${clip(answer, 120)}"
        is Ask -> "ask: ${clip(question, 120)}"
    }
}

/** One parsed model reply: its reasoning in a sentence, and the action. */
data class Step(val thought: String, val action: Action)

object Protocol {
    val GLOBALS = setOf("back", "home", "recents", "notifications")

    /** The first balanced {...} in [text] (models wrap JSON in prose or ``` fences). */
    fun firstJsonObject(text: String): String? {
        var depth = 0
        var start = -1
        var inString = false
        var escaped = false
        for ((i, c) in text.withIndex()) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> if (depth > 0) inString = true
                '{' -> { if (depth == 0) start = i; depth++ }
                '}' -> if (depth > 0) { depth--; if (depth == 0 && start >= 0) return text.substring(start, i + 1) }
            }
        }
        return null
    }

    /** Parses a model reply. Throws IllegalArgumentException with a reason the model can read. */
    fun parse(reply: String): Step {
        val json = firstJsonObject(reply) ?: throw IllegalArgumentException("no JSON object in the reply")
        val o = try { JSONObject(json) } catch (e: Exception) { throw IllegalArgumentException("the JSON does not parse: ${e.message}") }
        val thought = o.optString("thought", "")
        // {"action": "tap", "id": 3} or {"action": {"type": "tap", "id": 3}}
        val a = o.optJSONObject("action") ?: o
        val name = (a.optString("type").ifBlank { o.optString("action") }).trim().lowercase().replace(' ', '_')
        fun int(k: String): Int? = if (a.has(k) && !a.isNull(k)) a.optDouble(k, Double.NaN).takeIf { !it.isNaN() }?.toInt() else null
        fun str(k: String) = a.optString(k, "")
        val action = when (name) {
            "tap", "click" -> Action.Tap(int("id"), int("x"), int("y")).also { requireTarget(it.id, it.x, it.y) }
            "long_press", "longpress", "long_click" -> Action.LongPress(int("id"), int("x"), int("y")).also { requireTarget(it.id, it.x, it.y) }
            "type", "input", "write" -> {
                if (!a.has("text")) throw IllegalArgumentException("type needs \"text\"")
                Action.Type(int("id"), str("text"), a.optBoolean("submit", false) || a.optBoolean("enter", false))
            }
            "scroll" -> {
                val d = str("direction").lowercase().ifBlank { "down" }
                if (d !in setOf("up", "down", "left", "right")) throw IllegalArgumentException("scroll direction is up, down, left or right")
                Action.Scroll(d, int("id"))
            }
            "swipe" -> Action.Swipe(
                int("x1") ?: throw IllegalArgumentException("swipe needs x1 y1 x2 y2"),
                int("y1") ?: throw IllegalArgumentException("swipe needs x1 y1 x2 y2"),
                int("x2") ?: throw IllegalArgumentException("swipe needs x1 y1 x2 y2"),
                int("y2") ?: throw IllegalArgumentException("swipe needs x1 y1 x2 y2"),
            )
            "open_app", "open", "launch" -> Action.OpenApp(str("name").ifBlank { str("app") }.also {
                if (it.isBlank()) throw IllegalArgumentException("open_app needs \"name\"")
            })
            in GLOBALS -> Action.Global(name)
            "wait" -> Action.Wait(a.optDouble("seconds", 1.0).coerceIn(0.2, 10.0))
            "done", "finish", "answer" -> Action.Done(str("answer").ifBlank { str("text") }.ifBlank { thought })
            "ask", "ask_user" -> Action.Ask(str("question").ifBlank { str("text") })
            "" -> throw IllegalArgumentException("no \"action\" in the reply")
            else -> throw IllegalArgumentException("unknown action \"$name\"")
        }
        return Step(thought, action)
    }

    private fun requireTarget(id: Int?, x: Int?, y: Int?) {
        if (id == null && (x == null || y == null)) throw IllegalArgumentException("give an element \"id\" or both \"x\" and \"y\"")
    }

    /** The element at a point: the smallest one whose box holds it. */
    fun elementAt(elements: List<UiElement>, x: Int, y: Int): UiElement? =
        elements.filter { it.box.contains(x, y) }.minByOrNull { it.box.area() }
}
