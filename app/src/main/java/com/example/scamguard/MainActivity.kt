@file:Suppress("SpellCheckingInspection")

package com.example.scamguard

import android.Manifest
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognizerIntent
import android.telecom.Call
import android.telecom.TelecomManager
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.scamguard.asr.AsrLanguage
import com.example.scamguard.asr.AsrSessionManager
import com.example.scamguard.asr.CallAsrPipeline
import com.example.scamguard.asr.SherpaAsrEngine
import com.example.scamguard.asr.ShizukuAudioManager
import com.example.scamguard.asr.StubNlpConsumer
import com.example.scamguard.databinding.ActivityMainBinding
import com.example.scamguard.databinding.DialogReportScamBinding
import com.example.scamguard.databinding.SheetAppearanceSettingsBinding
import com.example.scamguard.databinding.SheetCallHistoryBinding
import com.example.scamguard.databinding.SheetManageFavoritesBinding
import com.example.scamguard.databinding.SheetNumberActionsBinding
import com.example.scamguard.databinding.SheetRecordingPlayerBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.Locale
import kotlin.math.max

enum class RecentFilterType {
    ALL, MISSED, CONTACTS, NON_SPAM, SPAM, RECORDINGS
}

class MainActivity : AppCompatActivity() {

    private var _binding: ActivityMainBinding? = null
    private val binding get() = _binding!!

    private val dialedDigits = StringBuilder()

    // Active tab mapping (preserves EXTRA_OPEN_TAB 1..5 compatibility):
    // 1 = Keypad, 2 = Recents (Home), 3 = Contacts, 4 = ScamGuard (Scam ID), 5 = ScamGuard (Live Transcriber)
    private var currentTab = 2
    private var currentRecentFilter = RecentFilterType.ALL
    private var selectedGoogleAccount: String? = null
    private var hasPromptedOnLaunch = false
    private var isAddingSecondCall = false
    private var suppressBottomNavCallback = false

    // Async data jobs & cached contact list for instant T9 search
    private var recentsLoadJob: Job? = null
    private var contactsLoadJob: Job? = null
    private var cachedContactsForT9: List<ContactRowModel> = emptyList()

    // Adapters
    private lateinit var recentsAdapter: RecentsAdapter
    private lateinit var favoritesStripAdapter: FavoritesStripAdapter
    private lateinit var contactsAdapter: ContactsAdapter
    private lateinit var shieldAdapter: ShieldDatabaseAdapter
    private lateinit var transcriptAdapter: TranscriptAdapter
    private lateinit var t9MatchesAdapter: T9MatchesAdapter

    // Call Recording Playback State
    private val playbackHandler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var currentlyPlayingPath: String? = null
    private var isPlaybackPaused: Boolean = false

