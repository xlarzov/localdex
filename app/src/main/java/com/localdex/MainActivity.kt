package com.localdex

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationManagerCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.localdex.scrcpy.ScrcpySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var statusProgress: View
    private lateinit var actionButton: Button
    private lateinit var refreshButton: Button
    private lateinit var langButton: Button
    private lateinit var configGroup: View
    private lateinit var resolutionField: AutoCompleteTextView
    private lateinit var resolutionLayout: com.google.android.material.textfield.TextInputLayout
    private lateinit var dpiField: AutoCompleteTextView
    private lateinit var dpiLayout: com.google.android.material.textfield.TextInputLayout
    private lateinit var rotationGroup: MaterialButtonToggleGroup
    private lateinit var codecGroup: MaterialButtonToggleGroup
    private lateinit var fpsField: AutoCompleteTextView
    private lateinit var audioLayout: com.google.android.material.textfield.TextInputLayout
    private lateinit var audioField: AutoCompleteTextView
    private lateinit var bitrateLayout: com.google.android.material.textfield.TextInputLayout
    private lateinit var bitrateField: AutoCompleteTextView
    private lateinit var remoteGroup: View
    private lateinit var remoteSwitch: MaterialSwitch
    private lateinit var remoteFields: View
    private lateinit var remoteHostField: EditText
    private lateinit var remoteAdbPortField: EditText
    private lateinit var modeGroup: MaterialButtonToggleGroup
    private lateinit var remotePairButton: Button
    private lateinit var startButton: Button
    private lateinit var viewerButton: Button
    private lateinit var stopButton: Button

    private var backdropAnimators: List<AnimatorSet> = emptyList()
    private var dotPulse: AnimatorSet? = null
    private var checkingStatus = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        statusProgress = findViewById(R.id.statusProgress)
        actionButton = findViewById(R.id.actionButton)
        refreshButton = findViewById(R.id.refreshButton)
        langButton = findViewById(R.id.langButton)
        configGroup = findViewById(R.id.configGroup)
        resolutionLayout = findViewById(R.id.resolutionLayout)
        resolutionField = findViewById(R.id.resolutionField)
        dpiLayout = findViewById(R.id.dpiLayout)
        dpiField = findViewById(R.id.dpiField)
        rotationGroup = findViewById(R.id.rotationGroup)
        codecGroup = findViewById(R.id.codecGroup)
        fpsField = findViewById(R.id.fpsField)
        audioLayout = findViewById(R.id.audioLayout)
        audioField = findViewById(R.id.audioField)
        bitrateLayout = findViewById(R.id.bitrateLayout)
        bitrateField = findViewById(R.id.bitrateField)
        remoteGroup = findViewById(R.id.remoteGroup)
        remoteSwitch = findViewById(R.id.remoteSwitch)
        remoteFields = findViewById(R.id.remoteFields)
        remoteHostField = findViewById(R.id.remoteHostField)
        remoteAdbPortField = findViewById(R.id.remoteAdbPortField)
        modeGroup = findViewById(R.id.modeGroup)
        remotePairButton = findViewById(R.id.remotePairButton)
        startButton = findViewById(R.id.startButton)
        viewerButton = findViewById(R.id.viewerButton)
        stopButton = findViewById(R.id.stopButton)

        setupLangToggle()
        setupSettings()
        setupRemote()
        animateBackdrop()
        if (savedInstanceState != null) {
            // Recreation (locale switch / theme change): fade the new content in
            // instead of popping it in.
            val root = findViewById<View>(R.id.rootView)
            root.alpha = 0f
            root.animate().alpha(1f).setDuration(220L).start()
        }

        refreshButton.setOnClickListener { checkStatus(forceCheck = true) }
        startButton.setOnClickListener { startDex() }
        viewerButton.setOnClickListener {
            startActivity(Intent(this, ViewerActivity::class.java))
        }
        stopButton.setOnClickListener { stopDex() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        // Last chance to persist typed/picked dropdown values: during a locale switch
        // the activity is recreated and view state is restored from Prefs.
        persistDropdownSettings()
    }

    override fun onResume() {
        super.onResume()
        val fromPairing = intent?.getBooleanExtra(EXTRA_FROM_PAIRING, false) == true
        if (fromPairing) {
            intent.removeExtra(EXTRA_FROM_PAIRING)
        }
        checkStatus(forceCheck = fromPairing)
    }

    override fun onDestroy() {
        super.onDestroy()
        backdropAnimators.forEach { it.cancel() }
        dotPulse?.cancel()
    }

    /** The button always shows the language it will switch TO. */
    private fun currentLanguage(): String {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        val locale = if (!appLocales.isEmpty) appLocales[0]!! else resources.configuration.locales[0]
        return locale.language
    }

    private fun setupLangToggle() {
        langButton.setOnClickListener {
            val target = if (currentLanguage() == "ru") "en" else "ru"
            // Cross-fade: fade this screen out, then the recreated one fades in
            // (see onCreate) — no harsh black swap.
            langButton.isEnabled = false
            window.decorView.animate().alpha(0f).setDuration(140L).withEndAction {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(target))
            }.start()
        }
    }

    // -- Backdrop / status visuals ----------------------------------------------------

    /** Slow Kabosu-style drift for the floating backdrop shapes. */
    private fun animateBackdrop() {
        val shape1 = findViewById<View>(R.id.backdropShape1) ?: return
        val shape2 = findViewById<View>(R.id.backdropShape2) ?: return
        val shape3 = findViewById<View>(R.id.backdropShape3) ?: return

        fun drift(view: View, dx: Float, dy: Float, durationMs: Long): AnimatorSet {
            val animX = ObjectAnimator.ofFloat(view, View.TRANSLATION_X, 0f, dx).apply {
                duration = durationMs
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            val animY = ObjectAnimator.ofFloat(view, View.TRANSLATION_Y, 0f, dy).apply {
                duration = durationMs
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            return AnimatorSet().apply {
                playTogether(animX, animY)
                start()
            }
        }

        backdropAnimators = listOf(
            drift(shape1, -140f, 120f, 42_000),
            drift(shape2, 160f, -120f, 56_000),
            drift(shape3, -100f, -140f, 48_000),
        )
    }

    private enum class DotState { NEUTRAL, ACTIVE, ERROR }

    private fun setDotState(state: DotState) {
        val color = when (state) {
            DotState.NEUTRAL -> getColor(R.color.outline)
            DotState.ACTIVE -> getColor(R.color.primary)
            DotState.ERROR -> getColor(R.color.error)
        }
        statusDot.background?.mutate()?.setTint(color)

        dotPulse?.cancel()
        dotPulse = null
        if (state == DotState.ACTIVE) {
            // Keep the dot circular: scale both axes together (live pulse).
            val animX = ObjectAnimator.ofFloat(statusDot, View.SCALE_X, 1f, 0.8f).apply {
                duration = 1900
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
            }
            val animY = ObjectAnimator.ofFloat(statusDot, View.SCALE_Y, 1f, 0.8f).apply {
                duration = 1900
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
            }
            dotPulse = AnimatorSet().apply {
                playTogether(animX, animY)
                start()
            }
        } else {
            statusDot.scaleX = 1f
            statusDot.scaleY = 1f
        }
    }

    private fun setBusy(busy: Boolean) {
        statusProgress.isVisible = busy
        refreshButton.isEnabled = !busy
        actionButton.isEnabled = !busy
    }

    // -- Settings ---------------------------------------------------------------------

    private fun setupSettings() {
        val autoText = getString(R.string.auto_value)
        val noLimitText = getString(R.string.no_limit_value)
        // Legacy saves may hold any spelling of "auto" (Latin, localized, Cyrillic):
        // always show the canonical localized label.
        fun displayValue(stored: String): String {
            val isAuto = stored.equals(Prefs.AUTO, true) || stored.equals("авто", true) ||
                stored.equals(autoText, true)
            if (isAuto) return autoText
            return stored
        }
        bindDropdown(resolutionField, listOf(autoText) + RESOLUTION_PRESETS,
            displayValue(Prefs.getResolution(this)))
        bindDropdown(dpiField, listOf(autoText) + DPI_PRESETS,
            displayValue(Prefs.getDpi(this)))

        // FPS presets are the popular refresh rates; the field stays editable for
        // custom values.
        bindDropdown(fpsField, listOf(autoText, noLimitText) + FPS_PRESETS,
            Prefs.getMaxFps(this).let {
                when {
                    it > 0 -> it.toString()
                    it == Prefs.FPS_NO_LIMIT -> noLimitText
                    else -> autoText
                }
            })

        // Audio output: stay on the phone (as before) or stream to the viewer.
        val audioPhoneText = getString(R.string.audio_phone)
        val audioStreamText = getString(R.string.audio_stream)
        bindDropdown(audioField, listOf(audioPhoneText, audioStreamText),
            if (Prefs.getAudioOutput(this) == Prefs.AUDIO_STREAM) audioStreamText else audioPhoneText)

        // Bitrate: "Auto" = smart cap, "No limit" = uncapped; presets in Mbps, the
        // field stays editable for custom values.
        bindDropdown(bitrateField, listOf(autoText, noLimitText) + BITRATE_PRESETS,
            Prefs.getVideoBitrate(this).let {
                when {
                    it > 0 -> (it / 1_000_000).toString()
                    it == Prefs.BITRATE_NO_LIMIT -> noLimitText
                    else -> autoText
                }
            })

        // Input errors disappear as soon as the user edits the field again.
        resolutionField.addTextChangedListener(errorClearer(resolutionLayout))
        dpiField.addTextChangedListener(errorClearer(dpiLayout))
        bitrateField.addTextChangedListener(errorClearer(bitrateLayout))

        // Dropdown fields persist on every text change AND in onPause(): activity
        // recreation (locale switch) must never discard an unconfirmed selection.
        listOf(resolutionField, dpiField, fpsField, bitrateField, audioField).forEach { field ->
            field.addTextChangedListener(autoSaver)
        }

        rotationGroup.check(
            when (Prefs.getRotation(this)) {
                Prefs.ROTATION_PORTRAIT -> R.id.btnRotationPortrait
                Prefs.ROTATION_LANDSCAPE -> R.id.btnRotationLandscape
                else -> R.id.btnRotationAuto
            }
        )
        rotationGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            Prefs.setRotation(
                this,
                when (checkedId) {
                    R.id.btnRotationPortrait -> Prefs.ROTATION_PORTRAIT
                    R.id.btnRotationLandscape -> Prefs.ROTATION_LANDSCAPE
                    else -> Prefs.ROTATION_AUTO
                }
            )
        }

        codecGroup.check(
            when (Prefs.getVideoCodec(this)) {
                "h264" -> R.id.btnCodecH264
                "h265" -> R.id.btnCodecH265
                "av1" -> R.id.btnCodecAV1
                else -> R.id.btnCodecAuto
            }
        )
        codecGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            Prefs.setVideoCodec(
                this,
                when (checkedId) {
                    R.id.btnCodecH264 -> "h264"
                    R.id.btnCodecH265 -> "h265"
                    R.id.btnCodecAV1 -> "av1"
                    else -> Prefs.CODEC_AUTO
                }
            )
        }
    }

    /**
     * Dropdown that never filters: typing a custom value keeps the full preset list
     * visible (the default AutoCompleteTextView behaves like search and hides
     * everything that does not match).
     */
    private class NoFilterArrayAdapter(
        context: android.content.Context,
        resource: Int,
        items: List<String>
    ) : ArrayAdapter<String>(context, resource, items) {

        private val fullList = items.toList()

        override fun getFilter(): android.widget.Filter {
            return object : android.widget.Filter() {
                override fun performFiltering(constraint: CharSequence?): FilterResults {
                    return FilterResults().apply {
                        values = fullList
                        count = fullList.size
                    }
                }

                override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                    notifyDataSetChanged()
                }
            }
        }
    }

    private fun bindDropdown(field: AutoCompleteTextView, presets: List<String>, current: String) {
        // The field stays editable: presets are suggestions, any custom value works,
        // and the list always shows every preset (no search-style filtering).
        field.setText(current, false)
        field.setAdapter(
            NoFilterArrayAdapter(this, android.R.layout.simple_list_item_1, presets)
        )
    }

    private fun errorClearer(layout: com.google.android.material.textfield.TextInputLayout):
        android.text.TextWatcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                layout.error = null
            }
        }

    /** Saves dropdown fields as soon as their text becomes a valid setting. */
    private val autoSaver = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) {
            persistDropdownSettings()
        }
    }

    // -- Connection flow --------------------------------------------------------------

    private fun checkStatus(forceCheck: Boolean = false) {
        if (ScrcpySession.current != null) {
            showRunningState()
            return
        }
        if (checkingStatus) return
        checkingStatus = true
        setBusy(true)
        setDotState(DotState.NEUTRAL)

        lifecycleScope.launch {
            try {
                val status = withContext(Dispatchers.IO) {
                    Adb.getConnectionStatus(this@MainActivity, forceCheck)
                }

                when (status) {
                    Adb.ConnectionStatus.CONNECTED -> {
                        setDotState(DotState.ACTIVE)
                        showConnectedState()
                        stopService(Intent(this@MainActivity, PairingInputService::class.java))
                        Prefs.setHasPairedBefore(this@MainActivity)
                        acquireWirelessDebuggingPermission()
                    }
                    else -> {
                        setDotState(DotState.NEUTRAL)
                        // Holding WRITE_SECURE_SETTINGS lets us switch wireless debugging
                        // back on ourselves (it turns off on reboot / network change).
                        var handled = false
                        if (!Prefs.isRemoteEnabled(this@MainActivity) &&
                            Prefs.hasPairedBefore(this@MainActivity) &&
                            !WirelessDebugging.isEnabled(this@MainActivity) &&
                            WirelessDebugging.canToggle(this@MainActivity)
                        ) {
                            statusText.text = getString(R.string.turning_wireless_on)
                            val enabled = WirelessDebugging.enable(this@MainActivity)
                            if (enabled) {
                                handled = true
                                checkStatus(forceCheck = true)
                            }
                        }
                        if (!handled) {
                            showRemoteOrLocalSetup()
                        }
                    }
                }
            } finally {
                checkingStatus = false
                setBusy(false)
            }
        }
    }

    private fun acquireWirelessDebuggingPermission() {
        if (permissionGrantAttempted || WirelessDebugging.canToggle(this)) return
        permissionGrantAttempted = true
        lifecycleScope.launch {
            WirelessDebugging.tryAcquireTogglePermission(this@MainActivity)
        }
    }

    private fun showRunningState() {
        val session = ScrcpySession.current ?: return
        val displayId = session.displayId
        statusText.text = if (displayId >= 0) {
            getString(R.string.running_on_display, displayId)
        } else {
            getString(R.string.session_starting)
        }
        setDotState(DotState.ACTIVE)
        actionButton.visibility = View.GONE
        refreshButton.visibility = View.GONE
        configGroup.visibility = View.GONE
        remoteGroup.visibility = View.GONE
        startButton.visibility = View.GONE
        viewerButton.visibility = View.VISIBLE
        stopButton.visibility = View.VISIBLE
        stopButton.isEnabled = true

        // The display id arrives from the server log moments after start: react to the
        // session state flow instead of polling with postDelayed.
        if (displayId < 0) {
            lifecycleScope.launch {
                val running = session.state.first {
                    it is ScrcpySession.State.Running && it.displayId >= 0 ||
                        it is ScrcpySession.State.Stopped
                }
                if (running is ScrcpySession.State.Running && running.displayId >= 0 &&
                    ScrcpySession.current === session
                ) {
                    statusText.text = getString(R.string.running_on_display, running.displayId)
                }
            }
        }
    }

    private fun showConnectedState() {
        statusText.text = getString(R.string.adb_connected)
        actionButton.visibility = View.GONE
        refreshButton.visibility = View.VISIBLE
        // Connected: keep the refresh action quiet.
        refreshButton.alpha = 0.75f
        configGroup.visibility = View.VISIBLE
        remoteGroup.visibility = View.VISIBLE
        startButton.visibility = View.VISIBLE
        viewerButton.visibility = View.GONE
        stopButton.visibility = View.GONE
    }

    /**
     * When a remote device is selected the local-device checklist (developer options,
     * local pairing) does not apply; the user pairs with the remote device instead.
     */
    private fun showRemoteOrLocalSetup() {
        if (Prefs.isRemoteEnabled(this)) {
            statusText.text = getString(R.string.remote_setup_hint)
            actionButton.text = getString(R.string.remote_pair)
            actionButton.setOnClickListener { showRemotePairingDialog() }
            actionButton.visibility = View.VISIBLE
            refreshButton.visibility = View.VISIBLE
            // Not connected: make the refresh action slightly more prominent.
            refreshButton.alpha = 1f
            configGroup.visibility = View.VISIBLE
            remoteGroup.visibility = View.VISIBLE
            startButton.visibility = View.VISIBLE
            viewerButton.visibility = View.GONE
            stopButton.visibility = View.GONE
        } else {
            showSetupChecklist()
        }
    }

    private fun showSetupChecklist() {
        val devModeEnabled = isDeveloperOptionsEnabled()
        val notificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()

        val step1 = if (devModeEnabled) "✅" else "⬜"
        val step2 = if (notificationsEnabled) "✅" else "⬜"
        val step3 = if (devModeEnabled && notificationsEnabled) "⬜" else "⚪"

        statusText.text = buildString {
            append(getString(R.string.setup_progress))
            append("$step1 ${getString(R.string.step1_title)}\n")
            if (!devModeEnabled) {
                append("${getString(R.string.step1_hint1)}\n")
                append("${getString(R.string.step1_hint2)}\n\n")
            } else {
                append("${getString(R.string.step_complete)}\n\n")
            }
            append("$step2 ${getString(R.string.step2_title)}\n")
            if (!notificationsEnabled) {
                append("${getString(R.string.step2_hint)}\n\n")
            } else {
                append("${getString(R.string.step_complete)}\n\n")
            }
            append("$step3 ${getString(R.string.step3_title)}\n")
            if (devModeEnabled && notificationsEnabled) {
                append("${getString(R.string.step3_hint1)}\n")
                append("${getString(R.string.step3_hint2)}\n")
                append("${getString(R.string.step3_hint3)}\n")
            } else {
                append(getString(R.string.step_previous_first))
            }
        }

        when {
            !devModeEnabled -> {
                actionButton.text = getString(R.string.open_settings)
                actionButton.setOnClickListener {
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    } catch (e: Exception) {
                        Toast.makeText(this, getString(R.string.open_settings_manually), Toast.LENGTH_SHORT).show()
                    }
                }
            }
            !notificationsEnabled -> {
                actionButton.text = getString(R.string.enable_notifications)
                actionButton.setOnClickListener {
                    startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    )
                }
            }
            else -> {
                actionButton.text = getString(R.string.start_pairing)
                actionButton.setOnClickListener { startPairing() }
            }
        }

        actionButton.visibility = View.VISIBLE
        refreshButton.visibility = View.VISIBLE
        // Not connected: make the refresh action slightly more prominent.
        refreshButton.alpha = 1f
        configGroup.visibility = View.GONE
        remoteGroup.visibility = View.VISIBLE
        startButton.visibility = View.GONE
        viewerButton.visibility = View.GONE
        stopButton.visibility = View.GONE
    }

    private fun startPairing() {
        startService(Intent(this, PairingInputService::class.java))
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (ex: Exception) {
                Toast.makeText(
                    this,
                    getString(R.string.open_dev_options_manually),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setupRemote() {
        remoteSwitch.isChecked = Prefs.isRemoteEnabled(this)
        remoteFields.isVisible = remoteSwitch.isChecked
        remoteSwitch.setOnCheckedChangeListener { _, checked ->
            Prefs.setRemoteEnabled(this, checked)
            remoteFields.isVisible = checked
        }

        remoteHostField.setText(Prefs.getRemoteHost(this))
        val savedPort = Prefs.getRemoteAdbPort(this)
        if (savedPort > 0) remoteAdbPortField.setText(savedPort.toString())

        modeGroup.check(
            if (Prefs.getSessionMode(this) == Prefs.MODE_MIRROR) R.id.btnModeMirror
            else R.id.btnModeDex
        )
        modeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            Prefs.setSessionMode(
                this,
                if (checkedId == R.id.btnModeMirror) Prefs.MODE_MIRROR else Prefs.MODE_DEX
            )
        }

        remotePairButton.setOnClickListener { showRemotePairingDialog() }
    }

    /**
     * Remote pairing is fully manual: the other device shows its own IP:pairing-port
     * in the pairing dialog, and the 6-digit code goes with it. The (separate) ADB
     * connect port is entered in the remote card before starting a session.
     */
    private fun showRemotePairingDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val addressInput = EditText(this).apply {
            hint = getString(R.string.remote_pair_address_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val codeInput = EditText(this).apply {
            hint = getString(R.string.remote_pair_code_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(6))
        }
        container.addView(addressInput)
        container.addView(codeInput)

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.remote_pair_title))
            .setView(container)
            .setPositiveButton(getString(R.string.remote_pair_button)) { _, _ ->
                val text = addressInput.text.toString().trim()
                val sep = text.lastIndexOf(':')
                val host = if (sep > 0) text.substring(0, sep).trim() else ""
                val port = if (sep > 0 && sep + 1 < text.length) {
                    text.substring(sep + 1).trim().toIntOrNull() ?: 0
                } else 0
                if (host.isEmpty() || port !in 1..65535) {
                    Toast.makeText(this, getString(R.string.remote_bad_address), Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                setBusy(true)
                setDotState(DotState.NEUTRAL)
                statusText.text = getString(R.string.remote_pairing, host)
                lifecycleScope.launch {
                    try {
                        Adb.pair(this@MainActivity, host, codeInput.text.toString(), port)
                            .onSuccess { setDotState(DotState.ACTIVE) }
                            .onFailure { e ->
                                setDotState(DotState.ERROR)
                                Toast.makeText(this@MainActivity, e.message ?: "", Toast.LENGTH_LONG).show()
                            }
                    } finally {
                        setBusy(false)
                        checkStatus(forceCheck = true)
                    }
                }
            }
            .setNegativeButton(getString(R.string.pair_cancel), null)
            .show()
    }

    private fun stopDex() {
        stopButton.isEnabled = false
        statusText.text = getString(R.string.status_stopping)
        setDotState(DotState.NEUTRAL)
        DexService.stop(this)
        lifecycleScope.launch {
            // Wait for the session to actually tear down instead of a blind delay.
            var waited = 0
            while (ScrcpySession.current != null && waited < 3000) {
                delay(150)
                waited += 150
            }
            checkStatus(forceCheck = true)
        }
    }

    /**
     * Validates and persists the editable dropdown fields. "Auto" is recognized in
     * every spelling (Latin, localized, Cyrillic). Returns false on invalid input;
     * with [showErrors] the failures are reported to the user.
     */
    private fun persistDropdownSettings(showErrors: Boolean = false): Boolean {
        val autoText = getString(R.string.auto_value)
        val noLimitText = getString(R.string.no_limit_value)
        fun looksAuto(value: String) =
            value.isEmpty() || value.equals("auto", true) ||
                value.equals("авто", true) || value.equals(autoText, true)
        fun looksNoLimit(value: String) =
            value.equals(noLimitText, true) || value.equals("no limit", true) ||
                value.equals("без ограничения", true)

        val resolution = resolutionField.text.toString().trim().lowercase()
        val dpi = dpiField.text.toString().trim().lowercase()
        val fpsText = fpsField.text.toString().trim()
        val bitrateText = bitrateField.text.toString().trim()
        val audioText = audioField.text.toString().trim()

        var valid = true
        if (!looksAuto(resolution) && !Regex("\\d{3,4}x\\d{3,4}").matches(resolution)) {
            if (showErrors) resolutionLayout.error = getString(R.string.bad_resolution)
            valid = false
        }
        val dpiValue = dpi.toIntOrNull()
        if (!looksAuto(dpi) && (dpiValue == null || dpiValue !in 90..640)) {
            if (showErrors) dpiLayout.error = getString(R.string.bad_dpi)
            valid = false
        }
        val fpsValue = fpsText.toIntOrNull()
        val fpsValid = fpsText.isEmpty() || looksAuto(fpsText) || looksNoLimit(fpsText) ||
            (fpsValue != null && fpsValue in 1..240)
        if (!fpsValid) {
            if (showErrors) Toast.makeText(this, getString(R.string.bad_fps), Toast.LENGTH_LONG).show()
            valid = false
        }
        var bitrateMbps: Int? = null
        if (!looksAuto(bitrateText) && !looksNoLimit(bitrateText)) {
            bitrateMbps = bitrateText.toIntOrNull()
            if (bitrateMbps == null || bitrateMbps !in 1..1000) {
                if (showErrors) bitrateLayout.error = getString(R.string.bad_bitrate)
                valid = false
            }
        }
        if (!valid) return false

        resolutionLayout.error = null
        dpiLayout.error = null
        bitrateLayout.error = null
        Prefs.setResolution(this, if (looksAuto(resolution)) Prefs.AUTO else resolution)
        Prefs.setDpi(this, if (looksAuto(dpi)) Prefs.AUTO else dpiValue.toString())
        Prefs.setMaxFps(
            this,
            when {
                looksAuto(fpsText) -> Prefs.FPS_AUTO
                looksNoLimit(fpsText) -> Prefs.FPS_NO_LIMIT
                fpsValue != null && fpsValue in 1..240 -> fpsValue
                else -> Prefs.FPS_AUTO
            }
        )
        Prefs.setVideoBitrate(
            this,
            when {
                looksAuto(bitrateText) -> Prefs.BITRATE_AUTO
                looksNoLimit(bitrateText) -> Prefs.BITRATE_NO_LIMIT
                bitrateMbps != null && bitrateMbps in 1..1000 -> bitrateMbps * 1_000_000
                else -> Prefs.BITRATE_AUTO
            }
        )
        val audioStreamLabel = getString(R.string.audio_stream)
        Prefs.setAudioOutput(
            this,
            if (audioText.equals(audioStreamLabel, true) || audioText.equals("stream", true) ||
                audioText.equals("стрим", true)
            ) Prefs.AUDIO_STREAM else Prefs.AUDIO_PHONE
        )
        return true
    }

    private fun startDex() {
        if (!persistDropdownSettings(showErrors = true)) return

        if (remoteSwitch.isChecked) {
            val host = remoteHostField.text.toString().trim()
            val port = remoteAdbPortField.text.toString().trim().toIntOrNull() ?: 0
            if (host.isEmpty() || port !in 1..65535) {
                Toast.makeText(this, getString(R.string.remote_bad_address), Toast.LENGTH_LONG).show()
                return
            }
            Prefs.setRemoteHost(this, host)
            Prefs.setRemoteAdbPort(this, port)
        }

        DexService.start(this)
        startActivity(Intent(this, ViewerActivity::class.java))
    }

    private fun isDeveloperOptionsEnabled(): Boolean {
        return try {
            Settings.Global.getInt(
                contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0
            ) == 1
        } catch (e: Exception) {
            true
        }
    }

    companion object {
        /** Set by [PairingInputService] when it brings the app forward after pairing. */
        const val EXTRA_FROM_PAIRING = "com.localdex.FROM_PAIRING"

        // Only try the self-grant once per session.
        private var permissionGrantAttempted = false

        private val RESOLUTION_PRESETS = listOf(
            "1920x1440", "1920x1080", "2560x1440", "1600x900", "1280x720", "2316x1080"
        )

        private val DPI_PRESETS = listOf("120", "160", "200", "240", "280", "320", "420")

        private val FPS_PRESETS = listOf("30", "60", "90", "120", "144", "165", "185", "240")

        private val BITRATE_PRESETS = listOf("5", "10", "15", "20", "25", "30", "40", "50", "60", "80", "100")
    }
}
