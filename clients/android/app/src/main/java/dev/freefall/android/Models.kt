package dev.freefall.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A model provider: how to reach it and its default model. Mirrors the desktop app's list. */
enum class Provider(
    val label: String,
    val defaultModel: String,
    val baseUrl: String,
    val keyHint: String,
    val company: String,
    val needsKey: Boolean = true,
) {
    OPENROUTER("OpenRouter", "anthropic/claude-haiku-5.5", "https://openrouter.ai/api/v1", "openrouter.ai/keys", "OpenRouter"),
    OPENAI("OpenAI", "gpt-6-luna", "https://api.openai.com/v1", "platform.openai.com/api-keys", "OpenAI"),
    ANTHROPIC("Anthropic", "claude-haiku-5-5", "https://api.anthropic.com/v1", "console.anthropic.com/settings/keys", "Anthropic"),
    GEMINI("Gemini", "gemini-3.1-flash-lite", "https://generativelanguage.googleapis.com/v1beta", "aistudio.google.com/apikey", "Google"),
    LOCAL("Local server", "qwen3-vl:4b-instruct", "http://192.168.1.10:11434/v1", "Ollama or LM Studio on your network; no key", "your own server", needsKey = false);

    companion object {
        fun of(name: String?) = entries.firstOrNull { it.name == name } ?: OPENROUTER
    }
}

/** What one step sends: the instructions, the text part and an optional JPEG screenshot. */
data class Prompt(val system: String, val text: String, val jpegBase64: String?)

class ModelError(message: String) : IOException(message)

object Prompts {
    val SYSTEM = """
You are Freefall, an agent that operates an Android phone for the user, one step at a time.
Each turn you get the user's request, what you did so far, the current app, a numbered list of the
controls on screen and a screenshot. Reply with ONE JSON object and nothing else:
{"thought": "<one short sentence: what you see and why this step>", "action": {"type": "...", ...}}

Actions:
- {"type":"tap","id":N}                 tap control N (prefer ids from the list)
- {"type":"tap","x":X,"y":Y}            tap a point in screenshot pixels, only if no id fits
- {"type":"long_press","id":N}
- {"type":"type","id":N,"text":"...","submit":false}   replace the text of field N; submit=true presses Enter
- {"type":"scroll","direction":"down|up|left|right","id":N}   id optional: the list to scroll
- {"type":"swipe","x1":..,"y1":..,"x2":..,"y2":..}
- {"type":"open_app","name":"WhatsApp"} open an installed app by its name
- {"type":"back"} | {"type":"home"} | {"type":"recents"} | {"type":"notifications"}
- {"type":"wait","seconds":2}           when the screen is still loading
- {"type":"done","answer":"..."}        the request is complete; answer in the user's language
- {"type":"ask","question":"..."}       you need information only the user has

Rules:
- One action per reply. Check the new screen before the next step; never assume a step worked.
- Use open_app to start an app rather than looking for its icon.
- To write in a field, use type on that field (tap it first only if type fails).
- Never type passwords, card numbers or codes; ask the user to do it.
- Do not repeat the same failing step more than twice: try another way or ask.
- Write "answer" and "question" in the language the user used (Arabic, Darija, French, English...).
""".trimIndent()

    fun step(
        request: String,
        history: List<String>,
        packageName: String?,
        elements: List<UiElement>,
        imageWidth: Int,
        imageHeight: Int,
        maxElements: Int = 120,
    ): String = buildString {
        append("User request: ").append(request.trim()).append('\n')
        append("Current app: ").append(packageName ?: "unknown").append('\n')
        if (history.isEmpty()) append("Steps so far: none\n") else {
            append("Steps so far:\n")
            history.takeLast(15).forEachIndexed { i, h -> append("${i + 1}. ").append(h).append('\n') }
        }
        append("Screenshot: ${imageWidth}x$imageHeight pixels (x, y in these pixels).\n")
        append("Controls on screen:\n")
        if (elements.isEmpty()) append("(none readable: use the screenshot)\n")
        elements.take(maxElements).forEach { append(it.line()).append('\n') }
        if (elements.size > maxElements) append("(${elements.size - maxElements} more not listed)\n")
        append("Reply with the JSON object for the next step.")
    }
}