    // Offline Sherpa-ONNX off-call self-test pipeline
    private val selfTestAsrEngine by lazy { SherpaAsrEngine(applicationContext) }
    private val selfTestNlpConsumer by lazy { StubNlpConsumer() }
    private val selfTestAsrPipeline by lazy {
        CallAsrPipeline(
            context = applicationContext,
            scope = lifecycleScope,
            asrEngine = selfTestAsrEngine,
            nlpConsumer = selfTestNlpConsumer
        )
    }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                runOnUiThread {
                    if (_binding == null || isDestroyed) return@runOnUiThread
                    refreshShizukuStatusUi()
                    val granted = grantResult == PackageManager.PERMISSION_GRANTED
                    Toast.makeText(
                        this,
                        if (granted) {
                            "Shizuku granted! Earpiece VOICE_DOWNLINK capture is ready."
                        } else {
                            "Shizuku permission denied. Speaker Mic fallback will be used."
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

    private val roleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        updateSetupBannerVisibility()
        if (result.resultCode == RESULT_OK) {
            Toast.makeText(this, "ScamGuard set as Default Phone App!", Toast.LENGTH_SHORT).show()
        }
        requestRuntimePermissionsIfNeeded()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateSetupBannerVisibility()
        refreshFavoritesStrip()
        refreshContactsCache()
        loadRecentCallLogs(currentSearchQuery())
        if (currentTab == 3) loadSavedContacts(currentSearchQuery())
    }

    private val voiceSearchLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                binding.etGlobalSearch.setText(spoken)
                binding.etGlobalSearch.setSelection(spoken.length)
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_TAB = "com.example.scamguard.EXTRA_OPEN_TAB"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 4201
        private const val KEY_ACTIVE_TAB = "saved_active_tab"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        ThemeManager.applyEdgeToEdge(this)

        _binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ThemeManager.applySystemBarPadding(
            topView = binding.topChromeContainer,
            bottomView = binding.bottomNav
        )

        setupRecyclerViews()
        applyKeypadAndActionShapes()
        setupDialpadButtons()
        setupGlobalSearchAndActions()
        setupRecentFilterChips()
        setupFavoritesStrip()
        setupBottomNavigation()
        setupScamGuardHub()
        setupAsrDiagnosticsAndObserver()

        binding.btnSetupPermissions.setOnClickListener {
            requestDefaultDialerRole(forcePrompt = true)
        }

        binding.bannerReturnToCall.setOnClickListener {
            if (ScamGuardInCallService.hasLiveCall()) {
                val intent = Intent(this, InCallActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_NO_USER_ACTION
                    )
                }
                startActivity(intent)
            } else {
                isAddingSecondCall = false
                binding.bannerReturnToCall.isVisible = false
            }
        }

        if (!hasPromptedOnLaunch) {
            hasPromptedOnLaunch = true
            autoCheckDefaultDialerOnLaunch()
        }

        intent?.data?.schemeSpecificPart?.let { incomingNumber ->
            dialedDigits.clear()
            dialedDigits.append(incomingNumber)
            updateDialedNumberDisplay()
        }

        val initialTab = intent?.getIntExtra(EXTRA_OPEN_TAB, -1)?.takeIf { it in 1..5 }
            ?: savedInstanceState?.getInt(KEY_ACTIVE_TAB, 2)?.takeIf { it in 1..5 }
            ?: 2
        switchToTab(initialTab)

        ScamGuardInCallService.onMainCallBannerUpdate = { hasLive ->
            runOnUiThread {
                if (_binding != null && !isDestroyed) {
                    updateReturnToCallBanner(hasLive)
                }
            }
        }

        refreshFavoritesStrip()
        refreshContactsCache()
        refreshShizukuStatusUi()
        refreshProtectionHero()
        updateReturnToCallBanner(ScamGuardInCallService.hasLiveCall())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_ACTIVE_TAB, currentTab)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.schemeSpecificPart?.let { incomingNumber ->
            dialedDigits.clear()
            dialedDigits.append(incomingNumber)
            updateDialedNumberDisplay()
            switchToTab(1)
        }
        val requestedTab = intent.getIntExtra(EXTRA_OPEN_TAB, -1)
        if (requestedTab in 1..5) {
            switchToTab(requestedTab)
        }
        ScamGuardInCallService.setMainActivityVisibility(true)
        updateReturnToCallBanner(ScamGuardInCallService.hasLiveCall())
    }

    override fun onStart() {
        super.onStart()
        ScamGuardInCallService.setMainActivityVisibility(true)
    }

    override fun onResume() {
        super.onResume()
        ScamGuardInCallService.setMainActivityVisibility(true)
        updateSetupBannerVisibility()
        refreshFavoritesStrip()
        refreshContactsCache()
        refreshShizukuStatusUi()
        refreshProtectionHero()
        if (currentTab == 2) loadRecentCallLogs(currentSearchQuery())
        if (currentTab == 3) loadSavedContacts(currentSearchQuery())
        updateReturnToCallBanner(ScamGuardInCallService.hasLiveCall())
    }

    override fun onStop() {
        super.onStop()
        ScamGuardInCallService.setMainActivityVisibility(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        recentsLoadJob?.cancel()
        contactsLoadJob?.cancel()
        runCatching {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        }
        if (selfTestAsrPipeline.isRunning()) {
            selfTestAsrPipeline.shutdownNow("mic-test")
        }
        ScamGuardInCallService.setMainActivityVisibility(false)
        stopRecordingPlayback()
        ScamGuardInCallService.onMainCallBannerUpdate = null
        _binding = null
    }

    private fun currentSearchQuery(): String = binding.etGlobalSearch.text?.toString()?.trim().orEmpty()

    private fun updateReturnToCallBanner(hasLiveCall: Boolean) {
        if (!hasLiveCall) isAddingSecondCall = false
        binding.bannerReturnToCall.isVisible = hasLiveCall
    }

    // =========================================================================
    // 1. RECYCLERVIEWS & THEMED SHAPES
    // =========================================================================
    private fun setupRecyclerViews() {
        recentsAdapter = RecentsAdapter(
            imageScope = lifecycleScope,
            onCallClick = { placeOutgoingCall(it) },
            onMessageClick = { openSmsComposer(it) },
            onHistoryClick = { showCallHistorySheet(it) },
            onShieldActionClick = { group ->
                when {
                    group.isKnownContact -> showNumberActionSheet(group.primaryNumber, group.displayName)
                    group.isBlocked -> {
                        ScamIntelligenceRepo.setBlockedState(this, group.primaryNumber, false)
                        Toast.makeText(this, "Unblocked ${group.displayName}", Toast.LENGTH_SHORT).show()
                        loadRecentCallLogs(currentSearchQuery())
                    }
                    else -> showNumberActionSheet(group.primaryNumber, group.displayName)
                }
            },
            onRecordingClick = { showRecordingPlayerSheet(it) },
            onLongClick = { number, name -> showNumberActionSheet(number, name) }
        )
        binding.rvRecents.layoutManager = LinearLayoutManager(this)
        binding.rvRecents.adapter = recentsAdapter
        binding.rvRecents.itemAnimator = null

        favoritesStripAdapter = FavoritesStripAdapter(
            imageScope = lifecycleScope,
            onCallClick = { placeOutgoingCall(it.number) },
            onLongClick = { showNumberActionSheet(it.number, it.name) }
        )
        binding.rvFavorites.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvFavorites.adapter = favoritesStripAdapter

        contactsAdapter = ContactsAdapter(
            imageScope = lifecycleScope,
            onCallClick = { placeOutgoingCall(it) },
            onItemClick = { showNumberActionSheet(it.number, it.name) }
        )
        binding.rvContacts.layoutManager = LinearLayoutManager(this)
        binding.rvContacts.adapter = contactsAdapter

        shieldAdapter = ShieldDatabaseAdapter { row ->
            showNumberActionSheet(row.number, row.reputation.identifiedName)
        }
        binding.rvShieldDatabase.layoutManager = LinearLayoutManager(this)
        binding.rvShieldDatabase.adapter = shieldAdapter

        transcriptAdapter = TranscriptAdapter()
        binding.rvTranscripts.layoutManager = LinearLayoutManager(this)
        binding.rvTranscripts.adapter = transcriptAdapter

        t9MatchesAdapter = T9MatchesAdapter(
            imageScope = lifecycleScope,
            onMatchClick = { match ->
                dialedDigits.clear()
                dialedDigits.append(match.number)
                updateDialedNumberDisplay()
            }
        )
        binding.rvT9Matches.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvT9Matches.adapter = t9MatchesAdapter
    }

    private fun applyKeypadAndActionShapes() {
        val surfaceContainer = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorSurfaceContainer)
        val primaryContainer = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorPrimaryContainer)
        val callAccept = ThemeManager.resolveColor(this, R.attr.sgCallAccept)
        val rippleOnFilled = ThemeManager.resolveColor(this, R.attr.sgRippleOnFilled)

        val keys = listOf(
            binding.key1, binding.key2, binding.key3,
            binding.key4, binding.key5, binding.key6,
            binding.key7, binding.key8, binding.key9,
            binding.keyStar, binding.key0, binding.keyHash
        )
        for (k in keys) {
            k.background = ThemeManager.rippleRoundedDrawable(this, surfaceContainer, 24)
        }

        binding.btnQuickLookup.background = ThemeManager.rippleRoundedDrawable(this, primaryContainer, 999)
        binding.btnMakeCall.background = ThemeManager.rippleRoundedDrawable(
            this,
            callAccept,
            999,
            rippleColor = rippleOnFilled
        )
        binding.btnBackspace.background = ThemeManager.rippleRoundedDrawable(this, surfaceContainer, 999)
    }

    // =========================================================================
    // 2. DEFAULT DIALER & RUNTIME PERMISSIONS
    // =========================================================================
    private fun isDefaultDialerHeld(): Boolean {
        val roleManager = getSystemService(ROLE_SERVICE) as RoleManager
        return roleManager.isRoleAvailable(RoleManager.ROLE_DIALER) &&
            roleManager.isRoleHeld(RoleManager.ROLE_DIALER)
    }

    private fun getMissingRuntimePermissions(): List<String> {
        val required = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_CALL_LOG
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            required.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun updateSetupBannerVisibility() {
        val isReady = isDefaultDialerHeld() && getMissingRuntimePermissions().isEmpty()
        binding.bannerPermissionsNeeded.isVisible = !isReady
        val shieldTint = ThemeManager.resolveColor(
            this,
            if (isReady) R.attr.sgSuccess else com.google.android.material.R.attr.colorPrimary
        )
        binding.ivSearchLeadingIcon.imageTintList = ColorStateList.valueOf(shieldTint)
        refreshProtectionHero()
    }

    private fun autoCheckDefaultDialerOnLaunch() {
        updateSetupBannerVisibility()
        if (!isDefaultDialerHeld()) {
            requestDefaultDialerRole(forcePrompt = false)
        } else {
            requestRuntimePermissionsIfNeeded()
        }
    }

    private fun requestDefaultDialerRole(forcePrompt: Boolean) {
        val roleManager = getSystemService(ROLE_SERVICE) as RoleManager
        if (roleManager.isRoleAvailable(RoleManager.ROLE_DIALER)) {
            if (!roleManager.isRoleHeld(RoleManager.ROLE_DIALER)) {
                roleLauncher.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER))
            } else {
                requestRuntimePermissionsIfNeeded()
                if (forcePrompt && !Settings.canDrawOverlays(this)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        "package:$packageName".toUri()
                    )
                    startActivity(intent)
                }
            }
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val missing = getMissingRuntimePermissions()
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            updateSetupBannerVisibility()
        }
    }

    // =========================================================================
    // 3. TOP SEARCH BAR, VOICE SEARCH & APPEARANCE / QUICK SETTINGS SHEET
    // =========================================================================
    private fun setupGlobalSearchAndActions() {
        binding.etGlobalSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString()?.trim().orEmpty()
                binding.btnClearSearch.isVisible = query.isNotEmpty()
                binding.btnVoiceSearch.isVisible = query.isEmpty()

                when (currentTab) {
                    1 -> if (query.isNotEmpty()) switchToTab(3)
                    2 -> loadRecentCallLogs(query)
                    3 -> loadSavedContacts(query)
                    4 -> updateShieldLookupCard(query)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnClearSearch.setOnClickListener {
            binding.etGlobalSearch.setText("")
        }

        binding.btnVoiceSearch.setOnClickListener {
            try {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak a contact name or number")
                }
                voiceSearchLauncher.launch(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Voice search is unavailable on this device.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSettingsMenu.setOnClickListener {
            showAppearanceSettingsSheet()
        }

        binding.btnFilterAccount.setOnClickListener {
            showGoogleAccountFilterDialog()
        }

        binding.fabAddContact.setOnClickListener {
            openSystemAddContactIntent("")
        }

        binding.fabOpenKeypad.setOnClickListener {
            switchToTab(1)
        }
    }

    private fun showAppearanceSettingsSheet() {
        val sheetDialog = BottomSheetDialog(this)
        val sb = SheetAppearanceSettingsBinding.inflate(layoutInflater)
        sheetDialog.setContentView(sb.root)

        val currentMode = ThemeManager.getSavedThemeMode(this)
        sb.toggleThemeMode.check(
            when (currentMode) {
                ThemeMode.SYSTEM -> sb.btnThemeSystem.id
                ThemeMode.LIGHT -> sb.btnThemeLight.id
                ThemeMode.DARK -> sb.btnThemeDark.id
            }
        )

        sb.toggleThemeMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val targetMode = when (checkedId) {
                sb.btnThemeLight.id -> ThemeMode.LIGHT
                sb.btnThemeDark.id -> ThemeMode.DARK
                else -> ThemeMode.SYSTEM
            }
            if (targetMode != ThemeManager.getSavedThemeMode(this)) {
                sheetDialog.dismiss()
                ThemeManager.setThemeMode(this, targetMode)
            }
        }

        val isDialer = isDefaultDialerHeld()
        val successColor = ThemeManager.resolveColor(this, R.attr.sgSuccess)
        val warnColor = ThemeManager.resolveColor(this, R.attr.sgWarning)
        sb.ivSettingDialerIcon.setImageResource(if (isDialer) R.drawable.ic_shield_check else R.drawable.ic_shield_alert)
        sb.ivSettingDialerIcon.imageTintList = ColorStateList.valueOf(if (isDialer) successColor else warnColor)
        sb.tvSettingDialerStatus.text = if (isDialer) "Active default phone dialer" else "Not set as default dialer"
        sb.tvSettingDialerAction.text = if (isDialer) "Active" else "Set Default"
        sb.tvSettingDialerAction.setTextColor(
            if (isDialer) successColor else ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorPrimary)
        )
        sb.rowSettingDefaultDialer.setOnClickListener {
            sheetDialog.dismiss()
            if (!isDialer) requestDefaultDialerRole(forcePrompt = true)
            else Toast.makeText(this, "ScamGuard is already your default phone app.", Toast.LENGTH_SHORT).show()
        }

        val shizukuAvail = ShizukuAudioManager.isShizukuAvailable()
        val shizukuGranted = ShizukuAudioManager.hasShizukuPermission()
        sb.tvSettingShizukuStatus.text = when {
            shizukuGranted -> "Ready (Earpiece + Speaker downlink)"
            shizukuAvail -> "Running • Tap to grant permission"
            else -> "Not running • Tap for setup steps"
        }
        sb.ivSettingShizukuIcon.imageTintList = ColorStateList.valueOf(
            when {
                shizukuGranted -> successColor
                shizukuAvail -> warnColor
                else -> ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
            }
        )
        sb.rowSettingShizuku.setOnClickListener {
            sheetDialog.dismiss()
            when {
                shizukuGranted -> Toast.makeText(this, "Shizuku audio helper is active.", Toast.LENGTH_SHORT).show()
                shizukuAvail -> ShizukuAudioManager.requestShizukuPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                else -> showShizukuSetupDialog()
            }
        }

        val enOk = AsrLanguage.isAvailable(this, AsrLanguage.ENGLISH)
        val mlOk = AsrLanguage.isAvailable(this, AsrLanguage.MALAYALAM)
        val hiOk = AsrLanguage.isAvailable(this, AsrLanguage.HINDI)
        val lidOk = AsrLanguage.isLidAvailable(this)
        val modelTags = listOfNotNull(
            if (enOk) "EN" else null,
            if (mlOk) "ML" else null,
            if (hiOk) "HI" else null,
            if (lidOk) "Whisper LID" else null
        )
        sb.tvSettingModelsStatus.text = if (modelTags.isNotEmpty()) {
            modelTags.joinToString(" • ") + " ready"
        } else {
            "No offline models detected"
        }
        sb.rowSettingOpenTranscriber.setOnClickListener {
            sheetDialog.dismiss()
            switchToTab(5)
        }

        sheetDialog.show()
    }

    // =========================================================================
    // 4. BOTTOM NAVIGATION (4 Clean Destinations)
    // =========================================================================
    private fun setupBottomNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (suppressBottomNavCallback) return@setOnItemSelectedListener true
            when (item.itemId) {
                R.id.nav_recents -> switchToTab(2)
                R.id.nav_contacts -> switchToTab(3)
                R.id.nav_scamguard -> {
                    val target = if (currentTab == 5) 5 else 4
                    switchToTab(target)
                }
                R.id.nav_keypad -> switchToTab(1)
                else -> return@setOnItemSelectedListener false
            }
            true
        }
    }

    private fun switchToTab(tabIndex: Int) {
        currentTab = tabIndex
        binding.layoutKeypadContainer.isVisible = (tabIndex == 1)
        binding.layoutRecentsContainer.isVisible = (tabIndex == 2)
        binding.layoutContactsContainer.isVisible = (tabIndex == 3)
        binding.layoutScamGuardContainer.isVisible = (tabIndex == 4 || tabIndex == 5)

        val navId = when (tabIndex) {
            1 -> R.id.nav_keypad
            2 -> R.id.nav_recents
            3 -> R.id.nav_contacts
            else -> R.id.nav_scamguard
        }
        if (binding.bottomNav.selectedItemId != navId) {
            suppressBottomNavCallback = true
            binding.bottomNav.selectedItemId = navId
            suppressBottomNavCallback = false
        }

        if (tabIndex == 4 || tabIndex == 5) {
            val isTranscriber = (tabIndex == 5)
            binding.layoutShieldSubView.isVisible = !isTranscriber
            binding.layoutTranscriberSubView.isVisible = isTranscriber
            val toggleId = if (isTranscriber) binding.btnHubTranscriber.id else binding.btnHubScamId.id
            if (binding.toggleScamGuardHub.checkedButtonId != toggleId) {
                binding.toggleScamGuardHub.check(toggleId)
            }
        }

        val query = currentSearchQuery()
        when (tabIndex) {
            1 -> updateDialedNumberDisplay()
            2 -> {
                refreshFavoritesStrip()
                loadRecentCallLogs(query)
            }
            3 -> loadSavedContacts(query)
            4 -> {
                refreshProtectionHero()
                refreshShieldDatabaseList()
                if (query.isNotEmpty()) updateShieldLookupCard(query)
            }
            5 -> {
                refreshShizukuStatusUi()
                submitTranscriptHistory()
            }
        }
    }

    // =========================================================================
    // 5. RECENTS: FILTER CHIPS, COLLAPSIBLE FAVORITES & SMART GROUPED LOGS
    // =========================================================================
    private fun setupRecentFilterChips() {
        binding.chipGroupRecentsFilters.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: binding.chipFilterAll.id
            currentRecentFilter = when (id) {
                binding.chipFilterMissed.id -> RecentFilterType.MISSED
                binding.chipFilterContacts.id -> RecentFilterType.CONTACTS
                binding.chipFilterNonSpam.id -> RecentFilterType.NON_SPAM
                binding.chipFilterSpam.id -> RecentFilterType.SPAM
                binding.chipFilterRecordings.id -> RecentFilterType.RECORDINGS
                else -> RecentFilterType.ALL
            }
            recentsAdapter.collapseExpanded()
            loadRecentCallLogs(currentSearchQuery())
        }
    }

    private fun setupFavoritesStrip() {
        val expanded = ThemeManager.isFavoritesExpanded(this)
        applyFavoritesExpandedState(expanded, animate = false)

        binding.btnToggleFavorites.setOnClickListener {
            val next = !ThemeManager.isFavoritesExpanded(this)
            ThemeManager.setFavoritesExpanded(this, next)
            applyFavoritesExpandedState(next, animate = true)
        }

        binding.btnAddFavoriteQuick.setOnClickListener {
            showAddFavoritePickerDialog()
        }
    }

    private fun applyFavoritesExpandedState(expanded: Boolean, animate: Boolean) {
        binding.rvFavorites.isVisible = expanded
        val targetRotation = if (expanded) 0f else -90f
        if (animate) {
            binding.ivFavoritesChevron.animate().rotation(targetRotation).setDuration(180L).start()
        } else {
            binding.ivFavoritesChevron.rotation = targetRotation
        }
    }

    private fun getCombinedFavorites(): List<FavoriteContact> {
        val combined = mutableListOf<FavoriteContact>()
        val seenNorm = mutableSetOf<String>()
        val seenNames = mutableSetOf<String>()
        val excludedSystemSet = ScamIntelligenceRepo.getExcludedSystemStarred(this)

        for (fav in ScamIntelligenceRepo.getFavorites(this)) {
            val nameKey = fav.name.trim().lowercase(Locale.ROOT)
            if (fav.normalizedNumber.isNotEmpty() &&
                seenNorm.add(fav.normalizedNumber) &&
                seenNames.add(nameKey)
            ) {
                combined.add(fav)
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            == PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                        ContactsContract.CommonDataKinds.Phone.STARRED
                    ),
                    "${ContactsContract.CommonDataKinds.Phone.STARRED} = 1",
                    null,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0)?.trim() ?: continue
                        val num = cursor.getString(1)?.trim() ?: continue
                        val norm = ScamIntelligenceRepo.normalizeNumber(num)
                        val nameKey = name.lowercase(Locale.ROOT)
                        if (norm.length >= 3 &&
                            !excludedSystemSet.contains(norm) &&
                            seenNorm.add(norm) &&
                            seenNames.add(nameKey)
                        ) {
                            combined.add(FavoriteContact(name, num, norm))
                        }
                    }
                }
            }
        }
        return combined
    }

    private fun isContactFavorited(rawNumber: String): Boolean {
        val norm = ScamIntelligenceRepo.normalizeNumber(rawNumber)
        if (norm.isEmpty()) return false
        return getCombinedFavorites().any { it.normalizedNumber == norm }
    }

    private fun toggleContactFavorite(name: String, rawNumber: String): Boolean {
        val newFavState = !isContactFavorited(rawNumber)
        ScamIntelligenceRepo.setFavoriteState(this, name, rawNumber, newFavState)
        return newFavState
    }

    private fun refreshFavoritesStrip() {
        val appCtx = applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            val favs = getCombinedFavorites()
            withContext(Dispatchers.Main.immediate) {
                if (_binding == null || isDestroyed) return@withContext
                favoritesStripAdapter.submitList(favs)
                binding.tvFavoritesHeader.text = if (favs.isNotEmpty()) "Favorites (${favs.size})" else "Favorites"
                if (favs.isEmpty()) {
                    binding.rvFavorites.isVisible = false
                } else {
                    binding.rvFavorites.isVisible = ThemeManager.isFavoritesExpanded(appCtx)
                }
            }
        }
    }

    private fun loadRecentCallLogs(searchQuery: String = "") {
        recentsLoadJob?.cancel()
        val filter = currentRecentFilter
        val appCtx = applicationContext

        if (filter == RecentFilterType.RECORDINGS) {
            recentsLoadJob = lifecycleScope.launch(Dispatchers.IO) {
                val recordings = ScamIntelligenceRepo.getSavedRecordings(appCtx).filter { rec ->
                    searchQuery.isEmpty() ||
                        rec.callerName.contains(searchQuery, ignoreCase = true) ||
                        rec.phoneNumber.contains(searchQuery)
                }
                val items = buildList {
                    if (recordings.isNotEmpty()) {
                        add(RecentsListItem.Header("Saved Recordings", recordings.size))
                        recordings.forEach { add(RecentsListItem.RecordingEntry(it)) }
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    if (_binding == null || isDestroyed) return@withContext
                    recentsAdapter.submitList(items)
                    binding.layoutRecentsEmpty.isVisible = items.isEmpty()
                    binding.tvRecentsEmptyTitle.text = "No call recordings"
                    binding.tvRecentsEmptySubtitle.text = "Recordings saved during calls appear here."
                    binding.ivRecentsEmptyIcon.setImageResource(R.drawable.ic_play)
                }
            }
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) {
            recentsAdapter.submitList(emptyList())
            binding.layoutRecentsEmpty.isVisible = true
            binding.tvRecentsEmptyTitle.text = "Call log permission needed"
            binding.tvRecentsEmptySubtitle.text = "Tap Enable above to view grouped recent calls."
            return
        }

        recentsLoadJob = lifecycleScope.launch(Dispatchers.IO) {
            val favNormSet = getCombinedFavorites().map { it.normalizedNumber }.toSet()
            val recordingsByNorm = ScamIntelligenceRepo.getSavedRecordings(appCtx)
                .groupBy { ScamIntelligenceRepo.normalizeNumber(it.phoneNumber) }

            val entries = mutableListOf<CallEntry>()
            runCatching {
                val projection = arrayOf(
                    CallLog.Calls._ID,
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.CACHED_PHOTO_URI,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION,
                    CallLog.Calls.IS_READ
                )
                appCtx.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC"
                )?.use { cursor ->
                    var readCount = 0
                    while (cursor.moveToNext() && readCount < 250) {
                        val id = cursor.getLong(0)
                        val number = cursor.getString(1)?.takeIf { it.isNotBlank() } ?: "Unknown"
                        val cachedName = cursor.getString(2)?.takeIf { it.isNotBlank() }
                        val photoUri = cursor.getString(3)?.takeIf { it.isNotBlank() }
                        val callType = cursor.getInt(4)
                        val dateMs = cursor.getLong(5)
                        val durationSec = cursor.getLong(6).coerceAtLeast(0L)
                        val isRead = cursor.getInt(7) != 0

                        val norm = ScamIntelligenceRepo.normalizeNumber(number)
                        val resolvedContactName = cachedName ?: ScamGuardInCallService.getContactName(appCtx, number)
                        val reputation = ScamIntelligenceRepo.lookupNumber(appCtx, number)
                        val direction = CallDirection.fromCallLogType(callType)
                        val isKnownContact = resolvedContactName != null
                        val isSpamCall = !isKnownContact && (reputation.reportCount > 0 || reputation.isBlocked)

                        val passesFilter = when (filter) {
                            RecentFilterType.ALL -> true
                            RecentFilterType.MISSED -> direction == CallDirection.MISSED || direction == CallDirection.DECLINED
                            RecentFilterType.CONTACTS -> isKnownContact
                            RecentFilterType.NON_SPAM -> !isSpamCall
                            RecentFilterType.SPAM -> isSpamCall
                            RecentFilterType.RECORDINGS -> false
                        }
                        if (!passesFilter) {
                            readCount++
                            continue
                        }

                        val displayTitle = resolvedContactName
                            ?: reputation.identifiedName.takeIf { it != "Unknown" }
                            ?: number

                        if (searchQuery.isNotEmpty() &&
                            !displayTitle.contains(searchQuery, ignoreCase = true) &&
                            !number.contains(searchQuery) &&
                            !norm.contains(searchQuery.filter { it.isDigit() }.ifEmpty { searchQuery })
                        ) {
                            readCount++
                            continue
                        }

                        val matchedRec = CallLogGrouper.matchRecordingForCall(
                            normalizedNumber = norm,
                            callTimestampMs = dateMs,
                            callDurationSec = durationSec,
                            recordingsByNorm = recordingsByNorm
                        )

                        entries.add(
                            CallEntry(
                                id = id,
                                number = number,
                                normalizedNumber = norm,
                                cachedName = cachedName,
                                contactName = resolvedContactName,
                                photoUri = photoUri,
                                callType = callType,
                                direction = direction,
                                timestampMs = dateMs,
                                durationSec = durationSec,
                                isRead = isRead,
                                reputation = reputation,
                                isFavorite = favNormSet.contains(norm),
                                isKnownContact = isKnownContact,
                                matchedRecording = matchedRec
                            )
                        )
                        readCount++
                    }
                }
            }

            val sectioned = CallLogGrouper.groupIntoSections(entries)
            withContext(Dispatchers.Main.immediate) {
                if (_binding == null || isDestroyed) return@withContext
                recentsAdapter.submitList(sectioned)
                binding.layoutRecentsEmpty.isVisible = sectioned.isEmpty()
                if (sectioned.isEmpty()) {
                    binding.ivRecentsEmptyIcon.setImageResource(
                        when (filter) {
                            RecentFilterType.MISSED -> R.drawable.ic_call_missed
                            RecentFilterType.SPAM -> R.drawable.ic_shield_check
                            else -> R.drawable.ic_nav_recents
                        }
                    )
                    binding.tvRecentsEmptyTitle.text = when (filter) {
                        RecentFilterType.MISSED -> "No missed calls"
                        RecentFilterType.SPAM -> "No flagged spam calls"
                        RecentFilterType.CONTACTS -> "No calls from contacts"
                        else -> if (searchQuery.isNotEmpty()) "No matching calls" else "No recent calls"
                    }
                    binding.tvRecentsEmptySubtitle.text = when (filter) {
                        RecentFilterType.SPAM -> "ScamGuard keeps suspicious callers listed here."
                        else -> "Try another filter or place a call from the keypad."
                    }
                }
            }
        }
    }

    // =========================================================================
    // 6. CONTACTS & T9 CACHE
    // =========================================================================
    private fun queryAllContacts(accountFilter: String?): List<ContactRowModel> {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val favNormSet = getCombinedFavorites().map { it.normalizedNumber }.toSet()
        val results = mutableListOf<ContactRowModel>()
        val seenNorm = mutableSetOf<String>()

        runCatching {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.RawContacts.ACCOUNT_NAME,
                    ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
                ),
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim().takeUnless { it.isNullOrBlank() } ?: "Unnamed"
                    val rawNumber = cursor.getString(1)?.trim() ?: continue
                    val accountName = cursor.getString(2).orEmpty()
                    val photoUri = cursor.getString(3)?.takeIf { it.isNotBlank() }

                    if (accountFilter != null && !accountName.equals(accountFilter, ignoreCase = true)) {
                        continue
                    }

                    val norm = ScamIntelligenceRepo.normalizeNumber(rawNumber)
                    if (norm.length >= 3 && seenNorm.add(norm)) {
                        val firstChar = name.firstOrNull { it.isLetter() }?.uppercaseChar()?.toString() ?: "#"
                        results.add(
                            ContactRowModel(
                                name = name,
                                number = rawNumber,
                                normalizedNumber = norm,
                                photoUri = photoUri,
                                isFavorite = favNormSet.contains(norm),
                                sectionLetter = firstChar
                            )
                        )
                    }
                }
            }
        }
        return results
    }

    private fun refreshContactsCache() {
        lifecycleScope.launch(Dispatchers.IO) {
            val all = queryAllContacts(accountFilter = null)
            withContext(Dispatchers.Main.immediate) {
                if (_binding == null || isDestroyed) return@withContext
                cachedContactsForT9 = all
                if (currentTab == 1 && dialedDigits.isNotEmpty()) {
                    updateT9Suggestions(dialedDigits.toString())
                }
            }
        }
    }

    private fun loadSavedContacts(searchQuery: String = "") {
        contactsLoadJob?.cancel()
        val accountFilter = selectedGoogleAccount

        contactsLoadJob = lifecycleScope.launch(Dispatchers.IO) {
            val all = queryAllContacts(accountFilter)
            val filtered = if (searchQuery.isEmpty()) {
                all
            } else {
                val qDigits = searchQuery.filter { it.isDigit() }
                all.filter { c ->
                    c.name.contains(searchQuery, ignoreCase = true) ||
                        c.number.contains(searchQuery) ||
                        (qDigits.length >= 3 && c.normalizedNumber.contains(qDigits))
                }
            }
            val sectioned = CallLogGrouper.groupContactsAlphabetically(filtered)

            withContext(Dispatchers.Main.immediate) {
                if (_binding == null || isDestroyed) return@withContext
                if (accountFilter == null && searchQuery.isEmpty()) {
                    cachedContactsForT9 = all
                }
                contactsAdapter.submitList(sectioned)
                binding.tvContactsCount.text = if (filtered.size == 1) "1 contact" else "${filtered.size} contacts"
                binding.layoutContactsEmpty.isVisible = sectioned.isEmpty()
            }
        }
    }

    private fun showGoogleAccountFilterDialog() {
        lifecycleScope.launch(Dispatchers.IO) {
            val accounts = getSyncedContactAccounts()
            val options = listOf("All Contacts") + accounts
            withContext(Dispatchers.Main.immediate) {
                if (_binding == null || isDestroyed) return@withContext
                val checked = options.indexOfFirst {
                    if (selectedGoogleAccount == null) it == "All Contacts"
                    else it.equals(selectedGoogleAccount, ignoreCase = true)
                }.coerceAtLeast(0)

                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("Filter Contacts by Account")
                    .setSingleChoiceItems(options.toTypedArray(), checked) { dialog, which ->
                        dialog.dismiss()
                        selectedGoogleAccount = if (which == 0) null else options[which]
                        binding.btnFilterAccount.text = options[which]
                        loadSavedContacts(currentSearchQuery())
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    private fun getSyncedContactAccounts(): List<String> {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) return emptyList()

        val accountSet = linkedSetOf<String>()
        runCatching {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.RawContacts.ACCOUNT_NAME,
                    ContactsContract.RawContacts.ACCOUNT_TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val accName = cursor.getString(0) ?: continue
                    val accType = cursor.getString(1).orEmpty()
                    if (accType.contains("google", ignoreCase = true) || accName.contains("@")) {
                        accountSet.add(accName)
                    }
                }
            }
        }
        return accountSet.toList()
    }

    // =========================================================================
    // 7. T9 KEYPAD & OUTGOING CALLS
    // =========================================================================
    private fun setupDialpadButtons() {
        val keyMap = mapOf(
            binding.key0 to "0", binding.key1 to "1", binding.key2 to "2",
            binding.key3 to "3", binding.key4 to "4", binding.key5 to "5",
            binding.key6 to "6", binding.key7 to "7", binding.key8 to "8",
            binding.key9 to "9", binding.keyStar to "*", binding.keyHash to "#"
        )

        for ((view, digit) in keyMap) {
            view.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                dialedDigits.append(digit)
                updateDialedNumberDisplay()
            }
        }

        binding.key0.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            dialedDigits.append("+")
            updateDialedNumberDisplay()
            true
        }

        binding.tvDialedNumber.setOnClickListener {
            val text = dialedDigits.toString()
            if (text.isNotEmpty()) {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Phone number", text))
                Toast.makeText(this, "Copied $text", Toast.LENGTH_SHORT).show()
            }
        }

        binding.tvDialedNumber.setOnLongClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val pasted = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
                ?.filter { it.isDigit() || it in "+*#" }.orEmpty()
            if (pasted.isNotEmpty()) {
                dialedDigits.clear()
                dialedDigits.append(pasted)
                updateDialedNumberDisplay()
                Toast.makeText(this, "Pasted number", Toast.LENGTH_SHORT).show()
            }
            true
        }

        binding.btnBackspace.setOnClickListener {
            if (dialedDigits.isNotEmpty()) {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                dialedDigits.deleteCharAt(dialedDigits.length - 1)
                updateDialedNumberDisplay()
            }
        }
        binding.btnBackspace.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            dialedDigits.clear()
            updateDialedNumberDisplay()
            true
        }

        binding.btnAddDialedToContact.setOnClickListener {
            val num = dialedDigits.toString().trim()
            if (num.isNotEmpty()) openSystemAddContactIntent(num)
        }

        binding.btnQuickLookup.setOnClickListener {
            val num = dialedDigits.toString().trim()
            if (num.isEmpty()) {
                switchToTab(4)
            } else {
                showNumberActionSheet(num, ScamGuardInCallService.getContactName(this, num))
            }
        }

        binding.btnMakeCall.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val numberToCall = dialedDigits.toString().trim()
            if (numberToCall.isEmpty()) {
                Toast.makeText(this, "Enter a phone number to call", Toast.LENGTH_SHORT).show()
            } else {
                placeOutgoingCall(numberToCall)
            }
        }
    }

    private fun updateDialedNumberDisplay() {
        val numberStr = dialedDigits.toString()
        binding.tvDialedNumber.text = numberStr
        binding.btnAddDialedToContact.isVisible = numberStr.isNotEmpty()
        updateT9Suggestions(numberStr)

        val primaryColor = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorPrimary)
        val variantColor = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
        val successColor = ThemeManager.resolveColor(this, R.attr.sgSuccess)
        val errorColor = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorError)

        if (numberStr.length >= 3) {
            val savedName = ScamGuardInCallService.getContactName(this, numberStr)
            if (savedName != null) {
                binding.tvMatchedContact.text = "$savedName • Saved Contact"
                binding.tvMatchedContact.setTextColor(successColor)
                binding.ivMatchedStatusIcon.setImageResource(R.drawable.ic_check_circle)
                binding.ivMatchedStatusIcon.imageTintList = ColorStateList.valueOf(successColor)
                binding.btnAddDialedToContact.isVisible = false
            } else {
                val rep = ScamIntelligenceRepo.lookupNumber(this, numberStr)
                if (rep.reportCount > 0 || rep.isBlocked) {
                    binding.tvMatchedContact.text =
                        "Spam alert: ${rep.identifiedName} (${rep.reportCount} reports)"
                    binding.tvMatchedContact.setTextColor(errorColor)
                    binding.ivMatchedStatusIcon.setImageResource(R.drawable.ic_shield_alert)
                    binding.ivMatchedStatusIcon.imageTintList = ColorStateList.valueOf(errorColor)
                } else {
                    binding.tvMatchedContact.text = "Tap shield to inspect Caller ID"
                    binding.tvMatchedContact.setTextColor(variantColor)
                    binding.ivMatchedStatusIcon.setImageResource(R.drawable.ic_shield_check)
                    binding.ivMatchedStatusIcon.imageTintList = ColorStateList.valueOf(primaryColor)
                }
            }
        } else {
            binding.tvMatchedContact.text = "Enter a number to call or inspect Caller ID"
            binding.tvMatchedContact.setTextColor(variantColor)
            binding.ivMatchedStatusIcon.setImageResource(R.drawable.ic_shield_check)
            binding.ivMatchedStatusIcon.imageTintList = ColorStateList.valueOf(primaryColor)
        }
    }

    private fun updateT9Suggestions(rawInput: String) {
        val matches = CallLogGrouper.findT9Matches(rawInput, cachedContactsForT9)
        t9MatchesAdapter.submitList(matches)
        binding.rvT9Matches.isVisible = matches.isNotEmpty()
    }

    private fun placeOutgoingCall(phoneNumber: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestRuntimePermissionsIfNeeded()
            return
        }
        try {
            isAddingSecondCall = false
            binding.bannerReturnToCall.isVisible = false
            val uri = "tel:${Uri.encode(phoneNumber)}".toUri()
            val telecomManager = getSystemService(TELECOM_SERVICE) as TelecomManager
            telecomManager.placeCall(uri, Bundle())
        } catch (e: Exception) {
            Toast.makeText(this, "Unable to place call: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSmsComposer(phoneNumber: String) {
        runCatching {
            val smsIntent = Intent(Intent.ACTION_VIEW, "smsto:${Uri.encode(phoneNumber)}".toUri())
            startActivity(smsIntent)
        }.onFailure {
            Toast.makeText(this, "No SMS app available.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openSystemAddContactIntent(prefillNumber: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_INSERT).apply {
                type = ContactsContract.RawContacts.CONTENT_TYPE
                if (prefillNumber.isNotEmpty()) {
                    putExtra(ContactsContract.Intents.Insert.PHONE, prefillNumber)
                }
            }
            startActivity(intent)
        }.onFailure {
            Toast.makeText(this, "Contacts app is unavailable on this device.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openEditContactIntent(contactUri: Uri) {
        runCatching {
            val editIntent = Intent(Intent.ACTION_EDIT).apply {
                data = contactUri
                putExtra("finishActivityOnSaveCompleted", true)
            }
            startActivity(editIntent)
        }.onFailure {
            Toast.makeText(this, "Unable to open Contact Editor.", Toast.LENGTH_SHORT).show()
        }
    }

    // =========================================================================
    // 8. BOTTOM SHEETS: CALL HISTORY, NUMBER ACTIONS, FAVORITES, RECORDING PLAYER
    // =========================================================================
    private fun showCallHistorySheet(group: GroupedCallLogItem) {
        val sheetDialog = BottomSheetDialog(this)
        val hb = SheetCallHistoryBinding.inflate(layoutInflater)
        sheetDialog.setContentView(hb.root)

        val colors = ThemeManager.avatarColors(this, group.displayName)
        val initial = group.displayName.trim()
            .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
        hb.tvHistorySheetInitial.text = initial
        hb.tvHistorySheetInitial.setTextColor(colors.fgColor)
        hb.tvHistorySheetInitial.background = ThemeManager.circleDrawable(this, colors.bgColor)

        ContactPhotoLoader.loadAvatar(
            context = this,
            scope = lifecycleScope,
            photoImageView = hb.ivHistorySheetPhoto,
            fallbackView = hb.tvHistorySheetInitial,
            photoUri = group.photoUri,
            phoneNumber = group.primaryNumber
        )

        hb.tvHistorySheetName.text = group.displayName
        val countLabel = if (group.callCount == 1) "1 call" else "${group.callCount} calls"
        val totalDur = ThemeManager.formatDuration(group.totalDurationSec)
        hb.tvHistorySheetSubtitle.text = buildString {
            append(CallLogGrouper.formatPhoneDisplay(group.primaryNumber))
            append(" • ").append(countLabel)
            if (totalDur.isNotEmpty()) append(" • ").append(totalDur)
        }
        hb.tvHistorySheetLabel.text = "${group.sectionLabel} • Call Details"

        val callAccept = ThemeManager.resolveColor(this, R.attr.sgCallAccept)
        val rippleOnFilled = ThemeManager.resolveColor(this, R.attr.sgRippleOnFilled)
        hb.btnHistorySheetCall.background = ThemeManager.rippleRoundedDrawable(
            this,
            callAccept,
            999,
            rippleColor = rippleOnFilled
        )
        hb.btnHistorySheetCall.setOnClickListener {
            sheetDialog.dismiss()
            placeOutgoingCall(group.primaryNumber)
        }

        val historyAdapter = CallHistoryAdapter { rec ->
            sheetDialog.dismiss()
            showRecordingPlayerSheet(rec)
        }
        hb.rvHistoryEntries.layoutManager = LinearLayoutManager(this)
        hb.rvHistoryEntries.adapter = historyAdapter
        historyAdapter.submitList(group.entries)

        sheetDialog.show()
    }

    private fun showNumberActionSheet(phoneNumber: String, existingName: String?) {
        val rep = ScamIntelligenceRepo.lookupNumber(this, phoneNumber)
        val isFav = isContactFavorited(phoneNumber)
        val contactEditUri = ScamGuardInCallService.getContactEditUri(this, phoneNumber)
        val isSavedContact = (contactEditUri != null)

        val displayTitle = existingName?.takeIf { it.isNotBlank() && it != "Unknown" }
            ?: ScamGuardInCallService.getContactName(this, phoneNumber)
            ?: if (rep.identifiedName != "Unknown") rep.identifiedName else CallLogGrouper.formatPhoneDisplay(phoneNumber)

        val isScam = (rep.reportCount > 0 || rep.isBlocked) && !isSavedContact

        val sheetDialog = BottomSheetDialog(this)
        val ab = SheetNumberActionsBinding.inflate(layoutInflater)
        sheetDialog.setContentView(ab.root)

        val errContainer = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorErrorContainer)
        val errorColor = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorError)
        val successColor = ThemeManager.resolveColor(this, R.attr.sgSuccess)
        val starColor = ThemeManager.resolveColor(this, R.attr.sgFavoriteStar)
        val primaryColor = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorPrimary)

        if (isScam) {
            ab.tvActionSheetInitial.text = ""
            ab.tvActionSheetInitial.background = ThemeManager.circleDrawable(this, errContainer)
            ab.ivActionSheetAlert.isVisible = true
            ab.ivActionSheetPhoto.isVisible = false
        } else {
            val colors = ThemeManager.avatarColors(this, displayTitle)
            ab.tvActionSheetInitial.text = displayTitle.trim()
                .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
            ab.tvActionSheetInitial.setTextColor(colors.fgColor)
            ab.tvActionSheetInitial.background = ThemeManager.circleDrawable(this, colors.bgColor)
            ab.ivActionSheetAlert.isVisible = false
            ContactPhotoLoader.loadAvatar(
                context = this,
                scope = lifecycleScope,
                photoImageView = ab.ivActionSheetPhoto,
                fallbackView = ab.tvActionSheetInitial,
                photoUri = null,
                phoneNumber = phoneNumber
            )
        }

        ab.tvActionSheetName.text = displayTitle
        val formattedNum = CallLogGrouper.formatPhoneDisplay(phoneNumber)
        ab.tvActionSheetNumber.text = formattedNum
        ab.tvActionSheetNumber.isVisible = displayTitle != formattedNum

        if (rep.reportCount > 0 || rep.isBlocked) {
            ab.tvActionSheetSpamPill.isVisible = true
            ab.tvActionSheetSpamPill.background = ThemeManager.roundedDrawable(this, errContainer, 999)
            ab.tvActionSheetSpamPill.text = if (rep.isBlocked) {
                "Blocked • ${rep.category}"
            } else {
                "Reported by ${rep.reportCount} users • ${rep.category}"
            }
        }

        ab.ivQuickActionFavIcon.setImageResource(if (isFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline)
        ab.ivQuickActionFavIcon.imageTintList = ColorStateList.valueOf(if (isFav) starColor else primaryColor)
        ab.tvQuickActionFavLabel.text = if (isFav) "Favorited" else "Favorite"

        ab.btnQuickActionCall.setOnClickListener {
            sheetDialog.dismiss()
            placeOutgoingCall(phoneNumber)
        }
        ab.btnQuickActionSms.setOnClickListener {
            sheetDialog.dismiss()
            openSmsComposer(phoneNumber)
        }
        ab.btnQuickActionFav.setOnClickListener {
            sheetDialog.dismiss()
            val added = toggleContactFavorite(displayTitle, phoneNumber)
            Toast.makeText(
                this,
                if (added) "Added $displayTitle to Favorites" else "Removed from Favorites",
                Toast.LENGTH_SHORT
            ).show()
            refreshFavoritesStrip()
            if (currentTab == 2) loadRecentCallLogs(currentSearchQuery())
            if (currentTab == 3) loadSavedContacts(currentSearchQuery())
        }

        if (contactEditUri != null) {
            ab.ivActionContactIcon.setImageResource(R.drawable.ic_edit)
            ab.tvActionContactLabel.text = "Edit Contact"
            ab.rowActionContact.setOnClickListener {
                sheetDialog.dismiss()
                openEditContactIntent(contactEditUri)
            }
        } else {
            ab.ivActionContactIcon.setImageResource(R.drawable.ic_person_add)
            ab.tvActionContactLabel.text = "Add to Contacts"
            ab.rowActionContact.setOnClickListener {
                sheetDialog.dismiss()
                openSystemAddContactIntent(phoneNumber)
            }
        }

        ab.rowActionReport.setOnClickListener {
            sheetDialog.dismiss()
            showReportScamDialog(phoneNumber)
        }

        ab.tvActionBlockLabel.text = if (rep.isBlocked) "Unblock Number" else "Block Number (Auto-Reject)"
        ab.tvActionBlockLabel.setTextColor(if (rep.isBlocked) successColor else errorColor)
        ab.ivActionBlockIcon.setImageResource(if (rep.isBlocked) R.drawable.ic_shield_check else R.drawable.ic_block)
        ab.ivActionBlockIcon.imageTintList = ColorStateList.valueOf(if (rep.isBlocked) successColor else errorColor)
        ab.rowActionBlock.setOnClickListener {
            sheetDialog.dismiss()
            ScamIntelligenceRepo.setBlockedState(this, phoneNumber, !rep.isBlocked)
            Toast.makeText(
                this,
                if (!rep.isBlocked) "Blocked $formattedNum" else "Unblocked $formattedNum",
                Toast.LENGTH_SHORT
            ).show()
            if (currentTab == 2) loadRecentCallLogs(currentSearchQuery())
            if (currentTab == 4) refreshShieldDatabaseList()
        }

        sheetDialog.show()
    }

    private fun showAddFavoritePickerDialog() {
        val sheetDialog = BottomSheetDialog(this)
        val fb = SheetManageFavoritesBinding.inflate(layoutInflater)
        sheetDialog.setContentView(fb.root)

        var allRows = emptyList<ManageFavoriteRow>()
        lateinit var adapter: ManageFavoritesAdapter
        adapter = ManageFavoritesAdapter(lifecycleScope) { clicked ->
            val nowFav = toggleContactFavorite(clicked.name, clicked.number)
            allRows = allRows.map {
                if (it.normalizedNumber == clicked.normalizedNumber) it.copy(isFavorite = nowFav) else it
            }
            val q = fb.etSearchFavSheet.text?.toString()?.trim().orEmpty()
            val shown = filterManageFavoriteRows(allRows, q)
            fb.tvFavSheetEmpty.isVisible = shown.isEmpty()
            adapter.submitList(shown)
            refreshFavoritesStrip()
            if (currentTab == 2) loadRecentCallLogs(currentSearchQuery())
            if (currentTab == 3) loadSavedContacts(currentSearchQuery())
        }

        fb.rvManageFavorites.layoutManager = LinearLayoutManager(this)
        fb.rvManageFavorites.adapter = adapter
        fb.btnFavSheetDone.setOnClickListener { sheetDialog.dismiss() }
        fb.btnClearFavSearch.setOnClickListener { fb.etSearchFavSheet.setText("") }

        lifecycleScope.launch(Dispatchers.IO) {
            val contacts = queryAllContacts(accountFilter = null)
            val rows = contacts.map {
                ManageFavoriteRow(it.name, it.number, it.normalizedNumber, it.photoUri, it.isFavorite)
            }
            withContext(Dispatchers.Main.immediate) {
                if (!sheetDialog.isShowing) return@withContext
                allRows = rows
                fb.tvFavSheetEmpty.isVisible = rows.isEmpty()
                adapter.submitList(rows)
            }
        }

        fb.etSearchFavSheet.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                fb.btnClearFavSearch.isVisible = q.isNotEmpty()
                val shown = filterManageFavoriteRows(allRows, q)
                fb.tvFavSheetEmpty.isVisible = shown.isEmpty()
                adapter.submitList(shown)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        sheetDialog.show()
    }

    private fun filterManageFavoriteRows(rows: List<ManageFavoriteRow>, query: String): List<ManageFavoriteRow> {
        if (query.isEmpty()) return rows
        return rows.filter {
            it.name.contains(query, ignoreCase = true) || it.number.contains(query)
        }
    }

    private fun showRecordingPlayerSheet(rec: CallRecordingItem) {
        val file = rec.file
        if (!file.exists() || !file.canRead() || file.length() <= 256L) {
            Toast.makeText(this, "Recording file is missing or corrupted. Removing entry.", Toast.LENGTH_LONG).show()
            ScamIntelligenceRepo.deleteRecording(this, file)
            loadRecentCallLogs(currentSearchQuery())
            return
        }

        val sheetDialog = BottomSheetDialog(this)
        val rb = SheetRecordingPlayerBinding.inflate(layoutInflater)
        sheetDialog.setContentView(rb.root)

        rb.tvRecPlayerName.text = rec.callerName
        rb.tvRecPlayerMeta.text = "${CallLogGrouper.formatPhoneDisplay(rec.phoneNumber)} • ${CallLogGrouper.formatFullTimestamp(this, rec.timestampMs)}"
        rb.seekBarRecording.max = max(1000, rec.durationMs.toInt())
        rb.seekBarRecording.progress = 0
        rb.tvRecElapsed.text = "00:00"
        rb.tvRecTotal.text = ThemeManager.formatDurationMs(rec.durationMs)

        var userSeeking = false

        val progressRunnable = object : Runnable {
            override fun run() {
                val mp = mediaPlayer
                if (mp != null && currentlyPlayingPath == file.absolutePath && sheetDialog.isShowing) {
                    runCatching {
                        if (mp.isPlaying && !userSeeking) {
                            val pos = mp.currentPosition
                            rb.seekBarRecording.progress = pos
                            rb.tvRecElapsed.text = ThemeManager.formatDurationMs(pos.toLong())
                        }
                        playbackHandler.postDelayed(this, 100L)
                    }
                }
            }
        }

        fun setPlayingUi(playing: Boolean, replay: Boolean = false) {
            rb.btnRecPlayPause.text = when {
                playing -> "Pause"
                replay -> "Replay"
                else -> "Play"
            }
            rb.btnRecPlayPause.setIconResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        }

        fun startOrResumeAudio() {
            val mp = mediaPlayer
            if (mp != null && currentlyPlayingPath == file.absolutePath && isPlaybackPaused) {
                runCatching {
                    mp.start()
                    isPlaybackPaused = false
                    setPlayingUi(playing = true)
                    playbackHandler.post(progressRunnable)
                    return
                }
            }

            stopRecordingPlayback()
            runCatching {
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                am.mode = AudioManager.MODE_NORMAL
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    prepare()
                }
                val actualDuration = max(1000, player.duration)
                rb.seekBarRecording.max = actualDuration
                rb.tvRecTotal.text = ThemeManager.formatDurationMs(actualDuration.toLong())

                player.setOnCompletionListener {
                    isPlaybackPaused = true
                    rb.seekBarRecording.progress = rb.seekBarRecording.max
                    rb.tvRecElapsed.text = ThemeManager.formatDurationMs(actualDuration.toLong())
                    setPlayingUi(playing = false, replay = true)
                    runCatching { player.seekTo(0) }
                }

                player.start()
                mediaPlayer = player
                currentlyPlayingPath = file.absolutePath
                isPlaybackPaused = false
                setPlayingUi(playing = true)
                playbackHandler.post(progressRunnable)
            }.onFailure { e ->
                Toast.makeText(this, "Unable to play recording: ${e.localizedMessage ?: "Error"}", Toast.LENGTH_LONG).show()
            }
        }

        rb.btnRecPlayPause.setOnClickListener {
            val mp = mediaPlayer
            if (mp != null && currentlyPlayingPath == file.absolutePath && mp.isPlaying) {
                mp.pause()
                isPlaybackPaused = true
                setPlayingUi(playing = false)
            } else {
                startOrResumeAudio()
            }
        }

        rb.seekBarRecording.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) rb.tvRecElapsed.text = ThemeManager.formatDurationMs(progress.toLong())
            }
            override fun onStartTrackingTouch(bar: SeekBar?) { userSeeking = true }
            override fun onStopTrackingTouch(bar: SeekBar?) {
                userSeeking = false
                runCatching { mediaPlayer?.seekTo(bar?.progress ?: 0) }
            }
        })

        rb.btnRecCallBack.setOnClickListener {
            sheetDialog.dismiss()
            placeOutgoingCall(rec.phoneNumber)
        }
        rb.btnRecDelete.setOnClickListener {
            stopRecordingPlayback()
            ScamIntelligenceRepo.deleteRecording(this, file)
            sheetDialog.dismiss()
            Toast.makeText(this, "Recording deleted", Toast.LENGTH_SHORT).show()
            loadRecentCallLogs(currentSearchQuery())
        }

        sheetDialog.setOnDismissListener { stopRecordingPlayback() }
        sheetDialog.show()
        startOrResumeAudio()
    }

    private fun stopRecordingPlayback() {
        playbackHandler.removeCallbacksAndMessages(null)
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        currentlyPlayingPath = null
        isPlaybackPaused = false
    }

    // =========================================================================
    // 9. SCAMGUARD HUB (SCAM ID + LIVE TRANSCRIBER)
    // =========================================================================
    private fun setupScamGuardHub() {
        binding.toggleScamGuardHub.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            when (checkedId) {
                binding.btnHubScamId.id -> switchToTab(4)
                binding.btnHubTranscriber.id -> switchToTab(5)
            }
        }

        binding.btnOpenReportDialog.setOnClickListener { showReportScamDialog("") }

        binding.btnClearTranscripts.setOnClickListener {
            AsrSessionManager.clearHistory()
            submitTranscriptHistory()
            binding.tvLivePartialStream.text = "Transcript history cleared. Ready for offline ASR."
        }

        refreshTranscripterLanguageButton(AsrSessionManager.state.value)
        binding.btnTranscripterLang.setOnClickListener {
            val asrState = AsrSessionManager.state.value
            if (ScamGuardInCallService.hasLiveCall() || (asrState.isRunning && asrState.isAutoLanguageMode)) {
                val activePair = AsrLanguage.getCallPair(this)
                Toast.makeText(
                    this,
                    "Calls auto-switch within ${activePair.displayLabel}. Manual selection applies off-call.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            val languages = AsrLanguage.entries
            val labels = languages.map { lang ->
                val status = if (AsrLanguage.isAvailable(this, lang)) "Ready" else "Missing file"
                "${lang.displayName} (${lang.code}) — $status"
            }.toTypedArray()

            MaterialAlertDialogBuilder(this)
                .setTitle("Manual Off-Call ASR Language")
                .setItems(labels) { _, which ->
                    val chosen = languages[which]
                    AsrLanguage.setSelected(this, chosen)
                    val pair = AsrLanguage.getCallPair(this)
                    refreshTranscripterLanguageButton(AsrSessionManager.state.value)
                    refreshCallPairButton(AsrSessionManager.state.value)
                    val msg = if (AsrLanguage.isAvailable(this, chosen)) {
                        "Off-call: ${chosen.displayName} • Calls pair: ${pair.displayLabel}"
                    } else {
                        "${chosen.displayName} model not found; using English fallback."
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        refreshCallPairButton(AsrSessionManager.state.value)
        binding.btnTranscripterMode.setOnClickListener {
            Toast.makeText(
                this,
                "Calls auto-lock to EN+ML or EN+HI using on-device Whisper Base LID.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun refreshProtectionHero() {
        val isDialer = isDefaultDialerHeld()
        val hasPerms = getMissingRuntimePermissions().isEmpty()
        val shizukuGranted = ShizukuAudioManager.hasShizukuPermission()
        val modelsReady = AsrLanguage.isAvailable(this, AsrLanguage.ENGLISH)

        val successBg = ThemeManager.resolveColor(this, R.attr.sgSuccessContainer)
        val successFg = ThemeManager.resolveColor(this, R.attr.sgOnSuccessContainer)
        val successIcon = ThemeManager.resolveColor(this, R.attr.sgSuccess)
        val warnBg = ThemeManager.resolveColor(this, R.attr.sgWarningContainer)
        val warnFg = ThemeManager.resolveColor(this, R.attr.sgOnWarningContainer)
        val errBg = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorErrorContainer)
        val errFg = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorOnErrorContainer)

        val fullyProtected = isDialer && hasPerms
        binding.frameShieldHeroIcon.background = ThemeManager.circleDrawable(this, if (fullyProtected) successBg else warnBg)
        binding.ivShieldHeroIcon.setImageResource(if (fullyProtected) R.drawable.ic_shield_check else R.drawable.ic_shield_alert)
        binding.ivShieldHeroIcon.imageTintList = ColorStateList.valueOf(if (fullyProtected) successIcon else warnFg)
        binding.tvProtectionHeroTitle.text = if (fullyProtected) "Protection Active" else "Setup Recommended"
        binding.tvProtectionHeroSubtitle.text = if (fullyProtected) {
            "Offline Caller ID & real-time AI shield ready"
        } else {
            "Enable Default Phone role & permissions for full protection"
        }

        binding.pillStatusDialer.text = if (isDialer) "Dialer: On" else "Dialer: Off"
        binding.pillStatusDialer.setTextColor(if (isDialer) successFg else warnFg)
        binding.pillStatusDialer.background = ThemeManager.roundedDrawable(this, if (isDialer) successBg else warnBg, 999)

        binding.pillStatusAi.text = if (modelsReady) "AI: Ready" else "AI: Missing"
        binding.pillStatusAi.setTextColor(if (modelsReady) successFg else errFg)
        binding.pillStatusAi.background = ThemeManager.roundedDrawable(this, if (modelsReady) successBg else errBg, 999)

        binding.pillStatusShizuku.text = if (shizukuGranted) "Shizuku: On" else "Shizuku: Off"
        binding.pillStatusShizuku.setTextColor(if (shizukuGranted) successFg else warnFg)
        binding.pillStatusShizuku.background = ThemeManager.roundedDrawable(this, if (shizukuGranted) successBg else warnBg, 999)
    }

    private fun updateShieldLookupCard(query: String) {
        if (query.isBlank()) {
            binding.tvShieldLookupResult.text =
                "Search any number in the top bar to inspect spam risk, or tap a flagged entry below."
            return
        }
        val rep = ScamIntelligenceRepo.lookupNumber(this, query)
        val statusStr = if (rep.isBlocked) "Blocked" else "Active"
        binding.tvShieldLookupResult.text =
            "Caller ID Lookup: ${CallLogGrouper.formatPhoneDisplay(query)}\n" +
                "Identity: ${rep.identifiedName}\n" +
                "Category: ${rep.category}\n" +
                "Reports: ${rep.reportCount} • Status: $statusStr"
    }

    private fun refreshShieldDatabaseList() {
        val sampleNumbers = mutableListOf("9876543210", "7935417825", "9999888877", "8888777766")
        for (blocked in ScamIntelligenceRepo.getBlockedNumbers(this)) {
            if (!sampleNumbers.contains(blocked)) sampleNumbers.add(0, blocked)
        }
        val rows = sampleNumbers.map { num ->
            ShieldNumberRow(num, ScamIntelligenceRepo.lookupNumber(this, num))
        }
        binding.tvShieldListHeader.text = "Flagged & Blocked (${rows.size})"
        shieldAdapter.submitList(rows)
    }

    private fun showReportScamDialog(prefillNumber: String) {
        val db = DialogReportScamBinding.inflate(layoutInflater)
        db.etReportNumber.setText(prefillNumber)

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(db.root)
            .create()

        db.btnReportCancel.setOnClickListener { dialog.dismiss() }
        db.btnReportSaveTag.setOnClickListener {
            val num = db.etReportNumber.text?.toString()?.trim().orEmpty()
            val name = db.etReportNameTag.text?.toString()?.trim().orEmpty()
            val cat = db.etReportCategory.text?.toString()?.trim().orEmpty()
            if (num.isEmpty()) {
                Toast.makeText(this, "Enter a phone number", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ScamIntelligenceRepo.reportAndTagNumber(this, num, name, cat, alsoBlock = false)
            Toast.makeText(this, "Caller ID tag saved!", Toast.LENGTH_SHORT).show()
            loadRecentCallLogs(currentSearchQuery())
            refreshShieldDatabaseList()
            dialog.dismiss()
        }
        db.btnReportAndBlock.setOnClickListener {
            val num = db.etReportNumber.text?.toString()?.trim().orEmpty()
            val name = db.etReportNameTag.text?.toString()?.trim().orEmpty()
            val cat = db.etReportCategory.text?.toString()?.trim().orEmpty()
            if (num.isEmpty()) {
                Toast.makeText(this, "Enter a phone number", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ScamIntelligenceRepo.reportAndTagNumber(this, num, name, cat, alsoBlock = true)
            Toast.makeText(this, "Number reported & blocked!", Toast.LENGTH_LONG).show()
            loadRecentCallLogs(currentSearchQuery())
            refreshShieldDatabaseList()
            dialog.dismiss()
        }
        dialog.show()
    }

    // =========================================================================
    // 10. LIVE TRANSCRIBER DIAGNOSTICS & ASR OBSERVER
    // =========================================================================
    private fun submitTranscriptHistory() {
        val list = AsrSessionManager.history.value
        transcriptAdapter.submitList(list)
        binding.tvTranscriptsEmpty.isVisible = list.isEmpty()
    }

    private fun setupAsrDiagnosticsAndObserver() {
        runCatching {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        }

        binding.tvShizukuStatus.setOnClickListener {
            when {
                ShizukuAudioManager.hasShizukuPermission() -> {
                    Toast.makeText(
                        this,
                        "Shizuku is active! Earpiece & Speaker VOICE_DOWNLINK capture is ready.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                ShizukuAudioManager.isShizukuAvailable() -> {
                    ShizukuAudioManager.requestShizukuPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                }
                else -> showShizukuSetupDialog()
            }
        }

        binding.btnRequestShizukuPermission.setOnClickListener {
            if (!ShizukuAudioManager.isShizukuAvailable()) {
                showShizukuSetupDialog()
                refreshShizukuStatusUi()
                return@setOnClickListener
            }
            ShizukuAudioManager.requestShizukuPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        }

        binding.btnToggleAsrSelfTest.setOnClickListener {
            if (selfTestAsrPipeline.isRunning()) {
                selfTestAsrPipeline.stop("mic-test")
                return@setOnClickListener
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, "Grant Microphone permission to test ASR.", Toast.LENGTH_SHORT).show()
                requestRuntimePermissionsIfNeeded()
                return@setOnClickListener
            }
            val hasActiveCall = ScamGuardInCallService.currentCall?.details?.state == Call.STATE_ACTIVE
            if (hasActiveCall) {
                Toast.makeText(this, "ASR is reserved for the active phone call right now.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            selfTestAsrPipeline.startMicSelfTest("mic-test")
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AsrSessionManager.history.collect {
                        if (_binding != null) submitTranscriptHistory()
                    }
                }
                launch {
                    AsrSessionManager.state.collect { asrState ->
                        val b = _binding ?: return@collect
                        val tierLabel = asrState.activeTier?.displayLabel ?: "Idle"
                        b.tvTranscripterCallState.text = if (asrState.isRunning) {
                            asrState.statusMessage
                        } else {
                            "Standby • Starts automatically on active call"
                        }
                        b.tvVoiceGateBadge.text = if (asrState.isRunning) tierLabel else "Offline ASR"

                        refreshCallPairButton(asrState)
                        refreshTranscripterLanguageButton(asrState)

                        val isSelfTesting = asrState.isRunning && selfTestAsrPipeline.isSelfTestActive()
                        b.btnToggleAsrSelfTest.text = if (isSelfTesting) "Stop Mic Test" else "Start Mic Test"
                        b.btnToggleAsrSelfTest.setIconResource(if (isSelfTesting) R.drawable.ic_stop else R.drawable.ic_mic)
                        val btnBg = ThemeManager.resolveColor(
                            this@MainActivity,
                            if (isSelfTesting) R.attr.sgCallReject else com.google.android.material.R.attr.colorPrimary
                        )
                        val btnFg = if (isSelfTesting) {
                            ContextCompat.getColor(this@MainActivity, R.color.sg_white)
                        } else {
                            ThemeManager.resolveColor(this@MainActivity, com.google.android.material.R.attr.colorOnPrimary)
                        }
                        b.btnToggleAsrSelfTest.backgroundTintList = ColorStateList.valueOf(btnBg)
                        b.btnToggleAsrSelfTest.setTextColor(btnFg)
                        b.btnToggleAsrSelfTest.iconTint = ColorStateList.valueOf(btnFg)

                        val rmsText = String.format(Locale.US, "%.4f", asrState.audioLevelRms)
                        val srcText = asrState.audioSourceLabel.ifBlank { tierLabel }
                        b.tvAsrSelfTestStatus.text = if (asrState.isRunning) {
                            "${asrState.statusMessage} • $srcText • RMS $rmsText • Sent ${asrState.chunksSent}/Gated ${asrState.chunksGated}"
                        } else {
                            "Status: ${asrState.statusMessage} • Mode: $tierLabel"
                        }

                        val manualLangName = AsrLanguage.getSelected(this@MainActivity).displayName
                        if (asrState.partialText.isNotBlank() || asrState.latestUtterance.isNotBlank()) {
                            val live = asrState.partialText.ifBlank { asrState.latestUtterance }
                            b.tvAsrSelfTestTranscript.text = live
                            b.tvLivePartialStream.text = live
                        } else if (!asrState.isRunning) {
                            b.tvAsrSelfTestTranscript.text =
                                "Off-call: $manualLangName • Calls auto-lock EN+ML or EN+HI."
                        } else if (asrState.isDetectingLanguage) {
                            b.tvAsrSelfTestTranscript.text =
                                "Listening… detecting caller language (Whisper Base)…"
                        } else {
                            b.tvAsrSelfTestTranscript.text =
                                "Listening… speak clearly in ${asrState.activeLanguageLabel.ifBlank { manualLangName }}."
                        }
                    }
                }
            }
        }
    }

    private fun refreshCallPairButton(asrState: AsrSessionManager.AsrUiState) {
        binding.btnTranscripterMode.text = if (asrState.isAutoLanguageMode && asrState.isRunning) {
            when {
                asrState.activeLanguageLabel.contains("EN+ML") -> "EN + ML"
                asrState.activeLanguageLabel.contains("EN+HI") -> "EN + HI"
                else -> "Auto EN+?"
            }
        } else {
            "Auto Pair LID"
        }
    }

    private fun refreshTranscripterLanguageButton(asrState: AsrSessionManager.AsrUiState) {
        if (ScamGuardInCallService.hasLiveCall() || (asrState.isRunning && asrState.isAutoLanguageMode)) {
            binding.btnTranscripterLang.text = when {
                asrState.isDetectingLanguage -> "Detecting…"
                asrState.activeLanguageLabel.isNotBlank() -> asrState.activeLanguageLabel
                else -> "Auto (Call)"
            }
            return
        }
        val selected = AsrLanguage.getSelected(this)
        val ready = AsrLanguage.isAvailable(this, selected)
        binding.btnTranscripterLang.text = if (ready) selected.displayName else "${selected.displayName} (fallback)"
    }

    private fun showShizukuSetupDialog() {
        val shizukuLaunchIntent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("Enable Live Call Audio (Earpiece + Speaker)")
            .setMessage(
                "Android mutes normal microphone access during cellular calls.\n\n" +
                    "To capture live caller audio in both earpiece and speaker without root:\n" +
                    "1. Install & open the Shizuku app.\n" +
                    "2. Enable Developer Options → Wireless Debugging.\n" +
                    "3. Tap \"Start via Wireless Debugging\" inside Shizuku.\n" +
                    "4. Return here and tap \"Grant Shizuku\"."
            )
            .setNegativeButton("Close", null)

        if (shizukuLaunchIntent != null) {
            builder.setPositiveButton("Open Shizuku") { _, _ ->
                runCatching { startActivity(shizukuLaunchIntent) }
            }
        }
        builder.show()
    }

    private fun refreshShizukuStatusUi() {
        val available = ShizukuAudioManager.isShizukuAvailable()
        val granted = ShizukuAudioManager.hasShizukuPermission()
        val successBg = ThemeManager.resolveColor(this, R.attr.sgSuccessContainer)
        val successFg = ThemeManager.resolveColor(this, R.attr.sgOnSuccessContainer)
        val warnBg = ThemeManager.resolveColor(this, R.attr.sgWarningContainer)
        val warnFg = ThemeManager.resolveColor(this, R.attr.sgOnWarningContainer)
        val errBg = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorErrorContainer)
        val errFg = ThemeManager.resolveColor(this, com.google.android.material.R.attr.colorOnErrorContainer)

        when {
            granted -> {
                binding.tvShizukuStatus.text = "Shizuku: Ready"
                binding.tvShizukuStatus.setTextColor(successFg)
                binding.tvShizukuStatus.background = ThemeManager.roundedDrawable(this, successBg, 999)
                binding.btnRequestShizukuPermission.isVisible = false
            }
            available -> {
                binding.tvShizukuStatus.text = "Permission Needed"
                binding.tvShizukuStatus.setTextColor(warnFg)
                binding.tvShizukuStatus.background = ThemeManager.roundedDrawable(this, warnBg, 999)
                binding.btnRequestShizukuPermission.isVisible = true
            }
            else -> {
                binding.tvShizukuStatus.text = "Shizuku: Off"
                binding.tvShizukuStatus.setTextColor(errFg)
                binding.tvShizukuStatus.background = ThemeManager.roundedDrawable(this, errBg, 999)
                binding.btnRequestShizukuPermission.isVisible = false
            }
        }
        refreshProtectionHero()
    }
}
