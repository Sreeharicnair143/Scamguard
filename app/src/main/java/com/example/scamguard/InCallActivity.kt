@file:Suppress("SpellCheckingInspection")

package com.example.scamguard

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.scamguard.asr.AsrSessionManager
import com.example.scamguard.databinding.ActivityInCallBinding
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Isolated lock-screen incoming & active call interface.
 *
 * Configured with its own taskAffinity, singleInstance launchMode, excludeFromRecents,
 * and autoRemoveFromRecents so MainActivity is NEVER exposed on the lock screen during
 * or after attending, rejecting, or missing a call.
 */
@SuppressLint("SetTextI18n", "ClickableViewAccessibility")
class InCallActivity : AppCompatActivity() {

    private lateinit var binding: ActivityInCallBinding

    private var isSpeakerOn = false
    private var isMuted = false
    private var isOnHold = false
    private var isDtmfPadVisible = false
    private var isMoreButtonEnabled = false
    private val dtmfDigitsTyped = StringBuilder()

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

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityInCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyShapes()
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
    }

    override fun onStop() {
        super.onStop()
        ScamGuardInCallService.setInCallActivityVisibility(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        ScamGuardInCallService.setInCallActivityVisibility(false)
        stopCallTimer()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (ScamGuardInCallService.onCallUiUpdate === callUiListener) {
            ScamGuardInCallService.onCallUiUpdate = null
        }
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
        stopCallTimer()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setShowWhenLocked(false)
        setTurnScreenOn(false)
        if (!isFinishing && !isDestroyed) {
            finishAndRemoveTask()
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun makeRoundedDrawable(
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            if (strokeWidthDp > 0) {
                setStroke(dp(strokeWidthDp), strokeColor)
            }
        }
    }

    private fun makeRippleButtonDrawable(
        fillColor: Int,
        radiusDp: Int,
        rippleColor: Int = Color.parseColor("#33FFFFFF"),
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 0
    ): RippleDrawable {
        val content = makeRoundedDrawable(fillColor, radiusDp, strokeColor, strokeWidthDp)
        val mask = makeRoundedDrawable(Color.WHITE, radiusDp)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private fun applyShapes() {
        binding.tvCallerBadge.background = makeRoundedDrawable(
            Color.parseColor("#162238"),
            radiusDp = 999
        )
        binding.cardActiveCallAsr.background = makeRoundedDrawable(
            Color.parseColor("#131D31"),
            radiusDp = 18,
            strokeColor = Color.parseColor("#2563EB"),
            strokeWidthDp = 1
        )
        binding.btnAsrRedetectLang.background = makeRippleButtonDrawable(
            Color.parseColor("#1E3A8A"),
            radiusDp = 999
        )
        binding.tvAsrTierBadge.background = makeRoundedDrawable(
            Color.parseColor("#172554"),
            radiusDp = 999
        )
        binding.tvAsrEarpieceWarning.background = makeRoundedDrawable(
            Color.parseColor("#422006"),
            radiusDp = 10,
            strokeColor = Color.parseColor("#D97706"),
            strokeWidthDp = 1
        )
        binding.tvRecordingIndicator.background = makeRoundedDrawable(
            Color.parseColor("#450A0A"),
            radiusDp = 999,
            strokeColor = Color.parseColor("#EF4444"),
            strokeWidthDp = 1
        )
        binding.btnMergeCalls.background = makeRippleButtonDrawable(
            Color.parseColor("#2563EB"),
            radiusDp = 999
        )
        binding.layoutInCallDtmfPad.background = makeRoundedDrawable(
            Color.parseColor("#131B2B"),
            radiusDp = 22,
            strokeColor = Color.parseColor("#283652"),
            strokeWidthDp = 1
        )
        binding.btnReplyWithSms.background = makeRippleButtonDrawable(
            Color.parseColor("#182235"),
            radiusDp = 999,
            strokeColor = Color.parseColor("#2E3E5C"),
            strokeWidthDp = 1
        )
        binding.btnDeclineIncoming.background = makeRippleButtonDrawable(
            Color.parseColor("#DC2626"),
            radiusDp = 999
        )
        binding.btnAnswerIncoming.background = makeRippleButtonDrawable(
            Color.parseColor("#16A34A"),
            radiusDp = 999
        )
        binding.btnEndCall.background = makeRippleButtonDrawable(
            Color.parseColor("#DC2626"),
            radiusDp = 999
        )
    }

    private fun setupControls() {
        binding.btnAnswerIncoming.setOnClickListener {
            ScamGuardInCallService.answerCall()
        }

        binding.btnDeclineIncoming.setOnClickListener {
            ScamGuardInCallService.rejectCall()
            dismissCallUiSafely()
        }

        binding.cardActiveCallAsr.setOnClickListener {
            if (isDeviceLocked()) {
                Toast.makeText(
                    this,
                    "Unlock device to open the full Transcripter.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            openMainActivityUnlocked(tabIndex = 5)
        }

        var touchStartY = 0f
        var smsSheetTriggered = false
        binding.btnReplyWithSms.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartY = event.rawY
                    smsSheetTriggered = false
                    v.animate().translationY(-dp(6).toFloat()).setDuration(100).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = touchStartY - event.rawY
                    if (deltaY > dp(24) && !smsSheetTriggered) {
                        smsSheetTriggered = true
                        v.animate().translationY(0f).setDuration(100).start()
                        showGoogleStyleSmsReplyDialog()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().translationY(0f).setDuration(120).start()
                    if (!smsSheetTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                        showGoogleStyleSmsReplyDialog()
                    }
                    true
                }
                else -> false
            }
        }

        binding.btnEndCall.setOnClickListener {
            ScamGuardInCallService.endCall()
            if (!ScamGuardInCallService.hasLiveCall()) {
                dismissCallUiSafely()
            }
        }

        binding.btnToggleSpeaker.setOnClickListener {
            ScamGuardInCallService.toggleSpeakerphone()
        }

        binding.btnToggleMute.setOnClickListener {
            ScamGuardInCallService.toggleMute()
        }

        binding.btnToggleHold.setOnClickListener {
            ScamGuardInCallService.toggleHold(!isOnHold)
        }

        binding.btnInCallKeypad.setOnClickListener {
            isDtmfPadVisible = !isDtmfPadVisible
            binding.layoutInCallDtmfPad.visibility = if (isDtmfPadVisible) View.VISIBLE else View.GONE
            applyAudioAndHoldButtonsState(isSpeakerOn, isMuted, isOnHold, isMoreButtonEnabled)
        }

        binding.btnCloseDtmfPad.setOnClickListener {
            isDtmfPadVisible = false
            binding.layoutInCallDtmfPad.visibility = View.GONE
            applyAudioAndHoldButtonsState(isSpeakerOn, isMuted, isOnHold, isMoreButtonEnabled)
        }

        binding.btnInCallMore.setOnClickListener {
            if (!isMoreButtonEnabled) {
                Toast.makeText(
                    this,
                    "More options become available once the call is answered.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            showActiveCallMoreMenu()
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

        val dtmfMap = mapOf(
            binding.dtmf0 to '0', binding.dtmf1 to '1', binding.dtmf2 to '2',
            binding.dtmf3 to '3', binding.dtmf4 to '4', binding.dtmf5 to '5',
            binding.dtmf6 to '6', binding.dtmf7 to '7', binding.dtmf8 to '8',
            binding.dtmf9 to '9', binding.dtmfStar to '*', binding.dtmfHash to '#'
        )

        for ((dtmfView, toneChar) in dtmfMap) {
            dtmfView.background = makeRippleButtonDrawable(
                Color.parseColor("#1E293B"),
                radiusDp = 16
            )
            dtmfView.setOnClickListener {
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
                    val tierLabel = asrState.activeTier?.displayLabel ?: "Idle"
                    val langSuffix = when {
                        asrState.isDetectingLanguage -> " • Detecting lang…"
                        asrState.activeLanguageLabel.isNotBlank() -> " • ${asrState.activeLanguageLabel}"
                        else -> ""
                    }
                    binding.tvAsrTierBadge.text = if (asrState.isRunning) {
                        "ASR: $tierLabel$langSuffix"
                    } else {
                        "ASR: Idle"
                    }
                    binding.btnAsrRedetectLang.visibility =
                        if (asrState.isRunning && asrState.isAutoLanguageMode && !asrState.isDetectingLanguage) {
                            View.VISIBLE
                        } else {
                            View.GONE
                        }
                    val srcText = asrState.audioSourceLabel.ifBlank { tierLabel }
                    binding.tvAsrStatusHint.text = if (asrState.isRunning) {
                        if (asrState.isDetectingLanguage) {
                            "Detecting caller language..."
                        } else {
                            "$srcText • RMS ${String.format(Locale.US, "%.3f", asrState.audioLevelRms)}"
                        }
                    } else {
                        asrState.statusMessage
                    }

                    val displayText = when {
                        asrState.partialText.isNotBlank() -> asrState.partialText
                        asrState.rollingWindow.isNotBlank() -> asrState.rollingWindow
                        asrState.latestUtterance.isNotBlank() -> asrState.latestUtterance
                        asrState.isRunning -> "Listening for speech..."
                        else -> "Offline ASR standby."
                    }

                    binding.tvAsrLiveTranscript.text = displayText
                    binding.scrollAsrLiveTranscript.post {
                        binding.scrollAsrLiveTranscript.fullScroll(View.FOCUS_DOWN)
                    }

                    if (!asrState.earpieceWarning.isNullOrBlank()) {
                        binding.tvAsrEarpieceWarning.visibility = View.VISIBLE
                        binding.tvAsrEarpieceWarning.text = asrState.earpieceWarning
                    } else {
                        binding.tvAsrEarpieceWarning.visibility = View.GONE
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

        val isAnsweredOrHeld = (state == Call.STATE_ACTIVE || state == Call.STATE_HOLDING)
        applyAudioAndHoldButtonsState(
            speakerActive = speakerActive,
            micMuted = micMuted,
            callOnHold = callOnHold,
            moreEnabled = isAnsweredOrHeld
        )

        binding.cardActiveCallAsr.visibility =
            if (state == Call.STATE_ACTIVE) View.VISIBLE else View.GONE

        val hasKnownCallerId = (reputation.identifiedName != "Unknown")
        val primaryDisplayName = when {
            !contactName.isNullOrBlank() -> contactName
            hasKnownCallerId -> reputation.identifiedName
            else -> phoneNumber
        }

        val initialChar = primaryDisplayName.trim()
            .firstOrNull { it.isLetter() }?.uppercaseChar()?.toString() ?: "#"
        val isKnownSpam = reputation.reportCount > 0 && contactName == null

        binding.tvInCallAvatar.text = if (isKnownSpam) "!" else initialChar
        binding.tvInCallAvatar.background = makeRoundedDrawable(
            fillColor = when {
                isKnownSpam -> Color.parseColor("#DC2626")
                contactName != null -> Color.parseColor("#16A34A")
                else -> Color.parseColor("#2563EB")
            },
            radiusDp = 999,
            strokeColor = Color.parseColor("#33FFFFFF"),
            strokeWidthDp = 3
        )

        binding.tvCallerName.text = primaryDisplayName
        if (primaryDisplayName != phoneNumber) {
            binding.tvCallerNumber.visibility = View.VISIBLE
            binding.tvCallerNumber.text = phoneNumber
        } else {
            binding.tvCallerNumber.visibility = View.VISIBLE
            binding.tvCallerNumber.text = if (isIncoming) "Incoming call" else "Mobile"
        }

        if (contactName != null) {
            binding.tvCallerBadge.visibility = View.VISIBLE
            binding.tvCallerBadge.text = "Saved Contact"
            binding.tvCallerBadge.setTextColor(Color.parseColor("#4ADE80"))
        } else if (isKnownSpam) {
            binding.tvCallerBadge.visibility = View.VISIBLE
            binding.tvCallerBadge.text = "Reported Spam (${reputation.reportCount} reports)"
            binding.tvCallerBadge.setTextColor(Color.parseColor("#FCA5A5"))
        } else {
            binding.tvCallerBadge.visibility = View.GONE
        }

        binding.tvRecordingIndicator.visibility = if (isRecording) View.VISIBLE else View.GONE
        binding.btnMergeCalls.visibility =
            if (callCount >= 2 && canMergeConference) View.VISIBLE else View.GONE

        if (state == Call.STATE_RINGING) {
            binding.layoutIncomingCallActions.visibility = View.VISIBLE
            binding.layoutActiveCallControlsGroup.visibility = View.GONE
            binding.layoutInCallDtmfPad.visibility = View.GONE
            isDtmfPadVisible = false
        } else {
            binding.layoutIncomingCallActions.visibility = View.GONE
            binding.layoutActiveCallControlsGroup.visibility = View.VISIBLE
        }

        when (state) {
            Call.STATE_RINGING -> {
                stopCallTimer()
                binding.tvCallStatus.text = "Incoming call"
            }
            Call.STATE_DIALING, Call.STATE_CONNECTING -> {
                stopCallTimer()
                binding.tvCallStatus.text = "Calling..."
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
    }

    private fun applyAudioAndHoldButtonsState(
        speakerActive: Boolean,
        micMuted: Boolean,
        callOnHold: Boolean,
        moreEnabled: Boolean
    ) {
        isSpeakerOn = speakerActive
        isMuted = micMuted
        isOnHold = callOnHold
        isMoreButtonEnabled = moreEnabled

        val activeBg = Color.parseColor("#2563EB")
        val inactiveBg = Color.parseColor("#182235")

        binding.btnToggleMute.background = makeRippleButtonDrawable(
            if (isMuted) activeBg else inactiveBg,
            radiusDp = 999
        )
        binding.tvLabelMute.text = if (isMuted) "Muted" else "Mute"
        binding.tvLabelMute.setTextColor(Color.parseColor(if (isMuted) "#93C5FD" else "#CBD5E1"))

        binding.btnInCallKeypad.background = makeRippleButtonDrawable(
            if (isDtmfPadVisible) activeBg else inactiveBg,
            radiusDp = 999
        )
        binding.tvLabelKeypad.setTextColor(
            Color.parseColor(if (isDtmfPadVisible) "#93C5FD" else "#CBD5E1")
        )

        binding.btnToggleSpeaker.background = makeRippleButtonDrawable(
            if (isSpeakerOn) activeBg else inactiveBg,
            radiusDp = 999
        )
        binding.tvLabelSpeaker.text = if (isSpeakerOn) "Speaker ON" else "Speaker"
        binding.tvLabelSpeaker.setTextColor(
            Color.parseColor(if (isSpeakerOn) "#93C5FD" else "#CBD5E1")
        )

        binding.btnToggleHold.background = makeRippleButtonDrawable(
            if (isOnHold) activeBg else inactiveBg,
            radiusDp = 999
        )
        binding.tvLabelHold.text = if (isOnHold) "Resume" else "Hold"
        binding.tvLabelHold.setTextColor(Color.parseColor(if (isOnHold) "#93C5FD" else "#CBD5E1"))

        binding.btnInCallMore.background = makeRippleButtonDrawable(
            if (ScamGuardInCallService.isRecordingCall) Color.parseColor("#DC2626") else inactiveBg,
            radiusDp = 999
        )
        binding.btnInCallMore.isEnabled = moreEnabled
        binding.btnInCallMore.alpha = if (moreEnabled) 1.0f else 0.38f
        binding.tvLabelMore.alpha = if (moreEnabled) 1.0f else 0.38f
    }

    private fun startCallTimer(authoritativeStartMs: Long, callCount: Int) {
        callStartTimeMs =
            if (authoritativeStartMs > 0L) authoritativeStartMs else System.currentTimeMillis()
        if (isCallTimerRunning) return
        isCallTimerRunning = true
        timerHandler.post(object : Runnable {
            override fun run() {
                if (!isCallTimerRunning) return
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
                    binding.tvRecordingIndicator.visibility = View.VISIBLE
                    binding.tvRecordingIndicator.text = String.format(
                        Locale.getDefault(),
                        "● Recording %02d:%02d",
                        recSec / 60,
                        recSec % 60
                    )
                } else {
                    binding.tvRecordingIndicator.visibility = View.GONE
                }

                timerHandler.postDelayed(this, 1000)
            }
        })
    }

    private fun stopCallTimer() {
        isCallTimerRunning = false
        timerHandler.removeCallbacksAndMessages(null)
    }

    private fun showGoogleStyleSmsReplyDialog() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(22), dp(24), dp(18))
            background = makeRoundedDrawable(
                fillColor = Color.parseColor("#1C1D1F"),
                radiusDp = 28
            )
        }

        val titleTv = TextView(this).apply {
            text = "SMS reply"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        }
        card.addView(titleTv)

        val quickMessages = listOf(
            "I'll call you back later.",
            "Can't talk now. What's up?",
            "Can't talk now. Call me back later.",
            "I'll be there soon."
        )

        fun addDivider() {
            val div = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1)
                )
                setBackgroundColor(Color.parseColor("#2E3136"))
            }
            card.addView(div)
        }

        for (msg in quickMessages) {
            val row = TextView(this).apply {
                text = msg
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 16.5f
                setPadding(dp(4), dp(16), dp(4), dp(16))
                background = makeRippleButtonDrawable(Color.TRANSPARENT, radiusDp = 12)
                setOnClickListener {
                    dialog.dismiss()
                    sendSmsAndDeclineIncomingCall(msg)
                }
            }
            card.addView(row)
            addDivider()
        }

        val customRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(16), dp(4), dp(16))
            background = makeRippleButtonDrawable(Color.TRANSPARENT, radiusDp = 12)
            setOnClickListener {
                dialog.dismiss()
                showCustomSmsInputDialog()
            }
        }
        val tvCustomLabel = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            text = "Custom"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 16.5f
        }
        val tvChevron = TextView(this).apply {
            text = "›"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 22f
        }
        customRow.addView(tvCustomLabel)
        customRow.addView(tvChevron)
        card.addView(customRow)

        val btnCancel = TextView(this).apply {
            text = "Cancel"
            setTextColor(Color.parseColor("#22C55E"))
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(16), dp(12), dp(6))
            setOnClickListener { dialog.dismiss() }
        }
        card.addView(btnCancel)

        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.90).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { y = dp(24) }
        }
        dialog.show()
    }

    private fun showCustomSmsInputDialog() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
            background = makeRoundedDrawable(
                fillColor = Color.parseColor("#1C1D1F"),
                radiusDp = 26
            )
        }

        val tvTitle = TextView(this).apply {
            text = "Custom SMS reply"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 18.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(12))
        }
        card.addView(tvTitle)

        val input = EditText(this).apply {
            hint = "Type your message..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = makeRoundedDrawable(Color.parseColor("#27292D"), radiusDp = 14)
        }
        card.addView(input)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14), 0, 0)
        }
        val btnCancel = TextView(this).apply {
            text = "Cancel"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { dialog.dismiss() }
        }
        val btnSend = TextView(this).apply {
            text = "Send & Decline"
            setTextColor(Color.parseColor("#22C55E"))
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                val customText = input.text.toString().trim()
                if (customText.isEmpty()) {
                    Toast.makeText(this@InCallActivity, "Message cannot be empty", Toast.LENGTH_SHORT).show()
                } else {
                    dialog.dismiss()
                    sendSmsAndDeclineIncomingCall(customText)
                }
            }
        }
        actionRow.addView(btnCancel)
        actionRow.addView(btnSend)
        card.addView(actionRow)

        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.90).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.CENTER)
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

    private fun showActiveCallMoreMenu() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val menuCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = makeRoundedDrawable(
                fillColor = Color.parseColor("#161E2E"),
                radiusDp = 24,
                strokeColor = Color.parseColor("#2B3B59"),
                strokeWidthDp = 1
            )
        }

        val isRec = ScamGuardInCallService.isRecordingCall
        val recordLabel = if (isRec) "⏹   Stop Recording" else "⏺   Record"

        val btnRecordOption = TextView(this).apply {
            text = recordLabel
            setTextColor(Color.parseColor(if (isRec) "#FCA5A5" else "#F8FAFC"))
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(14), dp(16), dp(14), dp(16))
            background = makeRippleButtonDrawable(Color.TRANSPARENT, radiusDp = 14)
            setOnClickListener {
                dialog.dismiss()
                handleRecordOptionClicked()
            }
        }

        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(Color.parseColor("#26344D"))
        }

        val btnAddCallOption = TextView(this).apply {
            text = "＋   Add Call"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(14), dp(16), dp(14), dp(16))
            background = makeRippleButtonDrawable(Color.TRANSPARENT, radiusDp = 14)
            setOnClickListener {
                dialog.dismiss()
                if (isDeviceLocked()) {
                    Toast.makeText(
                        this@InCallActivity,
                        "Unlock device to add another call.",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    openMainActivityUnlocked(tabIndex = 1)
                }
            }
        }

        menuCard.addView(btnRecordOption)
        menuCard.addView(divider)
        menuCard.addView(btnAddCallOption)

        dialog.setContentView(menuCard)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.78).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.CENTER)
        }
        dialog.show()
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
