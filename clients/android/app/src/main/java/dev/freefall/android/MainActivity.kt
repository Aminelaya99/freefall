package dev.freefall.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/** Setup (accessibility, microphone, model and key), the request box and the activity log. */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var request: EditText
    private lateinit var model: EditText
    private lateinit var baseUrl: EditText
    private lateinit var key: EditText
    private lateinit var keyHint: TextView
    private lateinit var log: TextView
    private lateinit var provider: Spinner
    private val onBus: () -> Unit = { refreshLog(); refreshButtons() }

    /** Voice languages offered; "" is the phone's language. */
    private val voiceLanguages = listOf("", "ar-MA", "ar-SA", "fr-FR", "en-US", "es-ES")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        request = findViewById(R.id.request)
        model = findViewById(R.id.model)
        baseUrl = findViewById(R.id.baseUrl)
        key = findViewById(R.id.key)
        keyHint = findViewById(R.id.keyHint)
        log = findViewById(R.id.log)
        provider = findViewById(R.id.provider)

        val modeSpinner = findViewById<Spinner>(R.id.mode)
        modeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf(getString(R.string.mode_dry), getString(R.string.mode_ask), getString(R.string.mode_act)),
        )
        modeSpinner.setSelection(Mode.entries.indexOf(prefs.mode))
        modeSpinner.onItemSelectedListener = selected { prefs.mode = Mode.entries[it] }

        provider.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Provider.entries.map { it.label })
        provider.setSelection(Provider.entries.indexOf(prefs.provider))
        provider.onItemSelectedListener = selected {
            saveModel()
            prefs.provider = Provider.entries[it]
            showProvider()
        }

        val voice = findViewById<Spinner>(R.id.voiceLang)
        voice.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            voiceLanguages.map { if (it.isEmpty()) getString(R.string.voice_lang_default) else it },
        )
        voice.setSelection(voiceLanguages.indexOf(prefs.voiceLanguage).coerceAtLeast(0))
        voice.onItemSelectedListener = selected { prefs.voiceLanguage = voiceLanguages[it] }

        val steps = findViewById<EditText>(R.id.maxSteps)
        steps.setText(prefs.maxSteps.toString())
        steps.setOnFocusChangeListener { _, has -> if (!has) steps.text.toString().toIntOrNull()?.let { prefs.maxSteps = it } }

        findViewById<Button>(R.id.saveKey).setOnClickListener {
            prefs.saveKey(prefs.provider, key.text.toString())
            key.setText("")
            showProvider()
            Toast.makeText(this, if (prefs.hasKey(prefs.provider)) "✓" else "—", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.openService).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.allowMic).setOnClickListener {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)
        }
        findViewById<Button>(R.id.run).setOnClickListener { run(request.text.toString()) }
        findViewById<Button>(R.id.talk).setOnClickListener {
            val s = AgentService.instance ?: return@setOnClickListener toast(getString(R.string.need_service))
            saveAll()
            withConsent {
                s.listen()
                moveTaskToBack(true)
            }
        }
        findViewById<Button>(R.id.stop).setOnClickListener { AgentService.instance?.stopTask() }
        showProvider()
    }

    override fun onResume() {
        super.onResume()
        AgentBus.listen(onBus)
        refreshSetup()
        refreshLog()
        refreshButtons()
    }

    override fun onPause() {
        saveAll()
        AgentBus.unlisten(onBus)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        refreshSetup()
    }

    private fun run(text: String) {
        if (text.isBlank()) return toast(getString(R.string.need_request))
        val service = AgentService.instance ?: return toast(getString(R.string.need_service))
        saveAll()
        val p = prefs.provider
        if (p.needsKey && !prefs.hasKey(p)) return toast(getString(R.string.need_key, p.label))
        withConsent {
            service.startTask(text.trim())
            // The agent works on the apps behind this screen.
            moveTaskToBack(true)
        }
    }

    /** Asks once per company before the first screenshot goes to it. */
    private fun withConsent(then: () -> Unit) {
        val p = prefs.provider
        val company = if (p == Provider.LOCAL) prefs.baseUrl else p.company
        if (prefs.accepted(company)) return then()
        val body = if (p == Provider.LOCAL) getString(R.string.consent_local, company) else getString(R.string.consent_body, company)
        AlertDialog.Builder(this)
            .setTitle(R.string.consent_title)
            .setMessage(body)
            .setPositiveButton(R.string.yes) { _, _ ->
                prefs.accept(company)
                then()
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun saveModel() {
        prefs.setModel(prefs.provider, model.text.toString())
        if (prefs.provider == Provider.LOCAL) prefs.baseUrl = baseUrl.text.toString()
    }

    private fun saveAll() {
        saveModel()
        findViewById<EditText>(R.id.maxSteps).text.toString().toIntOrNull()?.let { prefs.maxSteps = it }
    }

    private fun showProvider() {
        val p = prefs.provider
        model.setText(prefs.typedModel(p))
        model.hint = "${getString(R.string.model_hint)} · ${p.defaultModel}"
        baseUrl.visibility = if (p == Provider.LOCAL) View.VISIBLE else View.GONE
        baseUrl.setText(prefs.baseUrl)
        key.isEnabled = p.needsKey
        findViewById<Button>(R.id.saveKey).isEnabled = p.needsKey
        key.hint = getString(if (prefs.hasKey(p)) R.string.key_saved_hint else R.string.key_hint)
        keyHint.text = p.keyHint
    }

    private fun refreshSetup() {
        val on = serviceEnabled()
        findViewById<TextView>(R.id.serviceState).text =
            getString(R.string.step_service) + if (on) "  " + getString(R.string.done_mark) else ""
        val mic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        findViewById<TextView>(R.id.micState).text =
            getString(R.string.step_mic) + if (mic) "  " + getString(R.string.done_mark) else ""
        findViewById<Button>(R.id.allowMic).isEnabled = !mic
    }

    private fun refreshButtons() {
        val running = AgentBus.running
        findViewById<Button>(R.id.run).isEnabled = !running
        findViewById<Button>(R.id.talk).isEnabled = !running
        findViewById<Button>(R.id.stop).isEnabled = running
    }

    private fun refreshLog() {
        log.text = AgentBus.text()
    }

    private fun serviceEnabled(): Boolean {
        val want = ComponentName(this, AgentService::class.java)
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val split = TextUtils.SimpleStringSplitter(':').apply { setString(enabled) }
        return split.any { ComponentName.unflattenFromString(it) == want }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun selected(f: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = f(position)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
}
