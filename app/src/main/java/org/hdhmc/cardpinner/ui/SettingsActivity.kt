package org.hdhmc.cardpinner.ui

import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import org.hdhmc.cardpinner.BuildConfig
import org.hdhmc.cardpinner.CardPinnerApp
import org.hdhmc.cardpinner.R
import org.hdhmc.cardpinner.config.ModulePrefs
import org.hdhmc.cardpinner.feedback.FeedbackReport
import org.hdhmc.cardpinner.feedback.LogExporter
import io.github.libxposed.service.XposedService

/** Settings that change pinning behaviour, plus framework status and versions. */
class SettingsActivity : AppCompatActivity(), CardPinnerApp.ServiceStateListener {

    private lateinit var modulePrefs: ModulePrefs
    private lateinit var switchPerEntry: SwitchCompat
    private lateinit var switchSkipIsland: SwitchCompat
    private lateinit var switchStopTransit: SwitchCompat
    private lateinit var switchSyncEse: SwitchCompat
    private lateinit var switchVerboseLog: SwitchCompat
    private lateinit var btnExportLogs: Button
    private lateinit var tvExportStatus: TextView
    private var isBindingControls = false
    private var scopeRequestPending = false
    private var scopeRequestError: String? = null

    /** The user picks where the export goes first; the logs are collected once that is known. */
    private val exportTarget = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) exportLogs(uri)
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!ModulePrefs.isBookkeepingKey(key)) render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EdgeToEdge.setup(this)
        setContentView(R.layout.activity_settings)
        modulePrefs = ModulePrefs(this)
        switchPerEntry = findViewById(R.id.switchPerEntry)
        switchSkipIsland = findViewById(R.id.switchSkipIsland)
        switchStopTransit = findViewById(R.id.switchStopTransit)
        switchSyncEse = findViewById(R.id.switchSyncEse)
        switchVerboseLog = findViewById(R.id.switchVerboseLog)
        btnExportLogs = findViewById(R.id.btnExportLogs)
        tvExportStatus = findViewById(R.id.tvExportStatus)
        EdgeToEdge.applyInsets(
            root = findViewById(R.id.settingsRoot),
            header = findViewById(R.id.settingsHeader),
            scroll = findViewById<ScrollView>(R.id.settingsScroll),
            divider = findViewById(R.id.settingsDivider)
        )
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        switchPerEntry.setOnCheckedChangeListener { _, checked ->
            if (!isBindingControls) {
                modulePrefs.setPerEntryPins(checked)
                requestTileUpdate(this)
            }
        }
        switchSkipIsland.setOnCheckedChangeListener { _, checked ->
            if (!isBindingControls) modulePrefs.setSkipIslandForBankCard(checked)
        }
        switchStopTransit.setOnCheckedChangeListener { _, checked ->
            if (!isBindingControls) modulePrefs.setStopTransitForBankCard(checked)
        }
        switchSyncEse.setOnCheckedChangeListener { _, checked ->
            if (!isBindingControls) modulePrefs.setSyncEseForNonSecure(checked)
        }
        switchVerboseLog.setOnCheckedChangeListener { _, checked ->
            if (!isBindingControls) modulePrefs.setVerboseLogging(checked)
        }
        btnExportLogs.setOnClickListener {
            exportTarget.launch(FeedbackReport.fileName(System.currentTimeMillis()))
        }
        findViewById<Button>(R.id.btnRequestScope).setOnClickListener {
            if (scopeRequestPending) return@setOnClickListener
            scopeRequestPending = true
            scopeRequestError = null
            render()
            ScopeRequest.request(this) { error ->
                scopeRequestPending = false
                scopeRequestError = error
                render()
            }
        }
        render()
    }

    override fun onStart() {
        super.onStart()
        modulePrefs.registerChangeListener(prefsListener)
        CardPinnerApp.addServiceStateListener(this)
    }

    override fun onStop() {
        CardPinnerApp.removeServiceStateListener(this)
        modulePrefs.unregisterChangeListener(prefsListener)
        super.onStop()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread { if (!isDestroyed) render() }
    }

    private fun exportLogs(uri: Uri) {
        btnExportLogs.isEnabled = false
        showExportStatus(getString(R.string.export_logs_collecting))
        LogExporter.export(this, uri) { outcome ->
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                btnExportLogs.isEnabled = true
                showExportStatus(when {
                    !outcome.written -> getString(R.string.export_logs_failed)
                    outcome.running == 0 -> getString(R.string.export_logs_no_target)
                    outcome.answered < outcome.running -> getString(R.string.export_logs_partial, outcome.running - outcome.answered)
                    else -> getString(R.string.export_logs_done, outcome.answered)
                })
            }
        }
    }

    private fun showExportStatus(text: String) {
        tvExportStatus.text = text
        tvExportStatus.isVisible = true
    }

    private fun render() {
        val config = modulePrefs.getHookConfig()
        isBindingControls = true
        switchPerEntry.isChecked = config.perEntryPins
        switchSkipIsland.isChecked = config.skipIslandForBankCard
        switchStopTransit.isChecked = config.stopTransitForBankCard
        switchSyncEse.isChecked = config.syncEseForNonSecure
        switchVerboseLog.isChecked = config.verboseLogging
        isBindingControls = false

        val framework = findViewById<TextView>(R.id.tvFramework)
        val scope = findViewById<TextView>(R.id.tvScope)
        val running = findViewById<TextView>(R.id.tvRunningTargets)
        val requestButton = findViewById<Button>(R.id.btnRequestScope)
        when (val state = ModuleState.read()) {
            is ModuleState.Connected -> {
                framework.text = getString(R.string.settings_framework, state.framework, state.frameworkVersion, state.apiVersion)
                scope.setText(if (state.scoped) R.string.settings_scope_ok else R.string.settings_scope_missing)
                running.text = if (state.runningTargets.isEmpty()) getString(R.string.settings_running_none)
                else getString(R.string.settings_running, state.runningTargets.joinToString())
                scope.isVisible = true
                running.isVisible = true
                requestButton.isVisible = !state.scoped
            }
            is ModuleState.Error -> {
                framework.text = getString(R.string.status_error, state.message)
                scope.isVisible = false
                running.isVisible = false
                requestButton.isVisible = false
            }
            ModuleState.Inactive -> {
                framework.setText(R.string.settings_framework_missing)
                scope.isVisible = false
                running.isVisible = false
                requestButton.isVisible = false
            }
        }
        requestButton.isEnabled = !scopeRequestPending
        requestButton.setText(if (scopeRequestPending) R.string.scope_request_pending else R.string.request_scope)
        findViewById<TextView>(R.id.tvScopeError).apply {
            text = scopeRequestError
            isVisible = !scopeRequestError.isNullOrBlank()
        }

        findViewById<TextView>(R.id.tvModuleVersion).text =
            getString(R.string.settings_module_version, "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        findViewById<TextView>(R.id.tvTargetVersion).text = getString(
            R.string.settings_target_version, modulePrefs.getTargetVersionName().ifBlank { getString(R.string.unknown) }
        )
    }
}
