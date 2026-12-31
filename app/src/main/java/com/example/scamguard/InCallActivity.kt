@file:Suppress("SpellCheckingInspection")

package com.example.scamguard

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.scamguard.asr.AsrSessionManager
import com.example.scamguard.databinding.ActivityInCallBinding
import com.example.scamguard.databinding.DialogCustomSmsBinding
import com.example.scamguard.databinding.DialogSmsReplyBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.util.Locale

private enum class CallerVisualTier {
    SAFE, UNKNOWN, SUSPICIOUS, SCAM
}

/**
 * Isolated lock-screen incoming & active call interface.
 *
 * Configured with its own taskAffinity, singleInstance launchMode, excludeFromRecents,
 * and autoRemoveFromRecents so MainActivity is NEVER exposed on the lock screen during
 * or after attending, rejecting, or missing a call.
 */
@SuppressLint("ClickableViewAccessibility")
class InCallActivity : AppCompatActivity() {

    private var _binding: ActivityInCallBinding? = null
    private val binding get() = _binding!!

    private var isSpeakerOn = false
    private var isMuted = false
    private var isOnHold = false
    private var isDtmfPadVisible = false
    private var isRecordEnabled = false
    private var lastCallState: Int = Call.STATE_NEW
    private var lastCallerNumber: String = ""
    private var lastVisualTier: CallerVisualTier? = null
    private val dtmfDigitsTyped = StringBuilder()

    // Ringing pulse & avatar resize animators (strictly cancelled in onStop / onDestroy)
    private var ringPulseAnimator1: AnimatorSet? = null
    private var ringPulseAnimator2: AnimatorSet? = null
    private var avatarSizeAnimator: ValueAnimator? = null
    private var activeCallStateIsRinging = false
    private val hintShimmerRunnable = Runnable {
        if (_binding != null && activeCallStateIsRinging) {
            binding.swipeCallSlider.playHintShimmer()
        }
    }

    private val timerHandler = Handler(Looper.getMainLooper())
    private var callStartTimeMs = 0L
    private var isCallTimerRunning = false
    private var pendingSmsMessage: String? = null

    private val callUiListener: (
        state: Int,
        phoneNumber: String,
        contactName: String?,
        reputation: CallerReputation,
        isIncoming: Boolean,
        isSpeakerActive: Boolean,
        isMicMuted: Boolean,
        isCallOnHold: Boolean,
        connectTimeMillis: Long,
        callCount: Int,
        canMergeConference: Boolean,
        isRecording: Boolean
    ) -> Unit = {
            state,
            number,
            contactName,
            reputation,
            isIncoming,
            speakerActive,
            micMuted,
            callOnHold,
            connectTimeMs,
            callCount,
            canMergeConference,
            isRecording ->
        runOnUiThread {
            if (_binding == null || isDestroyed) return@runOnUiThread
            updateCallScreenUi(
                state = state,
                phoneNumber = number,
                contactName = contactName,
                reputation = reputation,
                isIncoming = isIncoming,
                speakerActive = speakerActive,
                micMuted = micMuted,
                callOnHold = callOnHold,
                connectTimeMs = connectTimeMs,
                callCount = callCount,
                canMergeConference = canMergeConference,
                isRecording = isRecording
            )
        }
    }

