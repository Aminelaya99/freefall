package dev.freefall.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * The accessibility service: Freefall's eyes and hands on this phone, and the
 * floating bubble (status, Talk, Stop, and the questions the gate asks).
 * Nothing is captured or done until the user gives a request.
 */
class AgentService : AccessibilityService(), Device {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val stop = AtomicBoolean(false)
    private lateinit var wm: WindowManager
    private var bubble: LinearLayout? = null
    private var statusView: TextView? = null
    private var askRow: LinearLayout? = null
    private var talkButton: Button? = null
    private var stopButton: Button? = null
    private var marker: MarkerView? = null
    private var recognizer: SpeechRecognizer? = null
    private var pendingAnswer: AtomicReference<CountDownLatch?> = AtomicReference(null)
    @Volatile private var answer = false
    /** The nodes of the last observation, by element id (valid for one step). */
    private val nodes = mutableMapOf<Int, AccessibilityNodeInfo>()
    /** The last request, and the question the agent asked about it, for a spoken answer. */
    private var lastRequest: String? = null
    private var lastQuestion: String? = null

    override val stopped: Boolean get() = stop.get()

    override fun onServiceConnected() {
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        addOverlays()
        AgentBus.log("Agent ready. Tap Talk on the bubble, or use the Freefall app.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { stopTask() }

    override fun onDestroy() {
        stopTask()
        instance = null
        main.post {
            recognizer?.destroy()
            listOfNotNull(bubble, marker).forEach { runCatching { wm.removeView(it) } }
        }
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---- tasks ----

    fun startTask(request: String) {
        if (AgentBus.running) return
        val prefs = Prefs(this)
        val provider = prefs.provider
        val key = if (provider.needsKey) prefs.key(provider) else null
        if (provider.needsKey && key.isNullOrBlank()) {
            AgentBus.log(getString(R.string.need_key, provider.label))
            status(getString(R.string.need_key, provider.label))
            return
        }
        val base = if (provider == Provider.LOCAL) prefs.baseUrl else provider.baseUrl
        val client = ModelClient(provider, prefs.model(provider), key, base)
        val mode = prefs.mode
        val maxSteps = prefs.maxSteps
        stop.set(false)
        lastRequest = request
        lastQuestion = null
        AgentBus.setRunning(true)
        AgentBus.log("")
        AgentBus.log("▷ $request  [${provider.label} · ${prefs.model(provider)} · ${mode.key}]")
        main.post { refreshBubble() }
        worker.execute {
            val outcome = try {
                Agent(client::complete, this, mode, maxSteps) { AgentBus.log(it) }.run(request)
            } catch (e: Exception) {
                Outcome.Failed(e.message ?: e.toString())
            }
            val end = when (outcome) {
                is Outcome.Done -> "✅ ${outcome.answer.ifBlank { "Done." }}"
                is Outcome.NeedsUser -> { lastQuestion = outcome.question; "❓ ${outcome.question} (tap Talk to answer)" }
                is Outcome.Planned -> "Dry run: would ${outcome.step}. Switch the mode to act."
                Outcome.Stopped -> "■ Stopped."
                is Outcome.Failed -> "⚠ ${outcome.why}"
            }
            AgentBus.log(end)
            AgentBus.setRunning(false)
            status(end)
            main.postDelayed({ if (!AgentBus.running) marker?.clear() }, 2500)
            main.post { refreshBubble() }
        }
    }

    fun stopTask() {
        stop.set(true)
        pendingAnswer.getAndSet(null)?.let { answer = false; it.countDown() }
        main.post { askRow?.visibility = View.GONE; refreshBubble() }
    }

    /** A spoken or typed request; an answer to the agent's last question continues that task. */
    fun handleRequest(text: String) {
        val q = lastQuestion
        val r = lastRequest
        val request = if (q != null && r != null) "$r\n(You asked: \"$q\". The user answered: \"$text\")" else text
        startTask(request)
    }

    // ---- Device ----

    override fun observe(): Observation {
        main.post { marker?.clear() }
        Thread.sleep(150)
        val (jpeg, w, h, scale) = screenshot()
        val found = mutableListOf<Pair<UiElement, AccessibilityNodeInfo>>()
        var pkg: String? = null
        val roots = runCatching {
            windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
                .sortedByDescending { it.layer }
                .mapNotNull { win ->
                    win.root?.also { if (pkg == null && win.type == AccessibilityWindowInfo.TYPE_APPLICATION) pkg = it.packageName?.toString() }
                }
        }.getOrDefault(emptyList()).ifEmpty { listOfNotNull(rootInActiveWindow) }
        if (pkg == null) pkg = rootInActiveWindow?.packageName?.toString()
        val seen = mutableSetOf<String>()
        for (root in roots) collect(root, found, seen, 0)
        // Numbered top to bottom, left to right: the order a person reads the screen.
        val sorted = found.sortedWith(compareBy({ it.first.box.top / 24 }, { it.first.box.left }))
        nodes.clear()
        val elements = sorted.mapIndexed { i, (e, node) ->
            nodes[i + 1] = node
            e.copy(id = i + 1)
        }
        return Observation(pkg, elements, jpeg, w, h, scale)
    }

    private fun collect(n: AccessibilityNodeInfo, out: MutableList<Pair<UiElement, AccessibilityNodeInfo>>, seen: MutableSet<String>, depth: Int) {
        if (depth > 40 || out.size >= 250) return
        if (!n.isVisibleToUser) return
        val r = Rect().also { n.getBoundsInScreen(it) }
        val text = n.text?.toString().orEmpty()
        val desc = n.contentDescription?.toString().orEmpty()
        val hint = n.hintText?.toString().orEmpty()
        val useful = n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable ||
            text.isNotBlank() || desc.isNotBlank()
        if (useful && r.width() > 2 && r.height() > 2) {
            val key = "${r.flattenToString()}|$text|$desc"
            if (seen.add(key)) {
                out += UiElement(
                    id = 0,
                    kind = n.className?.toString()?.substringAfterLast('.') ?: "View",
                    text = if (n.isPassword) "" else text,
                    description = desc,
                    hint = hint,
                    viewId = n.viewIdResourceName.orEmpty(),
                    box = Box(r.left, r.top, r.right, r.bottom),
                    clickable = n.isClickable || n.isLongClickable,
                    editable = n.isEditable,
                    scrollable = n.isScrollable,
                    checkable = n.isCheckable,
                    checked = n.isChecked,
                    password = n.isPassword,
                    focused = n.isFocused,
                ) to n
            }
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out, seen, depth + 1) }
    }

    private data class Shot(val jpeg: String?, val w: Int, val h: Int, val scale: Double)

    private fun screenshot(): Shot {
        repeat(3) { attempt ->
            val latch = CountDownLatch(1)
            val result = AtomicReference<Bitmap?>(null)
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(s: ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)
                    result.set(hw?.copy(Bitmap.Config.ARGB_8888, false))
                    hw?.recycle()
                    s.hardwareBuffer.close()
                    latch.countDown()
                }
                override fun onFailure(code: Int) { latch.countDown() }
            })
            latch.await(3, TimeUnit.SECONDS)
            val bmp = result.get()
            if (bmp != null) {
                val longEdge = max(bmp.width, bmp.height)
                val scale = if (longEdge > MAX_EDGE) longEdge.toDouble() / MAX_EDGE else 1.0
                val w = (bmp.width / scale).toInt()
                val h = (bmp.height / scale).toInt()
                val small = if (scale > 1.0) Bitmap.createScaledBitmap(bmp, w, h, true) else bmp
                val bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                if (small !== bmp) small.recycle()
                bmp.recycle()
                return Shot(Base64.encodeToString(bytes, Base64.NO_WRAP), w, h, scale)
            }
            // Android allows one screenshot about every 333 ms; a secure screen gives none.
            Thread.sleep(400L * (attempt + 1))
        }
        val m = resources.displayMetrics
        return Shot(null, m.widthPixels, m.heightPixels, 1.0)
    }

    override fun perform(action: Action, obs: Observation): String {
        val result = when (action) {
            is Action.Tap -> tap(action.id, action.x, action.y, long = false)
            is Action.LongPress -> tap(action.id, action.x, action.y, long = true)
            is Action.Type -> type(action)
            is Action.Scroll -> scroll(action)
            is Action.Swipe -> if (gesture(action.x1, action.y1, action.x2, action.y2, 350)) "swiped" else "the swipe was cancelled"
            is Action.OpenApp -> openApp(action.name)
            is Action.Global -> {
                val g = when (action.name) {
                    "back" -> GLOBAL_ACTION_BACK
                    "home" -> GLOBAL_ACTION_HOME
                    "recents" -> GLOBAL_ACTION_RECENTS
                    else -> GLOBAL_ACTION_NOTIFICATIONS
                }
                if (performGlobalAction(g)) "pressed ${action.name}" else "${action.name} failed"
            }
            is Action.Wait -> { Thread.sleep((action.seconds * 1000).toLong()); "waited" }
            is Action.Done, is Action.Ask -> "-"
        }
        // Let the screen settle before the next look.
        Thread.sleep(SETTLE_MS)
        return result
    }

    private fun tap(id: Int?, x: Int?, y: Int?, long: Boolean): String {
        if (id != null) {
            val n = nodes[id] ?: return "no element [$id]"
            var c: AccessibilityNodeInfo? = n
            var hops = 0
            while (c != null && hops < 4) {
                val ok = if (long) c.isLongClickable && c.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                else c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) return if (long) "long-pressed [$id]" else "tapped [$id]"
                c = c.parent
                hops++
            }
            val r = Rect().also { n.getBoundsInScreen(it) }
            return if (gesture(r.centerX(), r.centerY(), r.centerX(), r.centerY(), if (long) 700 else 60)) "tapped [$id] at its center" else "the tap was cancelled"
        }
        val px = x ?: return "no point"
        val py = y ?: return "no point"
        return if (gesture(px, py, px, py, if (long) 700 else 60)) "tapped ($px,$py)" else "the tap was cancelled"
    }

    private fun editableUnder(n: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (n == null || depth > 6) return null
        if (n.isEditable) return n
        for (i in 0 until n.childCount) editableUnder(n.getChild(i), depth + 1)?.let { return it }
        return null
    }

    private fun type(a: Action.Type): String {
        val target = (a.id?.let { editableUnder(nodes[it]) }) ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: return if (a.id != null) "element [${a.id}] is not a text field" else "no text field has focus; give the field's id"
        if (target.isPassword) return "refused: password field"
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, a.text) }
        if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "the field did not accept the text"
        if (a.submit) {
            Thread.sleep(200)
            val ok = target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            return if (ok) "typed and pressed Enter" else "typed; Enter was not accepted (tap the send button)"
        }
        return "typed"
    }

    private fun scroll(a: Action.Scroll): String {
        val forward = a.direction == "down" || a.direction == "right"
        a.id?.let { id ->
            var c: AccessibilityNodeInfo? = nodes[id]
            var hops = 0
            while (c != null && hops < 5) {
                if (c.isScrollable && c.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                    return "scrolled ${a.direction}"
                }
                c = c.parent
                hops++
            }
        }
        val m = resources.displayMetrics
        val cx = m.widthPixels / 2
        val cy = m.heightPixels / 2
        val dy = m.heightPixels / 3
        val dx = m.widthPixels / 3
        val ok = when (a.direction) {
            "down" -> gesture(cx, cy + dy / 2, cx, cy - dy, 300)
            "up" -> gesture(cx, cy - dy / 2, cx, cy + dy, 300)
            "right" -> gesture(cx + dx, cy, cx - dx, cy, 300)
            else -> gesture(cx - dx, cy, cx + dx, cy, 300)
        }
        return if (ok) "scrolled ${a.direction}" else "the scroll was cancelled"
    }

    private fun gesture(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long): Boolean {
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        val latch = CountDownLatch(1)
        var ok = false
        main.post {
            val sent = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            }, null)
            if (!sent) latch.countDown()
        }
        latch.await(ms + 2000, TimeUnit.MILLISECONDS)
        return ok
    }

    private fun openApp(name: String): String {
        val pm = packageManager
        // The int-flags overload: the ResolveInfoFlags one needs Android 13 (minSdk is 11).
        @Suppress("DEPRECATION")
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0).map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        val match = AppMatch.best(name, apps) ?: return "no installed app named \"$name\" (installed: ${apps.take(40).joinToString { it.first }})"
        if (match.second == packageName) return "refused: Freefall does not open itself"
        val intent = pm.getLaunchIntentForPackage(match.second)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return "${match.first} cannot be opened"
        startActivity(intent)
        Thread.sleep(800)
        return "opened ${match.first}"
    }

    override fun confirm(question: String): Boolean {
        val latch = CountDownLatch(1)
        answer = false
        pendingAnswer.set(latch)
        main.post {
            statusView?.text = "${getString(R.string.confirm_title)}: $question"
            askRow?.visibility = View.VISIBLE
        }
        while (!latch.await(200, TimeUnit.MILLISECONDS)) if (stop.get()) return false
        main.post { askRow?.visibility = View.GONE }
        return answer && !stop.get()
    }

    private fun answer(yes: Boolean) {
        answer = yes
        pendingAnswer.getAndSet(null)?.countDown()
        askRow?.visibility = View.GONE
    }

    override fun mark(x: Int, y: Int, label: String) {
        main.post { marker?.show(x.toFloat(), y.toFloat(), label) }
    }

    override fun status(text: String) {
        main.post { statusView?.text = text }
    }

    // ---- voice ----

    fun listen() {
        main.post {
            if (AgentBus.running) return@post
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                status("No speech recognition on this phone (install Google app / Speech Services).")
                return@post
            }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                status("Allow the microphone in the Freefall app first.")
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return@post
            }
            recognizer?.destroy()
            val r = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer = r
            talkButton?.text = getString(R.string.listening)
            r.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    talkButton?.text = getString(R.string.talk)
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (text.isBlank()) status("I did not catch that.") else {
                        status("“$text”")
                        handleRequest(text)
                    }
                }
                override fun onError(error: Int) {
                    talkButton?.text = getString(R.string.talk)
                    status(if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) "I did not catch that." else "Voice error $error")
                }
                override fun onReadyForSpeech(params: Bundle?) { status(getString(R.string.listening)) }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                Prefs(this@AgentService).voiceLanguage.takeIf { it.isNotBlank() }?.let { putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) }
            })
        }
    }

    // ---- overlays ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("ClickableViewAccessibility")
    private fun addOverlays() {
        val m = MarkerView(this)
        wm.addView(
            m,
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ),
        )
        marker = m

        fun button(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 13f
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), 0, dp(12), 0)
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(color) }
            setOnClickListener { onClick() }
        }
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.argb(235, 17, 19, 24)) }
            elevation = dp(6).toFloat()
        }
        val status = TextView(this).apply {
            text = getString(R.string.app_name) + " · " + getString(R.string.tagline)
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 4
            maxWidth = dp(260)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, 0) }
        val talk = button(getString(R.string.talk), Color.rgb(79, 140, 255)) { listen() }
        val stopB = button(getString(R.string.stop), Color.rgb(220, 60, 60)) { stopTask() }
        val open = button("⋯", Color.rgb(60, 64, 72)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val gap = { View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) } }
        row.addView(talk, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))
        row.addView(gap())
        row.addView(stopB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))
        row.addView(gap())
        row.addView(open, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))
        val ask = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE; setPadding(0, dp(6), 0, 0) }
        ask.addView(button(getString(R.string.confirm_ok), Color.rgb(46, 160, 90)) { answer(true) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))
        ask.addView(gap())
        ask.addView(button(getString(R.string.confirm_skip), Color.rgb(90, 94, 102)) { answer(false) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))
        b.addView(status)
        b.addView(ask)
        b.addView(row)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(80)
        }
        // Drag the bubble by its status text.
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        status.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; true }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (e.rawX - downX).toInt()
                    lp.y = startY + (e.rawY - downY).toInt()
                    runCatching { wm.updateViewLayout(b, lp) }
                    true
                }
                else -> false
            }
        }
        wm.addView(b, lp)
        bubble = b
        statusView = status
        askRow = ask
        talkButton = talk
        stopButton = stopB
        refreshBubble()
    }

    private fun refreshBubble() {
        val running = AgentBus.running
        talkButton?.isEnabled = !running
        talkButton?.alpha = if (running) 0.4f else 1f
        stopButton?.isEnabled = running
        stopButton?.alpha = if (running) 1f else 0.4f
    }

    /** The companion marker: a ring where the next step points, with its label. */
    private class MarkerView(context: Context) : View(context) {
        private var x = -1f
        private var y = -1f
        private var label = ""
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 8f; color = Color.rgb(79, 140, 255) }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 79, 140, 255) }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 34f }
        private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 17, 19, 24) }

        fun show(x: Float, y: Float, label: String) { this.x = x; this.y = y; this.label = clip(label, 48); invalidate() }
        fun clear() { x = -1f; invalidate() }

        override fun onDraw(c: Canvas) {
            if (x < 0) return
            val loc = IntArray(2).also { getLocationOnScreen(it) }
            val px = x - loc[0]
            val py = y - loc[1]
            c.drawCircle(px, py, 46f, dot)
            c.drawCircle(px, py, 46f, ring)
            val w = text.measureText(label)
            val left = (px - w / 2 - 20).coerceIn(8f, width - w - 48f)
            val top = py + 64
            c.drawRoundRect(left, top, left + w + 40, top + 56, 28f, 28f, pill)
            c.drawText(label, left + 20, top + 40, text)
        }
    }

    companion object {
        @Volatile var instance: AgentService? = null
            private set
        private const val MAX_EDGE = 1280
        private const val SETTLE_MS = 900L
    }
}
