package org.hdhmc.cardpinner.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import org.hdhmc.cardpinner.CardPinnerApp
import org.hdhmc.cardpinner.R
import org.hdhmc.cardpinner.art.CardArtLoader
import org.hdhmc.cardpinner.config.CardAliases
import org.hdhmc.cardpinner.config.CardLayout
import org.hdhmc.cardpinner.config.EseSyncStatus
import org.hdhmc.cardpinner.config.HookConfig
import org.hdhmc.cardpinner.config.ModuleConfig
import org.hdhmc.cardpinner.config.ModulePrefs
import org.hdhmc.cardpinner.config.ScenarioPin
import org.hdhmc.cardpinner.config.TransitStandbyNotice
import org.hdhmc.cardpinner.config.TransitStandbyStatus
import org.hdhmc.cardpinner.config.TriggerScenario
import org.hdhmc.cardpinner.ipc.CardSyncProvider
import org.hdhmc.cardpinner.model.CardItem
import org.hdhmc.cardpinner.shortcut.CardShortcuts
import io.github.libxposed.service.XposedService
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), CardPinnerApp.ServiceStateListener {

    private lateinit var modulePrefs: ModulePrefs
    private lateinit var artLoader: CardArtLoader
    private lateinit var statusChip: View
    private lateinit var statusDot: View
    private lateinit var tvModuleStatus: TextView
    private lateinit var switchEnabled: SwitchCompat
    private lateinit var heroUnified: View
    private lateinit var heroFace: CardFaceView
    private lateinit var tvHeroTitle: TextView
    private lateinit var tvHeroCaption: TextView
    private lateinit var heroEntries: LinearLayout
    private lateinit var tvEseStatus: TextView
    private lateinit var tvSyncSummary: TextView
    private lateinit var btnToggleLayout: ImageButton
    private lateinit var scenarioSelector: RadioGroup
    private lateinit var containerCards: LinearLayout

    private val mainHandler = Handler(Looper.getMainLooper())
    private var selectedScenario = TriggerScenario.RF_ON
    private var isBindingControls = false
    private var onboardingSkipped = false
    private var needsScope = false
    private var scopeRequestPending = false
    private var scopeRequestError: String? = null
    /** Changes every render, so face loads started by an older render are dropped. */
    private var renderGeneration = 0

    private val renderRunnable = Runnable { if (!isDestroyed) renderState() }

    // Re-renders after any config change, including eSE results written by CardSyncProvider.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (ModulePrefs.isBookkeepingKey(key)) return@OnSharedPreferenceChangeListener
        scheduleRender()
    }

    private val cardsUpdatedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ModuleConfig.ACTION_CARDS_UPDATED) return
            scheduleRender()
            val kind = intent.getStringExtra(CardSyncProvider.EXTRA_UPDATE_KIND)
            if (kind == CardSyncProvider.UPDATE_CARDS && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                Toast.makeText(this@MainActivity, R.string.toast_cards_synced, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EdgeToEdge.setup(this)
        setContentView(R.layout.activity_main)
        modulePrefs = ModulePrefs(this)
        // Settings that stop transit standby without a check ID get one, so tsmclient reports on them.
        modulePrefs.ensureTransitCheck()
        artLoader = CardArtLoader(this)
        onboardingSkipped = savedInstanceState?.getBoolean(STATE_ONBOARDING_SKIPPED) ?: false
        selectedScenario = TriggerScenario.entries.firstOrNull {
            it.key == savedInstanceState?.getString(STATE_SCENARIO)
        } ?: TriggerScenario.RF_ON

        bindViews()
        setupInsets()
        scenarioSelector.check(scenarioButtonId(selectedScenario))
        setupListeners()
        ContextCompat.registerReceiver(
            this, cardsUpdatedReceiver, IntentFilter(ModuleConfig.ACTION_CARDS_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        renderState()
    }

    override fun onStart() {
        super.onStart()
        modulePrefs.registerChangeListener(prefsListener)
        CardPinnerApp.addServiceStateListener(this)
    }

    override fun onResume() {
        super.onResume()
        renderState()
        // In the foreground shortcut updates are not rate limited, so missed updates catch up here.
        CardShortcuts.requestRefresh(this)
    }

    override fun onStop() {
        CardPinnerApp.removeServiceStateListener(this)
        modulePrefs.unregisterChangeListener(prefsListener)
        mainHandler.removeCallbacks(renderRunnable)
        super.onStop()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(cardsUpdatedReceiver)
        } catch (_: IllegalArgumentException) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        artLoader.close()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SCENARIO, selectedScenario.key)
        outState.putBoolean(STATE_ONBOARDING_SKIPPED, onboardingSkipped)
        super.onSaveInstanceState(outState)
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            if (service == null) scopeRequestPending = false
            renderState()
        }
    }

    private fun scheduleRender() {
        mainHandler.removeCallbacks(renderRunnable)
        mainHandler.post(renderRunnable)
    }

    private fun bindViews() {
        statusChip = findViewById(R.id.statusChip)
        statusDot = findViewById(R.id.statusDot)
        tvModuleStatus = findViewById(R.id.tvModuleStatus)
        switchEnabled = findViewById(R.id.switchEnabled)
        heroUnified = findViewById(R.id.heroUnified)
        heroFace = findViewById(R.id.heroFace)
        tvHeroTitle = findViewById(R.id.tvHeroTitle)
        tvHeroCaption = findViewById(R.id.tvHeroCaption)
        heroEntries = findViewById(R.id.heroEntries)
        tvEseStatus = findViewById(R.id.tvEseStatus)
        tvSyncSummary = findViewById(R.id.tvSyncSummary)
        btnToggleLayout = findViewById(R.id.btnToggleLayout)
        scenarioSelector = findViewById(R.id.scenarioSelector)
        containerCards = findViewById(R.id.containerCards)
    }

    private fun setupInsets() {
        val onboarding = findViewById<View>(R.id.layoutOnboarding)
        val onboardingHeader = findViewById<View>(R.id.layoutOnboardingHeader)
        val onboardingScroll = findViewById<View>(R.id.onboardingScrollView)
        val onboardingPadding = intArrayOf(onboarding.paddingLeft, onboarding.paddingRight)
        val onboardingHeaderTop = onboardingHeader.paddingTop
        val onboardingBottom = onboardingScroll.paddingBottom
        EdgeToEdge.applyInsets(
            root = findViewById(R.id.layoutRoot),
            header = findViewById(R.id.layoutMainHeader),
            scroll = findViewById<ScrollView>(R.id.mainScrollView),
            divider = findViewById(R.id.headerDivider)
        ) { insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            onboarding.setPadding(onboardingPadding[0] + safe.left, onboarding.paddingTop,
                onboardingPadding[1] + safe.right, onboarding.paddingBottom)
            onboardingHeader.setPadding(onboardingHeader.paddingLeft, onboardingHeaderTop + bars.top,
                onboardingHeader.paddingRight, onboardingHeader.paddingBottom)
            onboardingScroll.setPadding(onboardingScroll.paddingLeft, onboardingScroll.paddingTop,
                onboardingScroll.paddingRight, onboardingBottom + bars.bottom)
        }
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.btnRefreshCards).setOnClickListener {
            // A running tsmclient reacts to the new request ID through RemotePreferences.
            modulePrefs.requestCardSync()
            Toast.makeText(this, R.string.toast_sync_requested, Toast.LENGTH_SHORT).show()
        }
        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener { openSettings() }
        findViewById<Button>(R.id.btnOpenSwipePage).setOnClickListener { openSwipePage() }
        statusChip.setOnClickListener {
            if (needsScope) requestTargetScope() else openSettings()
        }
        switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingControls) return@setOnCheckedChangeListener
            modulePrefs.setEnabled(isChecked)
            requestTileUpdate(this)
        }
        btnToggleLayout.setOnClickListener {
            val next = if (modulePrefs.getCardLayout() == CardLayout.GRID) CardLayout.LIST else CardLayout.GRID
            modulePrefs.setCardLayout(next)
        }
        scenarioSelector.setOnCheckedChangeListener { _, checkedId ->
            selectedScenario = when (checkedId) {
                R.id.scenarioDoubleClick -> TriggerScenario.DOUBLE_CLICK
                R.id.scenarioOther -> TriggerScenario.OTHER
                else -> TriggerScenario.RF_ON
            }
            scheduleRender()
        }
        findViewById<Button>(R.id.btnOnboardingRequestScope).setOnClickListener { requestTargetScope() }
        findViewById<Button>(R.id.btnOnboardingSkip).setOnClickListener {
            onboardingSkipped = true
            renderState()
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun requestTargetScope() {
        if (scopeRequestPending || CardPinnerApp.service == null) return
        scopeRequestPending = true
        scopeRequestError = null
        onboardingSkipped = false
        renderState()
        ScopeRequest.request(this) { error ->
            scopeRequestPending = false
            scopeRequestError = error
            // Read service.scope again; approval alone is not the source of truth.
            renderState()
        }
    }

    private fun renderState() {
        val state = ModuleState.read()
        renderServiceState(state)
        // One snapshot per render keeps every section consistent.
        val config = modulePrefs.getHookConfig()
        val cards = modulePrefs.getSyncedCards().sortedBy { it.categoryRank() }
        val aliases = modulePrefs.getCardAliases()
        artLoader.refreshIndex()
        renderGeneration++
        isBindingControls = true
        switchEnabled.isChecked = config.enabled
        isBindingControls = false
        renderHero(config, cards, aliases, moduleActive = state is ModuleState.Connected && state.scoped)
        renderPicker(config, cards, aliases)
    }

    private fun renderServiceState(state: ModuleState) {
        needsScope = state is ModuleState.Connected && !state.scoped
        val (statusText, fg, bg) = when (state) {
            is ModuleState.Connected ->
                if (state.scoped) Triple(getString(R.string.status_active), R.color.status_active_fg, R.color.status_active_bg)
                else Triple(getString(R.string.status_needs_scope), R.color.status_warn_fg, R.color.status_warn_bg)
            is ModuleState.Error ->
                Triple(getString(R.string.status_error, state.message), R.color.status_inactive_fg, R.color.status_inactive_bg)
            ModuleState.Inactive ->
                Triple(getString(R.string.status_inactive), R.color.status_inactive_fg, R.color.status_inactive_bg)
        }
        val fgColor = ContextCompat.getColor(this, fg)
        tvModuleStatus.text = if (scopeRequestPending) getString(R.string.scope_request_pending) else statusText
        tvModuleStatus.setTextColor(fgColor)
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fgColor)
        }
        statusChip.background = RippleDrawable(
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ripple)),
            GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(ContextCompat.getColor(this@MainActivity, bg))
            },
            null
        )

        val showOnboarding = needsScope && !onboardingSkipped
        findViewById<View>(R.id.layoutOnboarding).isVisible = showOnboarding
        findViewById<View>(R.id.layoutMainContent).isVisible = !showOnboarding
        findViewById<Button>(R.id.btnOnboardingRequestScope).apply {
            isEnabled = needsScope && !scopeRequestPending
            setText(if (scopeRequestPending) R.string.scope_request_pending else R.string.request_scope)
        }
        findViewById<TextView>(R.id.tvOnboardingError).apply {
            text = scopeRequestError
            isVisible = !scopeRequestError.isNullOrBlank()
        }
    }

    /** A synced card for [pin], or a stand-in built from the pin when the card is not synced. */
    private fun cardFor(pin: ScenarioPin, cards: List<CardItem>): Pair<CardItem, Boolean>? {
        if (!pin.hasCard()) return null
        cards.firstOrNull { ModuleConfig.pinMatches(pin, it) }?.let { return it to true }
        val standIn = CardItem(
            aid = pin.cardAid, cardId = pin.cardId, cardName = pin.cardName, cardSubName = "", cardType = "",
            cardGroupId = pin.cardGroupId, isBankCard = false, isTransCard = false, isMiFareCard = false,
            isSecure = pin.isSecure, bankName = "", panLastDigits = ""
        )
        return standIn to false
    }

    private fun renderHero(config: HookConfig, cards: List<CardItem>, aliases: CardAliases, moduleActive: Boolean) {
        heroUnified.isVisible = !config.perEntryPins
        heroEntries.isVisible = config.perEntryPins
        val activeAlpha = if (config.enabled) 1f else 0.5f
        if (!config.perEntryPins) {
            val pinned = cardFor(config.unifiedPin, cards)
            if (pinned == null) {
                heroFace.showEmpty()
                tvHeroTitle.setText(R.string.hero_no_card_title)
            } else {
                bindFace(heroFace, pinned.first)
                tvHeroTitle.text = aliases.titleOf(pinned.first)
            }
            heroFace.alpha = activeAlpha
            tvHeroCaption.text = when {
                !config.enabled -> getString(R.string.hero_disabled)
                pinned == null -> getString(R.string.hero_no_card)
                !pinned.second -> getString(R.string.hero_card_missing)
                else -> captionFor(pinned.first)
            }
        } else {
            heroEntries.removeAllViews()
            for (scenario in TriggerScenario.entries) {
                val row = LayoutInflater.from(this).inflate(R.layout.item_entry_pin, heroEntries, false)
                val face = row.findViewById<CardFaceView>(R.id.entryFace)
                val pinned = cardFor(config.entryPin(scenario), cards)
                if (pinned == null) face.showEmpty() else bindFace(face, pinned.first)
                face.alpha = activeAlpha
                row.findViewById<TextView>(R.id.tvEntryLabel).text = scenario.label
                row.findViewById<TextView>(R.id.tvEntryCard).text =
                    pinned?.first?.let { aliases.titleOf(it) } ?: getString(R.string.follow_default)
                row.setOnClickListener { scenarioSelector.check(scenarioButtonId(scenario)) }
                heroEntries.addView(row)
            }
        }
        val ese = eseSyncSummary(config, moduleActive)
        tvEseStatus.text = ese
        tvEseStatus.isVisible = ese != null
    }

    private fun captionFor(card: CardItem): String = getString(
        R.string.hero_caption,
        getString(if (card.isSecure) R.string.hero_secure else R.string.hero_non_secure),
        card.categoryLabel()
    )

    private fun transitStandbyText(notice: TransitStandbyNotice): String = when (notice) {
        TransitStandbyNotice.ModuleInactive -> getString(R.string.transit_standby_module_inactive)
        TransitStandbyNotice.Waiting -> getString(R.string.transit_standby_waiting)
        is TransitStandbyNotice.Reported -> {
            val time = formatSyncTime(notice.result.time)
            when (notice.result.status) {
                TransitStandbyStatus.INACTIVE -> getString(R.string.transit_standby_inactive, time)
                TransitStandbyStatus.ENTERED_KEPT -> getString(R.string.transit_standby_entered_kept, time)
                TransitStandbyStatus.PIN_UNAVAILABLE -> getString(R.string.transit_standby_pin_unavailable)
                TransitStandbyStatus.ENTRY_UNREADABLE -> getString(R.string.transit_standby_entry_unreadable)
                TransitStandbyStatus.FAILED -> getString(R.string.transit_standby_failed)
                TransitStandbyStatus.UNSUPPORTED -> getString(R.string.transit_standby_unsupported)
            }
        }
    }

    /**
     * eSE status: what tsmclient reported about transit standby for a bank card NFC pin, or the
     * sync state for a non-secure one.
     */
    private fun eseSyncSummary(config: HookConfig, moduleActive: Boolean): String? {
        ModuleConfig.transitStandbyNotice(config, modulePrefs.getTransitStandbyResult(), moduleActive)
            ?.let { return transitStandbyText(it) }
        val pin = config.pinFor(TriggerScenario.RF_ON)
        if (!config.enabled || !config.syncEseForNonSecure || !pin.hasCard() || pin.isSecure) return null
        val result = modulePrefs.getEseSyncResult()
        val request = config.eseSyncRequest
        if (request.isPending()) {
            val last = result?.takeIf { it.requestId == request.id }?.status
            return getString(
                when (last) {
                    EseSyncStatus.FAILED -> R.string.ese_sync_retry
                    EseSyncStatus.CARD_MISSING -> R.string.ese_sync_card_missing_retry
                    else -> R.string.ese_sync_pending
                }
            )
        }
        if (result == null || result.aid != pin.cardAid) return null
        val time = formatSyncTime(result.time)
        return when (result.status) {
            EseSyncStatus.APPLIED -> getString(R.string.ese_sync_applied, time)
            EseSyncStatus.SAVED_ONLY -> getString(R.string.ese_sync_saved_only, time)
            EseSyncStatus.CARD_MISSING -> getString(R.string.ese_sync_card_missing)
            EseSyncStatus.REJECTED_SECURE -> getString(R.string.ese_sync_rejected_secure)
            EseSyncStatus.UNSUPPORTED -> getString(R.string.ese_sync_unsupported)
            EseSyncStatus.FAILED -> getString(R.string.ese_sync_retry)
        }
    }

    private fun renderPicker(config: HookConfig, cards: List<CardItem>, aliases: CardAliases) {
        scenarioSelector.isVisible = config.perEntryPins
        val layout = modulePrefs.getCardLayout()
        btnToggleLayout.setImageResource(if (layout == CardLayout.GRID) R.drawable.ic_view_list else R.drawable.ic_view_grid)
        val toggleLabel = getString(if (layout == CardLayout.GRID) R.string.action_show_list else R.string.action_show_grid)
        btnToggleLayout.contentDescription = toggleLabel
        ViewCompat.setTooltipText(btnToggleLayout, toggleLabel)
        val syncTime = modulePrefs.getSyncedCardsTime()
        tvSyncSummary.text = if (syncTime > 0L) {
            getString(R.string.sync_summary, cards.size, formatSyncTime(syncTime))
        } else {
            getString(R.string.sync_never)
        }

        containerCards.removeAllViews()
        // In per-entry mode the selector picks the entry; otherwise every entry shares one pin.
        val slot = if (config.perEntryPins) selectedScenario else null
        val pin = if (slot == null) config.unifiedPin else config.entryPin(slot)
        addDefaultOption(selected = !pin.hasCard()) {
            modulePrefs.setPinnedCard(slot, null)
            requestTileUpdate(this)
            Toast.makeText(this, R.string.toast_pin_cleared, Toast.LENGTH_SHORT).show()
        }
        if (cards.isEmpty()) {
            containerCards.addView(TextView(this).apply {
                setText(R.string.empty_cards_hint)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                textSize = 13f
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            return
        }
        if (layout == CardLayout.GRID) addGrid(cards, pin, slot, aliases) else addList(cards, pin, slot, aliases)
    }

    private fun addDefaultOption(selected: Boolean, onClick: () -> Unit) {
        val view = LayoutInflater.from(this).inflate(R.layout.item_pin_default, containerCards, false)
        view.findViewById<RadioButton>(R.id.rbDefaultSelected).isChecked = selected
        view.setBackgroundResource(if (selected) R.drawable.bg_surface_selected else R.drawable.bg_surface_card)
        view.setOnClickListener { if (!selected) onClick() }
        containerCards.addView(view)
    }

    private fun addGrid(cards: List<CardItem>, pin: ScenarioPin, slot: TriggerScenario?, aliases: CardAliases) {
        val gap = dp(8)
        for (rowCards in cards.chunked(2)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
            }
            rowCards.forEachIndexed { index, card ->
                val item = LayoutInflater.from(this).inflate(R.layout.item_card_grid, row, false)
                (item.layoutParams as LinearLayout.LayoutParams).marginStart = if (index == 0) 0 else gap
                bindCardItem(item, card, ModuleConfig.pinMatches(pin, card), slot, aliases, grid = true)
                row.addView(item)
            }
            if (rowCards.size == 1) {
                // MATCH_PARENT like the items: a wrap_content row sizes itself from its
                // MATCH_PARENT children only when every child is MATCH_PARENT.
                row.addView(View(this), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = gap
                })
            }
            containerCards.addView(row)
        }
    }

    private fun addList(cards: List<CardItem>, pin: ScenarioPin, slot: TriggerScenario?, aliases: CardAliases) {
        for (card in cards) {
            val item = LayoutInflater.from(this).inflate(R.layout.item_card_list, containerCards, false)
            bindCardItem(item, card, ModuleConfig.pinMatches(pin, card), slot, aliases, grid = false)
            item.findViewById<RadioButton>(R.id.rbCardSelected).isChecked = ModuleConfig.pinMatches(pin, card)
            containerCards.addView(item)
        }
    }

    private fun bindCardItem(
        item: View, card: CardItem, selected: Boolean, slot: TriggerScenario?, aliases: CardAliases, grid: Boolean
    ) {
        bindFace(item.findViewById(R.id.cardFace), card, selected && grid)
        val alias = aliases.of(card.uniqueKey())
        item.findViewById<TextView>(R.id.tvCardTitle).text = alias ?: card.displayName()
        // An alias keeps the original name underneath. Otherwise the grid face already shows a
        // bank card's number, while the compact list face does not.
        item.findViewById<TextView>(R.id.tvCardSubtitle).text = when {
            alias != null -> if (grid) card.displayName() else card.displayTitle()
            else -> (if (grid) null else card.numberLabel()) ?: card.categoryLabel()
        }
        item.setBackgroundResource(if (selected) R.drawable.bg_surface_selected else R.drawable.bg_surface_card)
        item.setOnClickListener { selectCard(card, slot) }
        item.setOnLongClickListener {
            showDetails(card)
            true
        }
        item.findViewById<ImageButton>(R.id.btnCardInfo).apply {
            contentDescription = getString(R.string.card_info_content_description, aliases.titleOf(card))
            setOnClickListener { showDetails(card) }
        }
    }

    private fun bindFace(face: CardFaceView, card: CardItem, selected: Boolean = false) {
        val key = card.uniqueKey()
        val token = "$key#$renderGeneration"
        face.tag = token
        artLoader.load(key, token = { face.tag }) { bitmap -> face.show(card, bitmap, selected) }
    }

    private fun selectCard(card: CardItem, slot: TriggerScenario?) {
        // A selection that changes the card NFC taps pin also queues the eSE default in the same write.
        modulePrefs.selectPinnedCard(slot, card)
        requestTileUpdate(this)
        val title = modulePrefs.getCardAliases().titleOf(card)
        val text = if (slot == null) getString(R.string.toast_pinned, title)
        else getString(R.string.toast_pinned_entry, slot.label, title)
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun showDetails(card: CardItem) {
        val alias = modulePrefs.getCardAliases().of(card.uniqueKey())
        val lines = buildList {
            if (alias != null) add(getString(R.string.detail_original_name, card.displayTitle()))
            add(getString(R.string.detail_type, card.categoryLabel()))
            if (card.isBankCard && card.panLastDigits.isNotBlank()) add(getString(R.string.detail_number, card.panLastDigits))
            if (card.cardSubName.isNotBlank()) add(getString(R.string.detail_sub_name, card.cardSubName))
            add(getString(if (card.isSecure) R.string.detail_secure else R.string.detail_non_secure))
            if (card.aid.isNotBlank()) add(getString(R.string.detail_aid, card.aid))
            if (card.cardId.isNotBlank() && card.cardId != card.aid) add(getString(R.string.detail_card_id, card.cardId))
            add(getString(if (artLoader.hasArt(card.uniqueKey())) R.string.detail_art_synced else R.string.detail_art_missing))
            if (card.isBankCard) add("\n" + getString(R.string.detail_bank_note))
        }
        AlertDialog.Builder(this)
            .setTitle(alias ?: card.displayTitle())
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(if (alias != null) R.string.action_edit_alias else R.string.action_set_alias) { _, _ ->
                showAliasEditor(card)
            }
            .show()
    }

    private fun showAliasEditor(card: CardItem) {
        val current = modulePrefs.getCardAliases().of(card.uniqueKey())
        val builder = AlertDialog.Builder(this)
        val input = AppCompatEditText(builder.context).apply {
            setText(current)
            hint = card.displayTitle()
            isSingleLine = true
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(CardAliases.MAX_LENGTH))
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSelection(text?.length ?: 0)
        }
        val container = FrameLayout(builder.context).apply {
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(input)
        }
        builder.setTitle(R.string.alias_dialog_title)
            .setMessage(R.string.alias_dialog_message)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ -> saveAlias(card, input.text?.toString()) }
            .setNegativeButton(R.string.cancel, null)
        if (current != null) builder.setNeutralButton(R.string.alias_clear) { _, _ -> saveAlias(card, null) }
        val dialog = builder.create()
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            saveAlias(card, input.text?.toString())
            dialog.dismiss()
            true
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    private fun saveAlias(card: CardItem, value: String?) {
        if (CardAliases.normalize(value) == modulePrefs.getCardAliases().of(card.uniqueKey())) return
        val stored = modulePrefs.setCardAlias(card.uniqueKey(), value)
        // The tile and the launcher shortcuts show the alias too.
        requestTileUpdate(this)
        CardShortcuts.requestRefresh(this)
        val text = if (stored != null) getString(R.string.toast_alias_saved, stored) else getString(R.string.toast_alias_cleared)
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun openSwipePage() {
        val intent = Intent("com.miui.intent.action.DOUBLE_CLICK").apply {
            setPackage(ModuleConfig.TARGET_PACKAGE)
            putExtra("event_source", ModuleConfig.EVENT_SOURCE_DOUBLE_CLICK)
        }
        try {
            startActivity(intent)
        } catch (_: RuntimeException) {
            Toast.makeText(this, R.string.toast_swipe_page_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun scenarioButtonId(scenario: TriggerScenario): Int = when (scenario) {
        TriggerScenario.RF_ON -> R.id.scenarioRfOn
        TriggerScenario.DOUBLE_CLICK -> R.id.scenarioDoubleClick
        TriggerScenario.OTHER -> R.id.scenarioOther
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val STATE_SCENARIO = "scenario"
        const val STATE_ONBOARDING_SKIPPED = "onboardingSkipped"
    }
}