/** Calls a provider's API. Blocking: call it off the main thread. */
class ModelClient(
    private val provider: Provider,
    private val model: String,
    private val key: String?,
    private val baseUrl: String = provider.baseUrl,
) {
    fun complete(p: Prompt): String = when (provider) {
        Provider.ANTHROPIC -> anthropic(p)
        Provider.GEMINI -> gemini(p)
        else -> openAiCompatible(p)
    }

    private fun openAiCompatible(p: Prompt): String {
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", p.text))
        if (p.jpegBase64 != null) {
            content.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,${p.jpegBase64}")))
        }
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 600)
            .put("temperature", 0)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", p.system))
                    .put(JSONObject().put("role", "user").put("content", content)),
            )
        val headers = buildMap {
            if (!key.isNullOrBlank()) put("Authorization", "Bearer $key")
            if (provider == Provider.OPENROUTER) {
                put("X-Title", "Freefall for Android")
            }
        }
        val r = post("${baseUrl.trimEnd('/')}/chat/completions", headers, body)
        return r.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
            ?.takeIf { it.isNotBlank() } ?: throw ModelError("the model returned no text")
    }

    private fun anthropic(p: Prompt): String {
        val content = JSONArray()
        if (p.jpegBase64 != null) {
            content.put(
                JSONObject().put("type", "image").put(
                    "source",
                    JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", p.jpegBase64),
                ),
            )
        }
        content.put(JSONObject().put("type", "text").put("text", p.text))
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 600)
            .put("system", p.system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        val r = post(
            "${baseUrl.trimEnd('/')}/messages",
            mapOf("x-api-key" to (key ?: ""), "anthropic-version" to "2023-06-01"),
            body,
        )
        val blocks = r.optJSONArray("content") ?: throw ModelError("the model returned no content")
        return (0 until blocks.length()).mapNotNull { blocks.optJSONObject(it) }
            .filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
            .takeIf { it.isNotBlank() } ?: throw ModelError("the model returned no text")
    }

    private fun gemini(p: Prompt): String {
        val parts = JSONArray().put(JSONObject().put("text", p.text))
        if (p.jpegBase64 != null) {
            parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", p.jpegBase64)))
        }
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", p.system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0).put("maxOutputTokens", 600))
        val r = post(
            "${baseUrl.trimEnd('/')}/models/$model:generateContent",
            mapOf("x-goog-api-key" to (key ?: "")),
            body,
        )
        val out = r.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw ModelError("the model returned no text")
        return (0 until out.length()).joinToString("") { out.optJSONObject(it)?.optString("text") ?: "" }
            .takeIf { it.isNotBlank() } ?: throw ModelError("the model returned no text")
    }

    private fun post(url: String, headers: Map<String, String>, body: JSONObject): JSONObject {
        val u = URL(url)
        if (u.protocol != "https" && !isPrivateHost(u.host)) {
            throw ModelError("refusing to send the screen over plain http to ${u.host}; use https")
        }
        val c = (u.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 90_000
            doOutput = true
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw ModelError("${provider.label} answered HTTP $code: ${errorMessage(text)}")
            return try { JSONObject(text) } catch (e: Exception) { throw ModelError("${provider.label} sent a reply that is not JSON") }
        } finally {
            c.disconnect()
        }
    }

    companion object {
        /** The provider's own error message, without echoing a key. */
        fun errorMessage(body: String): String {
            val msg = try {
                val o = JSONObject(body)
                o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: o.optString("message").takeIf { it.isNotBlank() }
                    ?: o.optString("error")
            } catch (e: Exception) {
                body
            }
            return clip(msg.replace(Regex("(sk|AIza|or)-?[A-Za-z0-9_\\-]{16,}"), "[key]"), 200)
        }

        /** LAN and loopback hosts, where a local model server may run on plain http. */
        fun isPrivateHost(host: String): Boolean {
            val h = host.lowercase()
            if (h == "localhost" || h.endsWith(".local")) return true
            val p = h.split('.').mapNotNull { it.toIntOrNull() }
            if (p.size != 4) return false
            return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) ||
                (p[0] == 100 && p[1] in 64..127)
        }
    }
}