    private val smsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingSmsMessage
        pendingSmsMessage = null
        if (granted && !pending.isNullOrBlank()) {
            sendSmsAndDeclineIncomingCall(pending)
        } else if (!granted) {
            Toast.makeText(this, "SMS permission is required to send quick replies.", Toast.LENGTH_SHORT).show()
        }
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            handleRecordOptionClicked()
        } else {
            Toast.makeText(this, "Grant Microphone permission to record calls.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setInheritShowWhenLocked(false)
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        if (!ScamGuardInCallService.hasLiveCall()) {
            dismissCallUiSafely()
            return
        }

        applyDarkAtmosphericEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        _binding = ActivityInCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyCutoutAndSystemBarInsets()
        applyStaticGlassShapes()
        setupControls()
        observeAsrState()
        registerBackBehavior()

        ScamGuardInCallService.onCallUiUpdate = callUiListener
        syncWithCurrentCall()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        if (!ScamGuardInCallService.hasLiveCall()) {
            dismissCallUiSafely()
            return
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        _binding?.swipeCallSlider?.resetSlider()
        syncWithCurrentCall()
    }

    override fun onStart() {
        super.onStart()
        if (!ScamGuardInCallService.hasLiveCall()) {
            dismissCallUiSafely()
            return
        }
        ScamGuardInCallService.setInCallActivityVisibility(true)
    }

    override fun onResume() {
        super.onResume()
        if (!ScamGuardInCallService.hasLiveCall()) {
            dismissCallUiSafely()
            return
        }
        ScamGuardInCallService.setInCallActivityVisibility(true)
        syncWithCurrentCall()
        if (activeCallStateIsRinging) {
            startAvatarPulseRings()
            binding.swipeCallSlider.startIdleAnimations()
            binding.swipeCallSlider.removeCallbacks(hintShimmerRunnable)
            binding.swipeCallSlider.postDelayed(hintShimmerRunnable, 350L)
        }
    }

    override fun onStop() {
        super.onStop()
        stopAllUiAnimators()
        ScamGuardInCallService.setInCallActivityVisibility(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAllUiAnimators()
        ScamGuardInCallService.setInCallActivityVisibility(false)
        stopCallTimer()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (ScamGuardInCallService.onCallUiUpdate === callUiListener) {
            ScamGuardInCallService.onCallUiUpdate = null
        }
        _binding = null
    }

    private fun applyDarkAtmosphericEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun applyCutoutAndSystemBarInsets() {
        val topExtraPx = ThemeManager.dp(this, 24)
        ViewCompat.setOnApplyWindowInsetsListener(binding.layoutActiveCallScreen) { root, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val safeTop = maxOf(bars.top, cutout.top)

            // Guarantee generous clearance below status bar, punch-holes, and live capsule pills.
            binding.zoneTopStatus.setPadding(
                binding.zoneTopStatus.paddingLeft,
                safeTop + topExtraPx,
                binding.zoneTopStatus.paddingRight,
                binding.zoneTopStatus.paddingBottom
            )

            // Safe baseline bottom inset; slider & end-call keep their preserved marginBottom above it.
            root.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.layoutActiveCallScreen)
    }

    private fun isDeviceLocked(): Boolean {
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        return km.isKeyguardLocked
    }

    private fun registerBackBehavior() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!ScamGuardInCallService.hasLiveCall()) {
                    dismissCallUiSafely()
                } else {
                    // Never navigate to MainActivity on Back; return to lock screen / previous app.
                    moveTaskToBack(true)
                }
            }
        })
    }

    private fun dismissCallUiSafely() {
        stopAllUiAnimators()
        stopCallTimer()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setShowWhenLocked(false)
        setTurnScreenOn(false)
        if (!isFinishing && !isDestroyed) {
            finishAndRemoveTask()
        }
    }

    private fun applyStaticGlassShapes() {
        val glassFill = ContextCompat.getColor(this, R.color.sg_incall_glass_fill)
        val glassBorder = ContextCompat.getColor(this, R.color.sg_incall_glass_border)
        val pillSafeBg = ContextCompat.getColor(this, R.color.sg_incall_pill_safe_bg)
        val pillWarnBg = ContextCompat.getColor(this, R.color.sg_incall_pill_suspicious_bg)
        val pillWarnBorder = ContextCompat.getColor(this, R.color.sg_incall_pill_suspicious_border)
        val pillScamBg = ContextCompat.getColor(this, R.color.sg_incall_pill_scam_bg)
        val pillScamBorder = ContextCompat.getColor(this, R.color.sg_incall_pill_scam_border)
        val callReject = ContextCompat.getColor(this, R.color.sg_incall_decline)
        val rippleOnFilled = ContextCompat.getColor(this, R.color.sg_ripple_on_filled)

        binding.tvAsrTierBadge.background = ThemeManager.roundedDrawable(this, pillSafeBg, 999)
        binding.btnAsrRedetectLang.background = ThemeManager.rippleRoundedDrawable(this, pillSafeBg, 999)
        binding.tvAsrEarpieceWarning.background = ThemeManager.roundedDrawable(
            this,
            pillWarnBg,
            10,
            strokeColor = pillWarnBorder,
            strokeWidthDp = 1
        )
        binding.tvRecordingIndicator.background = ThemeManager.roundedDrawable(
            this,
            pillScamBg,
            999,
            strokeColor = pillScamBorder,
            strokeWidthDp = 1
        )
        binding.btnReplyWithSms.background = ThemeManager.rippleRoundedDrawable(
            this,
            glassFill,
            999,
            strokeColor = glassBorder,
            strokeWidthDp = 1
        )
        binding.btnEndCall.background = ThemeManager.rippleRoundedDrawable(
            this,
            callReject,
            999,
            rippleColor = rippleOnFilled
        )
    }

    private fun setupControls() {
        binding.swipeCallSlider.onAnswer = {
            ScamGuardInCallService.answerCall()
        }
        binding.swipeCallSlider.onDecline = {
            ScamGuardInCallService.rejectCall()
            dismissCallUiSafely()
        }

        binding.cardActiveCallAsr.setOnClickListener {
            if (isDeviceLocked()) {
                Toast.makeText(this, "Unlock device to open Live Transcriber.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            openMainActivityUnlocked(tabIndex = 5)
        }

        var touchStartY = 0f
        var smsSheetTriggered = false
        val liftPx = ThemeManager.dp(this, 6).toFloat()
        val triggerPx = ThemeManager.dp(this, 24)
        binding.btnReplyWithSms.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartY = event.rawY
                    smsSheetTriggered = false
                    v.animate().translationY(-liftPx).setDuration(100).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = touchStartY - event.rawY
                    if (deltaY > triggerPx && !smsSheetTriggered) {
                        smsSheetTriggered = true
                        v.animate().translationY(0f).setDuration(100).start()
                        showSmsReplySheet()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().translationY(0f).setDuration(120).start()
                    if (!smsSheetTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                        showSmsReplySheet()
                    }
                    true
                }
                else -> false
            }
        }

        binding.btnEndCall.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            ScamGuardInCallService.endCall()
            if (!ScamGuardInCallService.hasLiveCall()) {
                dismissCallUiSafely()
            }
        }

        binding.btnToggleSpeaker.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            ScamGuardInCallService.toggleSpeakerphone()
        }

        binding.btnToggleMute.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            ScamGuardInCallService.toggleMute()
        }

        binding.btnToggleRecord.setOnClickListener {
            if (!isRecordEnabled) {
                Toast.makeText(
                    this,
                    "Recording becomes available once the call is answered.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            handleRecordOptionClicked()
        }

        binding.btnToggleHold.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            ScamGuardInCallService.toggleHold(!isOnHold)
        }

        binding.btnInCallKeypad.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            isDtmfPadVisible = !isDtmfPadVisible
            binding.layoutInCallDtmfPad.isVisible = isDtmfPadVisible
            applyAudioAndHoldButtonsState(isSpeakerOn, isMuted, isOnHold, isRecordEnabled)
        }

        binding.btnCloseDtmfPad.setOnClickListener {
            isDtmfPadVisible = false
            binding.layoutInCallDtmfPad.isVisible = false
            applyAudioAndHoldButtonsState(isSpeakerOn, isMuted, isOnHold, isRecordEnabled)
        }

        binding.btnActiveAddCall.setOnClickListener {
            if (isDeviceLocked()) {
                Toast.makeText(this, "Unlock device to add another call.", Toast.LENGTH_SHORT).show()
            } else {
                openMainActivityUnlocked(tabIndex = 1)
            }
        }

        binding.btnAsrRedetectLang.setOnClickListener {
            ScamGuardInCallService.requestAsrLanguageRedetect()
            Toast.makeText(this, "Re-checking caller language…", Toast.LENGTH_SHORT).show()
        }

        binding.btnMergeCalls.setOnClickListener {
            ScamGuardInCallService.mergeActiveCalls { _, message ->
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }

        val dtmfBg = ContextCompat.getColor(this, R.color.sg_incall_glass_fill)
        val dtmfMap = mapOf(
            binding.dtmf0 to '0', binding.dtmf1 to '1', binding.dtmf2 to '2',
            binding.dtmf3 to '3', binding.dtmf4 to '4', binding.dtmf5 to '5',
            binding.dtmf6 to '6', binding.dtmf7 to '7', binding.dtmf8 to '8',
            binding.dtmf9 to '9', binding.dtmfStar to '*', binding.dtmfHash to '#'
        )

        for ((dtmfView, toneChar) in dtmfMap) {
            dtmfView.background = ThemeManager.rippleRoundedDrawable(this, dtmfBg, 14)
            dtmfView.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                dtmfDigitsTyped.append(toneChar)
                binding.tvDtmfTyped.text = dtmfDigitsTyped.toString()
                ScamGuardInCallService.sendDtmfKey(toneChar)
            }
        }
    }

    private fun observeAsrState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AsrSessionManager.state.collect { asrState ->
                    val b = _binding ?: return@collect
                    val shortTierLabel = when (asrState.activeTier) {
                        com.example.scamguard.asr.CaptureTier.SHIZUKU_DOWNLINK -> "Downlink"
                        com.example.scamguard.asr.CaptureTier.ACCESSIBILITY_RECOG -> "Voice"
                        com.example.scamguard.asr.CaptureTier.STANDARD_SPEAKER_MIC -> "Mic"
                        null -> "Idle"
                    }
                    val langSuffix = when {
                        asrState.isDetectingLanguage -> " • Detecting…"
                        asrState.activeLanguageLabel.isNotBlank() -> " • ${asrState.activeLanguageLabel}"
                        else -> ""
                    }
                    b.tvAsrTierBadge.text = if (asrState.isRunning) {
                        "$shortTierLabel$langSuffix"
                    } else {
                        "ASR: Idle"
                    }
                    b.btnAsrRedetectLang.isVisible =
                        asrState.isRunning && asrState.isAutoLanguageMode && !asrState.isDetectingLanguage

                    b.tvAsrStatusHint.text = if (asrState.isRunning) {
                        if (asrState.isDetectingLanguage) {
                            "LID…"
                        } else {
                            "RMS ${String.format(Locale.US, "%.3f", asrState.audioLevelRms)}"
                        }
                    } else {
                        asrState.statusMessage
                    }

                    val displayText = when {
                        asrState.partialText.isNotBlank() -> asrState.partialText
                        asrState.rollingWindow.isNotBlank() -> asrState.rollingWindow
                        asrState.latestUtterance.isNotBlank() -> asrState.latestUtterance
                        asrState.isRunning -> "Listening for caller speech…"
                        else -> "Offline ASR standby."
                    }

                    b.tvAsrLiveTranscript.text = displayText
                    b.scrollAsrLiveTranscript.post {
                        _binding?.scrollAsrLiveTranscript?.fullScroll(View.FOCUS_DOWN)
                    }

                    if (!asrState.earpieceWarning.isNullOrBlank()) {
                        b.tvAsrEarpieceWarning.isVisible = true
                        b.tvAsrEarpieceWarning.text = asrState.earpieceWarning
                    } else {
                        b.tvAsrEarpieceWarning.isVisible = false
                    }
                }
            }
        }
    }

    private fun openMainActivityUnlocked(tabIndex: Int) {
        if (isDeviceLocked()) return
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            putExtra(MainActivity.EXTRA_OPEN_TAB, tabIndex)
        }
        startActivity(intent)
    }

    private fun syncWithCurrentCall() {
        val activeCall = ScamGuardInCallService.currentCall
        if (activeCall == null || activeCall.details.state == Call.STATE_DISCONNECTED) {
            dismissCallUiSafely()
            return
        }

        val number = activeCall.details?.handle?.schemeSpecificPart ?: "Unknown"
        val contactName = ScamGuardInCallService.getContactName(this, number)
        val reputation = ScamIntelligenceRepo.lookupNumber(this, number)
        val isIncoming = (activeCall.details?.callDirection == Call.Details.DIRECTION_INCOMING) ||
            (activeCall.details.state == Call.STATE_RINGING)
        val state = activeCall.details.state

        updateCallScreenUi(
            state = state,
            phoneNumber = number,
            contactName = contactName,
            reputation = reputation,
            isIncoming = isIncoming,
            speakerActive = ScamGuardInCallService.isSpeakerOn,
            micMuted = ScamGuardInCallService.isMutedState,
            callOnHold = (state == Call.STATE_HOLDING),
            connectTimeMs = ScamGuardInCallService.getActiveCallConnectTimeMs(),
            callCount = ScamGuardInCallService.getCallCount(),
            canMergeConference = ScamGuardInCallService.canMergeCalls(),
            isRecording = ScamGuardInCallService.isRecordingCall
        )
    }

    private fun resolveVisualTier(
        contactName: String?,
        reputation: CallerReputation
    ): CallerVisualTier {
        val knownContact = !contactName.isNullOrBlank()
        return when {
            reputation.isBlocked || (!knownContact && reputation.riskLevel == RiskLevel.CRITICAL_SCAM) ->
                CallerVisualTier.SCAM
            !knownContact && (reputation.riskLevel == RiskLevel.SUSPICIOUS || reputation.reportCount > 0) ->
                CallerVisualTier.SUSPICIOUS
            knownContact || (reputation.identifiedName != "Unknown" && reputation.riskLevel == RiskLevel.SAFE) ->
                CallerVisualTier.SAFE
            else -> CallerVisualTier.UNKNOWN
        }
    }

    private fun applyThreatAtmosphere(
        tier: CallerVisualTier,
        contactName: String?,
        reputation: CallerReputation
    ) {
        val bgRes = when (tier) {
            CallerVisualTier.SAFE -> R.drawable.bg_incall_safe
            CallerVisualTier.UNKNOWN -> R.drawable.bg_incall_unknown
            CallerVisualTier.SUSPICIOUS -> R.drawable.bg_incall_suspicious
            CallerVisualTier.SCAM -> R.drawable.bg_incall_scam
        }
        if (lastVisualTier != tier) {
            binding.layoutActiveCallScreen.setBackgroundResource(bgRes)
            lastVisualTier = tier
        }

        val accentColor = ContextCompat.getColor(
            this,
            when (tier) {
                CallerVisualTier.SAFE -> R.color.sg_incall_accent_safe
                CallerVisualTier.UNKNOWN -> R.color.sg_incall_accent_unknown
                CallerVisualTier.SUSPICIOUS -> R.color.sg_incall_accent_suspicious
                CallerVisualTier.SCAM -> R.color.sg_incall_accent_scam
            }
        )
        val pillBgColor = ContextCompat.getColor(
            this,
            when (tier) {
                CallerVisualTier.SAFE -> R.color.sg_incall_pill_safe_bg
                CallerVisualTier.UNKNOWN -> R.color.sg_incall_pill_unknown_bg
                CallerVisualTier.SUSPICIOUS -> R.color.sg_incall_pill_suspicious_bg
                CallerVisualTier.SCAM -> R.color.sg_incall_pill_scam_bg
            }
        )
        val pillBorderColor = ContextCompat.getColor(
            this,
            when (tier) {
                CallerVisualTier.SAFE -> R.color.sg_incall_pill_safe_border
                CallerVisualTier.UNKNOWN -> R.color.sg_incall_glass_border
                CallerVisualTier.SUSPICIOUS -> R.color.sg_incall_pill_suspicious_border
                CallerVisualTier.SCAM -> R.color.sg_incall_pill_scam_border
            }
        )

        binding.layoutCallerBadge.isVisible = true
        binding.layoutCallerBadge.background = ThemeManager.roundedDrawable(
            this,
            pillBgColor,
            24,
            strokeColor = pillBorderColor,
            strokeWidthDp = 1
        )
        binding.ivCallerBadgeIcon.setImageResource(
            if (tier == CallerVisualTier.SAFE) R.drawable.ic_shield_check else R.drawable.ic_shield_alert
        )
        binding.ivCallerBadgeIcon.imageTintList = ColorStateList.valueOf(accentColor)
        binding.tvCallerBadge.setTextColor(accentColor)
        binding.tvCallStatus.setTextColor(accentColor)

        when (tier) {
            CallerVisualTier.SAFE -> {
                binding.tvCallerBadge.text = if (!contactName.isNullOrBlank()) "Saved Contact" else "Verified Safe"
                binding.tvCallerRiskHint.isVisible = false
            }
            CallerVisualTier.UNKNOWN -> {
                binding.tvCallerBadge.text = "Unknown Caller"
                binding.tvCallerRiskHint.text = "AI Protection ready on answer"
                binding.tvCallerRiskHint.isVisible = true
            }
            CallerVisualTier.SUSPICIOUS -> {
                binding.tvCallerBadge.text = "Suspicious Caller"
                val detail = reputation.category.takeIf { it.isNotBlank() && it != "Unverified Number" }
                    ?: "Caution advised"
                binding.tvCallerRiskHint.text = "$detail • AI Protection ready"
                binding.tvCallerRiskHint.setTextColor(accentColor)
                binding.tvCallerRiskHint.isVisible = true
            }
            CallerVisualTier.SCAM -> {
                binding.tvCallerBadge.text = if (reputation.isBlocked) "Blocked Caller" else "Likely Scam"
                binding.tvCallerRiskHint.text = if (reputation.reportCount > 0) {
                    "${reputation.reportCount} spam reports • ${reputation.category}"
                } else {
                    reputation.category
                }
                binding.tvCallerRiskHint.setTextColor(accentColor)
                binding.tvCallerRiskHint.isVisible = true
            }
        }

        // Tint concentric radar rings and photo stroke to match threat tier
        val ringColor = ColorUtils.setAlphaComponent(accentColor, 140)
        listOf(binding.viewPulseRing1, binding.viewPulseRing2).forEach { ring ->
            ring.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(ThemeManager.dp(this@InCallActivity, 2), ringColor)
            }
        }
        binding.ivInCallAvatarPhoto.strokeColor = ColorStateList.valueOf(
            ColorUtils.setAlphaComponent(accentColor, 130)
        )
    }

    private fun updateCallScreenUi(
        state: Int,
        phoneNumber: String,
        contactName: String?,
        reputation: CallerReputation,
        isIncoming: Boolean,
        speakerActive: Boolean,
        micMuted: Boolean,
        callOnHold: Boolean,
        connectTimeMs: Long,
        callCount: Int,
        canMergeConference: Boolean,
        isRecording: Boolean
    ) {
        if (state == Call.STATE_DISCONNECTED || !ScamGuardInCallService.hasLiveCall()) {
            dismissCallUiSafely()
            return
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val isRinging = (state == Call.STATE_RINGING)
        val isAnswered = (state == Call.STATE_ACTIVE)
        val isAnsweredOrHeld = (state == Call.STATE_ACTIVE || state == Call.STATE_HOLDING)
        activeCallStateIsRinging = isRinging

        // Reset slider when a brand new incoming ringing call arrives
        if (isRinging && (lastCallState != Call.STATE_RINGING || lastCallerNumber != phoneNumber)) {
            binding.swipeCallSlider.resetSlider()
        }

        val tier = resolveVisualTier(contactName, reputation)
        applyThreatAtmosphere(tier, contactName, reputation)

        applyAudioAndHoldButtonsState(
            speakerActive = speakerActive,
            micMuted = micMuted,
            callOnHold = callOnHold,
            recordEnabled = isAnsweredOrHeld
        )

        val hasKnownCallerId = (reputation.identifiedName != "Unknown")
        val primaryDisplayName = when {
            !contactName.isNullOrBlank() -> contactName
            hasKnownCallerId -> reputation.identifiedName
            else -> CallLogGrouper.formatPhoneDisplay(phoneNumber)
        }

        val initialChar = primaryDisplayName.trim()
            .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
        val isScamAvatar = (tier == CallerVisualTier.SCAM)

        if (isScamAvatar) {
            val declineFill = ContextCompat.getColor(this, R.color.sg_incall_decline)
            val scamBorder = ContextCompat.getColor(this, R.color.sg_incall_pill_scam_border)
            binding.tvInCallAvatar.text = ""
            binding.tvInCallAvatar.background = ThemeManager.circleDrawable(this, declineFill, scamBorder, 2)
            binding.ivInCallAvatarAlert.isVisible = true
            binding.ivInCallAvatarPhoto.isVisible = false
        } else {
            val accentColor = ContextCompat.getColor(
                this,
                when (tier) {
                    CallerVisualTier.SAFE -> R.color.sg_incall_accent_safe
                    CallerVisualTier.SUSPICIOUS -> R.color.sg_incall_accent_suspicious
                    else -> R.color.sg_incall_text_primary
                }
            )
            val circleFill = ContextCompat.getColor(
                this,
                when (tier) {
                    CallerVisualTier.SAFE -> R.color.sg_incall_pill_safe_bg
                    CallerVisualTier.SUSPICIOUS -> R.color.sg_incall_pill_suspicious_bg
                    else -> R.color.sg_incall_glass_fill
                }
            )
            val strokeCol = ColorUtils.setAlphaComponent(accentColor, 110)
            binding.tvInCallAvatar.text = initialChar
            binding.tvInCallAvatar.setTextColor(accentColor)
            binding.tvInCallAvatar.background = ThemeManager.circleDrawable(this, circleFill, strokeCol, 2)
            binding.ivInCallAvatarAlert.isVisible = false

            ContactPhotoLoader.loadAvatar(
                context = this,
                scope = lifecycleScope,
                photoImageView = binding.ivInCallAvatarPhoto,
                fallbackView = binding.tvInCallAvatar,
                photoUri = null,
                phoneNumber = phoneNumber
            )
        }

        binding.tvCallerName.text = primaryDisplayName
        val formattedNum = CallLogGrouper.formatPhoneDisplay(phoneNumber)
        binding.tvCallerNumber.text = if (primaryDisplayName != formattedNum) {
            formattedNum
        } else {
            if (isIncoming) "Incoming call" else "Mobile"
        }

        binding.tvRecordingIndicator.isVisible = isRecording
        binding.btnMergeCalls.isVisible = (callCount >= 2 && canMergeConference)
        binding.rowActiveSecondaryActions.isVisible = isAnsweredOrHeld

        val transitionedToActive = (lastCallState == Call.STATE_RINGING && !isRinging)
        if (isRinging) {
            binding.layoutIncomingCallActions.isVisible = true
            binding.layoutIncomingCallActions.alpha = 1f
            binding.layoutActiveCallControlsGroup.isVisible = false
            binding.zoneMiddleActiveSlot.isVisible = false
            binding.cardActiveCallAsr.isVisible = false
            binding.layoutInCallDtmfPad.isVisible = false
            isDtmfPadVisible = false
            setHeroAvatarSize(dpSize = 120, animate = false)
            startAvatarPulseRings()
        } else {
            stopAvatarPulseRings()
            binding.swipeCallSlider.pauseAnimations()
            setHeroAvatarSize(dpSize = 92, animate = transitionedToActive)

            binding.zoneMiddleActiveSlot.isVisible = isAnsweredOrHeld || isDtmfPadVisible
            binding.cardActiveCallAsr.isVisible = isAnswered

            if (transitionedToActive) {
                crossfadeIncomingToActive()
            } else {
                binding.layoutIncomingCallActions.isVisible = false
                binding.layoutActiveCallControlsGroup.isVisible = true
                binding.layoutActiveCallControlsGroup.alpha = 1f
            }
        }

        when (state) {
            Call.STATE_RINGING -> {
                stopCallTimer()
                binding.tvCallStatus.text = "Incoming call…"
            }
            Call.STATE_DIALING, Call.STATE_CONNECTING -> {
                stopCallTimer()
                binding.tvCallStatus.text = "Calling…"
            }
            Call.STATE_HOLDING -> {
                stopCallTimer()
                binding.tvCallStatus.text =
                    if (callCount >= 2) "$callCount calls • On hold" else "Call on hold"
            }
            Call.STATE_ACTIVE -> {
                startCallTimer(connectTimeMs, callCount)
            }
        }

        lastCallState = state
        lastCallerNumber = phoneNumber
    }

    private fun crossfadeIncomingToActive() {
        binding.layoutIncomingCallActions.animate().cancel()
        binding.layoutActiveCallControlsGroup.animate().cancel()
        binding.zoneMiddleActiveSlot.animate().cancel()

        binding.layoutIncomingCallActions.animate()
            .alpha(0f)
            .setDuration(180L)
            .withEndAction {
                _binding?.layoutIncomingCallActions?.isVisible = false
                _binding?.layoutIncomingCallActions?.alpha = 1f
            }
            .start()

        binding.layoutActiveCallControlsGroup.alpha = 0f
        binding.layoutActiveCallControlsGroup.isVisible = true
        binding.layoutActiveCallControlsGroup.animate()
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        if (binding.zoneMiddleActiveSlot.isVisible) {
            binding.zoneMiddleActiveSlot.alpha = 0f
            binding.zoneMiddleActiveSlot.animate()
                .alpha(1f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun setHeroAvatarSize(dpSize: Int, animate: Boolean) {
        val targetPx = ThemeManager.dp(this, dpSize)
        val lp = binding.frameAvatarCircle.layoutParams
        val containerLp = binding.frameAvatarContainer.layoutParams
        if (lp.width == targetPx && lp.height == targetPx &&
            containerLp.width == targetPx && containerLp.height == targetPx
        ) return
        if (!animate) {
            lp.width = targetPx
            lp.height = targetPx
            binding.frameAvatarCircle.layoutParams = lp
            containerLp.width = targetPx
            containerLp.height = targetPx
            binding.frameAvatarContainer.layoutParams = containerLp
            binding.tvInCallAvatar.textSize = if (dpSize >= 110) 44f else 34f
            return
        }
        val startPx = lp.width
        avatarSizeAnimator?.cancel()
        avatarSizeAnimator = ValueAnimator.ofInt(startPx, targetPx).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val b = _binding ?: return@addUpdateListener
                val px = anim.animatedValue as Int
                b.frameAvatarCircle.layoutParams = b.frameAvatarCircle.layoutParams.apply {
                    width = px
                    height = px
                }
                b.frameAvatarContainer.layoutParams = b.frameAvatarContainer.layoutParams.apply {
                    width = px
                    height = px
                }
            }
            start()
        }
        binding.tvInCallAvatar.textSize = if (dpSize >= 110) 44f else 34f
    }

    private fun stopAllUiAnimators() {
        stopAvatarPulseRings()
        avatarSizeAnimator?.cancel()
        avatarSizeAnimator = null
        _binding?.swipeCallSlider?.let { slider ->
            slider.removeCallbacks(hintShimmerRunnable)
            slider.pauseAnimations()
        }
    }

    private fun startAvatarPulseRings() {
        if (ringPulseAnimator1?.isRunning == true) return
        stopAvatarPulseRings()

        fun buildRingAnimator(view: View, delayMs: Long): AnimatorSet {
            view.scaleX = 1f
            view.scaleY = 1f
            view.alpha = 0f

            val sx = ObjectAnimator.ofFloat(view, View.SCALE_X, 1f, 1.44f).apply {
                duration = 2000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
            }
            val sy = ObjectAnimator.ofFloat(view, View.SCALE_Y, 1f, 1.44f).apply {
                duration = 2000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
            }
            val alpha = ObjectAnimator.ofFloat(view, View.ALPHA, 0.50f, 0f).apply {
                duration = 2000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
            }
            return AnimatorSet().apply {
                startDelay = delayMs
                interpolator = DecelerateInterpolator()
                playTogether(sx, sy, alpha)
                start()
            }
        }

        ringPulseAnimator1 = buildRingAnimator(binding.viewPulseRing1, 0L)
        ringPulseAnimator2 = buildRingAnimator(binding.viewPulseRing2, 1000L)
    }

    private fun stopAvatarPulseRings() {
        ringPulseAnimator1?.cancel()
        ringPulseAnimator1 = null
        ringPulseAnimator2?.cancel()
        ringPulseAnimator2 = null
        _binding?.viewPulseRing1?.alpha = 0f
        _binding?.viewPulseRing2?.alpha = 0f
    }

    private fun applyAudioAndHoldButtonsState(
        speakerActive: Boolean,
        micMuted: Boolean,
        callOnHold: Boolean,
        recordEnabled: Boolean
    ) {
        isSpeakerOn = speakerActive
        isMuted = micMuted
        isOnHold = callOnHold
        isRecordEnabled = recordEnabled

        val activeBg = ContextCompat.getColor(this, R.color.sg_incall_active_btn)
        val activeAccent = ContextCompat.getColor(this, R.color.sg_incall_accent_safe)
        val inactiveBg = ContextCompat.getColor(this, R.color.sg_incall_glass_fill)
        val whiteCol = ContextCompat.getColor(this, R.color.sg_incall_text_primary)
        val mutedLabelCol = ContextCompat.getColor(this, R.color.sg_incall_text_secondary)
        val declineBg = ContextCompat.getColor(this, R.color.sg_incall_decline)
        val scamAccent = ContextCompat.getColor(this, R.color.sg_incall_accent_scam)

        // Mute
        binding.btnToggleMute.setImageResource(if (isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic_on)
        binding.btnToggleMute.background = ThemeManager.rippleRoundedDrawable(this, if (isMuted) activeBg else inactiveBg, 999)
        binding.btnToggleMute.imageTintList = ColorStateList.valueOf(whiteCol)
        binding.tvLabelMute.text = if (isMuted) "Muted" else "Mute"
        binding.tvLabelMute.setTextColor(if (isMuted) activeAccent else mutedLabelCol)

        // Keypad
        binding.btnInCallKeypad.background = ThemeManager.rippleRoundedDrawable(this, if (isDtmfPadVisible) activeBg else inactiveBg, 999)
        binding.btnInCallKeypad.imageTintList = ColorStateList.valueOf(whiteCol)
        binding.tvLabelKeypad.setTextColor(if (isDtmfPadVisible) activeAccent else mutedLabelCol)

        // Speaker
        binding.btnToggleSpeaker.setImageResource(if (isSpeakerOn) R.drawable.ic_speaker_on else R.drawable.ic_speaker_off)
        binding.btnToggleSpeaker.background = ThemeManager.rippleRoundedDrawable(this, if (isSpeakerOn) activeBg else inactiveBg, 999)
        binding.btnToggleSpeaker.imageTintList = ColorStateList.valueOf(whiteCol)
        binding.tvLabelSpeaker.text = if (isSpeakerOn) "Speaker ON" else "Speaker"
        binding.tvLabelSpeaker.setTextColor(if (isSpeakerOn) activeAccent else mutedLabelCol)

        // Record
        val isRec = ScamGuardInCallService.isRecordingCall
        binding.btnToggleRecord.setImageResource(if (isRec) R.drawable.ic_stop else R.drawable.ic_record)
        binding.btnToggleRecord.background = ThemeManager.rippleRoundedDrawable(this, if (isRec) declineBg else inactiveBg, 999)
        binding.btnToggleRecord.imageTintList = ColorStateList.valueOf(if (isRec) whiteCol else scamAccent)
        binding.btnToggleRecord.isEnabled = recordEnabled
        binding.btnToggleRecord.alpha = if (recordEnabled) 1f else 0.38f
        binding.tvLabelRecord.text = if (isRec) "Stop" else "Record"
        binding.tvLabelRecord.setTextColor(if (isRec) scamAccent else mutedLabelCol)
        binding.tvLabelRecord.alpha = if (recordEnabled) 1f else 0.38f

        // Hold
        binding.btnToggleHold.background = ThemeManager.rippleRoundedDrawable(this, if (isOnHold) activeBg else inactiveBg, 999)
        binding.btnToggleHold.imageTintList = ColorStateList.valueOf(whiteCol)
        binding.tvLabelHold.text = if (isOnHold) "Resume" else "Hold"
        binding.tvLabelHold.setTextColor(if (isOnHold) activeAccent else mutedLabelCol)
    }

    private fun startCallTimer(authoritativeStartMs: Long, callCount: Int) {
        callStartTimeMs =
            if (authoritativeStartMs > 0L) authoritativeStartMs else System.currentTimeMillis()
        if (isCallTimerRunning) return
        isCallTimerRunning = true
        timerHandler.post(object : Runnable {
            override fun run() {
                if (!isCallTimerRunning || _binding == null) return
                val elapsedSec =
                    ((System.currentTimeMillis() - callStartTimeMs) / 1000).coerceAtLeast(0L)
                val mins = elapsedSec / 60
                val secs = elapsedSec % 60
                val prefix = if (callCount >= 2) "$callCount Calls • " else ""
                binding.tvCallStatus.text =
                    String.format(Locale.getDefault(), "%s%02d:%02d", prefix, mins, secs)

                if (ScamGuardInCallService.isRecordingCall) {
                    val recSec =
                        ((System.currentTimeMillis() - ScamGuardInCallService.recordingStartTimeMs) / 1000)
                            .coerceAtLeast(0L)
                    binding.tvRecordingIndicator.isVisible = true
                    binding.tvRecordingIndicatorText.text = String.format(
                        Locale.getDefault(),
                        "Recording %02d:%02d",
                        recSec / 60,
                        recSec % 60
                    )
                } else {
                    binding.tvRecordingIndicator.isVisible = false
                }

                timerHandler.postDelayed(this, 1000)
            }
        })
    }

    private fun stopCallTimer() {
        isCallTimerRunning = false
        timerHandler.removeCallbacksAndMessages(null)
    }

    private fun showSmsReplySheet() {
        val sheetDialog = BottomSheetDialog(this)
        val sheetBinding = DialogSmsReplyBinding.inflate(layoutInflater)
        sheetDialog.setContentView(sheetBinding.root)

        val onSurface = ContextCompat.getColor(this, R.color.sg_incall_text_primary)
        val dividerColor = ContextCompat.getColor(this, R.color.sg_incall_glass_border)
        val accentSafe = ContextCompat.getColor(this, R.color.sg_incall_accent_safe)
        val padH = ThemeManager.dp(this, 16)
        val padV = ThemeManager.dp(this, 15)

        val quickMessages = listOf(
            "I'll call you back later.",
            "Can't talk now. What's up?",
            "Can't talk now. Call me back later.",
            "I'll be there soon."
        )

        fun addDivider() {
            val div = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    ThemeManager.dp(this@InCallActivity, 1)
                ).apply {
                    marginStart = padH
                    marginEnd = padH
                }
                setBackgroundColor(dividerColor)
            }
            sheetBinding.containerSmsReplies.addView(div)
        }

        for (msg in quickMessages) {
            val row = TextView(this).apply {
                text = msg
                setTextColor(onSurface)
                textSize = 15.5f
                setPadding(padH, padV, padH, padV)
                background = ThemeManager.rippleRoundedDrawable(this@InCallActivity, Color.TRANSPARENT, 0)
                setOnClickListener {
                    sheetDialog.dismiss()
                    sendSmsAndDeclineIncomingCall(msg)
                }
            }
            sheetBinding.containerSmsReplies.addView(row)
            addDivider()
        }

        val customRow = TextView(this).apply {
            text = "Write custom message…"
            setTextColor(accentSafe)
            textSize = 15.5f
            setPadding(padH, padV, padH, padV)
            background = ThemeManager.rippleRoundedDrawable(this@InCallActivity, Color.TRANSPARENT, 0)
            setOnClickListener {
                sheetDialog.dismiss()
                showCustomSmsInputDialog()
            }
        }
        sheetBinding.containerSmsReplies.addView(customRow)

        sheetBinding.btnSmsReplyCancel.setOnClickListener { sheetDialog.dismiss() }
        sheetDialog.show()
    }

    private fun showCustomSmsInputDialog() {
        val dialogBinding = DialogCustomSmsBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()

        dialogBinding.btnCustomSmsCancel.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnCustomSmsSend.setOnClickListener {
            val customText = dialogBinding.etCustomSms.text?.toString()?.trim().orEmpty()
            if (customText.isEmpty()) {
                Toast.makeText(this, "Message cannot be empty", Toast.LENGTH_SHORT).show()
            } else {
                dialog.dismiss()
                sendSmsAndDeclineIncomingCall(customText)
            }
        }
        dialog.show()
    }

    private fun sendSmsAndDeclineIncomingCall(message: String) {
        ScamGuardInCallService.rejectCallWithSms(this, message) { success, feedback ->
            if (!success && feedback == "SEND_SMS_PERMISSION_REQUIRED") {
                pendingSmsMessage = message
                smsPermissionLauncher.launch(Manifest.permission.SEND_SMS)
            } else {
                Toast.makeText(this, feedback, Toast.LENGTH_LONG).show()
                if (success) {
                    dismissCallUiSafely()
                }
            }
        }
    }

    private fun handleRecordOptionClicked() {
        if (ScamGuardInCallService.isRecordingCall) {
            ScamGuardInCallService.stopCallRecording(this) { _, msg ->
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
            ScamGuardInCallService.startCallRecording(this) { _, msg ->
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }
}
