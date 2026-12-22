package com.smartdialerpro.android.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.smartdialerpro.android.data.CnapStore

/** Single source of truth for every Telecom Call currently exposed by AppInCallService. */
object CallManager {
    private const val TAG = "SmartDialerCallManager"
    private val lock = Any()
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val calls = LinkedHashMap<Call, MutableCallSnapshot>()
    private val durationJobs = mutableMapOf<Call, Job>()
    private val detailsJobs = mutableMapOf<Call, Job>()
    private val autoRecordAttempted = mutableSetOf<Call>()
    private val reportedCalls = mutableSetOf<Call>()

    var inCallService: AppInCallService? = null
        private set

    /** True while the in-call activity is in the foreground. The call
     * notification stays quiet (no heads-up) while the user is already
     * looking at the call screen, and alerts normally otherwise. */
    @Volatile
    var inCallUiForeground: Boolean = false
    var currentCall: Call? = null
        private set

    private val _calls = MutableStateFlow<List<CallSnapshot>>(emptyList())
    val trackedCalls = _calls.asStateFlow()
    private val _callState = MutableStateFlow(Call.STATE_NEW)
    val callState = _callState.asStateFlow()
    private val _callNumber = MutableStateFlow("")
    val callNumber = _callNumber.asStateFlow()
    private val _callerName = MutableStateFlow<String?>(null)
    val callerName = _callerName.asStateFlow()
    private val _cnapName = MutableStateFlow<String?>(null)
    /** Network-delivered CNAP name for the selected call, when the
     * carrier supplied one. Shown as a subtitle when it differs from
     * the contact name. */
    val cnapName = _cnapName.asStateFlow()
    private val _callerPhotoUri = MutableStateFlow<String?>(null)
    val callerPhotoUri = _callerPhotoUri.asStateFlow()
    private val _simInfo = MutableStateFlow<String?>(null)
    val simInfo = _simInfo.asStateFlow()
    private val _isMuted = MutableStateFlow(false)
    val isMuted = _isMuted.asStateFlow()
    private val _audioRoute = MutableStateFlow(CallAudioState.ROUTE_EARPIECE)
    val audioRoute = _audioRoute.asStateFlow()
    private val _isOnHold = MutableStateFlow(false)
    val isOnHold = _isOnHold.asStateFlow()
    private val _duration = MutableStateFlow(0L)
    val duration = _duration.asStateFlow()
    val isRecording = CallRecordingManager.isRecording
    val recordingStatus = CallRecordingManager.statusMessage

    data class CallSnapshot(val call: Call, val state: Int, val number: String, val name: String?, val photoUri: String?, val simInfo: String?, val durationSeconds: Long, val isSelected: Boolean, val isConference: Boolean)
    private data class MutableCallSnapshot(var state: Int, var number: String = "", var name: String? = null, var photoUri: String? = null, var simInfo: String? = null, var durationSeconds: Long = 0L, var isOutgoing: Boolean = false, var cnapName: String? = null, var addedAtMillis: Long = 0L)

    val callsFlow = trackedCalls
    val selectedCallFlow = MutableStateFlow<Call?>(null).also { flow ->
        scope.launch {
            trackedCalls.collect { snapshots -> flow.value = snapshots.firstOrNull { it.isSelected }?.call }
        }
    }
    val callsSnapshot: List<CallSnapshot>
        get() = _calls.value
    val selectedCall: Call?
        get() = currentCall

    private var autoAnswerJob: Job? = null
    private var flipController: FlipSilenceController? = null

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            var shouldStopRecording = false
            var shouldAutoRecord = false
            var shouldVibrate = false
            var shouldVibrateEnd = false
            var shouldStartRingingFx = false
            var shouldStopRingingFx = false
            var shouldAutoAnswer = false
            var redialNumber: String? = null
            var redialName: String? = null
            var redialCause = -1
            var redialOutgoing = false
            var redialRingSecs = 0L
            var redialWasActive = false
            var reportNumber: String? = null
            var reportDurationSecs = 0
            var reportSimSlot = 1
            synchronized(lock) {
                val snapshot = calls[call] ?: return
                val previousState = snapshot.state
                snapshot.state = state
                when (state) {
                    Call.STATE_RINGING -> {
                        shouldStartRingingFx = true
                        shouldAutoAnswer = true
                    }
                    Call.STATE_ACTIVE -> {
                        startDurationTickerLocked(call)
                        if (!autoRecordAttempted.contains(call)) {
                            autoRecordAttempted.add(call)
                            shouldAutoRecord = true
                        }
                        // Fresh answer (not a resume from hold): vibrate once if enabled.
                        if (previousState != Call.STATE_HOLDING) shouldVibrate = true
                        shouldStopRingingFx = true
                        AutoRedialManager.onCallConnected()
                    }
                    Call.STATE_HOLDING, Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> stopDurationTickerLocked(call)
                }
                if (state == Call.STATE_DISCONNECTED) {
                    shouldStopRingingFx = true
                    if (previousState != Call.STATE_RINGING && previousState != Call.STATE_NEW) shouldVibrateEnd = true
                    redialNumber = snapshot.number.takeIf { it.isNotBlank() }
                    redialName = snapshot.name
                    redialCause = try {
                        call.details?.disconnectCause?.code ?: -1
                    } catch (_: Throwable) {
                        -1
                    }
                    redialOutgoing = snapshot.isOutgoing
                    redialWasActive = previousState == Call.STATE_ACTIVE
                    if (!reportedCalls.contains(call)) {
                        reportedCalls.add(call)
                        reportNumber = snapshot.number.takeIf { it.isNotBlank() }
                        reportDurationSecs = snapshot.durationSeconds.toInt()
                        reportSimSlot = snapshot.simInfo
                            ?.let { Regex("SIM\\s+(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                            ?: 1
                    }
                    redialRingSecs = if (snapshot.addedAtMillis > 0L) {
                        (System.currentTimeMillis() - snapshot.addedAtMillis) / 1000L
                    } else 0L
                }
                val selected = when {
                    state == Call.STATE_ACTIVE -> call
                    currentCall == call && state == Call.STATE_HOLDING -> selectBestCallLocked()
                    currentCall != null && calls.containsKey(currentCall) && currentCall?.state != Call.STATE_DISCONNECTED -> currentCall
                    else -> selectBestCallLocked()
                }
                publishLocked(selected)
                shouldStopRecording = CallRecordingManager.isRecording.value && CallRecordingManager.recordingCall === call && (state == Call.STATE_DISCONNECTING || state == Call.STATE_DISCONNECTED)
                if (shouldAutoRecord && currentCall !== call) shouldAutoRecord = false
            }
            if (shouldStopRecording) stopRecordingFor(call)
            if (shouldAutoRecord) attemptAutoRecord(call)
            if (shouldVibrate) vibrateOnAnswer()
            if (shouldVibrateEnd) vibrateOnEnd()
            if (shouldStartRingingFx) startRingingEffects(call)
            if (shouldStopRingingFx) stopRingingEffects()
            if (state != Call.STATE_RINGING) cancelAutoAnswer()
            if (shouldAutoAnswer) maybeAutoAnswer(call)
            if (reportNumber != null) {
                com.smartdialerpro.android.data.AccountManager.reportCall(
                    callType = "GENUINE",
                    number = reportNumber!!,
                    durationSecs = reportDurationSecs,
                    simSlot = reportSimSlot
                )
            }
            if (redialNumber != null) maybeAutoRedial(call, redialNumber!!, redialName, redialCause, redialOutgoing, redialRingSecs, redialWasActive)
            inCallService?.updateNotification()
        }

        override fun onDetailsChanged(call: Call, details: Call.Details) {
            synchronized(lock) {
                if (!calls.containsKey(call)) return
                updateDetailsLocked(call, details)
                if (call.state == Call.STATE_ACTIVE) startDurationTickerLocked(call)
                publishLocked(currentCall ?: selectBestCallLocked())
            }
            inCallService?.updateNotification()
        }
    }

    fun setCall(call: Call, service: AppInCallService) {
        synchronized(lock) {
            inCallService = service
            if (!calls.containsKey(call)) {
                calls[call] = MutableCallSnapshot(call.state, isOutgoing = call.state != Call.STATE_RINGING, addedAtMillis = System.currentTimeMillis())
                call.registerCallback(callback)
            }
            updateDetailsLocked(call, call.details)
            if (call.state == Call.STATE_ACTIVE) startDurationTickerLocked(call)
            val selected = when {
                currentCall == null -> call
                call.state == Call.STATE_ACTIVE -> call
                currentCall?.state == Call.STATE_DISCONNECTED -> call
                else -> currentCall
            }
            publishLocked(selected)
            val snapshot = calls[call]
            if (snapshot?.isOutgoing == true && snapshot.number.isNotBlank()) {
                AutoRedialManager.noteOutgoingCall(snapshot.number)
            }
        }
    }

    fun addCall(call: Call, service: AppInCallService) = setCall(call, service)

    fun removeCall(call: Call) {
        if (CallRecordingManager.recordingCall === call) stopRecordingFor(call)
        synchronized(lock) {
            autoRecordAttempted.remove(call)
            detailsJobs.remove(call)?.cancel()
            durationJobs.remove(call)?.cancel()
            try { call.unregisterCallback(callback) } catch (t: Throwable) { Log.w(TAG, "Callback unregister failed", t) }
            calls.remove(call)
            publishLocked(selectBestCallLocked())
            if (calls.isEmpty()) inCallService = null
        }
        inCallService?.updateNotification()
    }

    fun selectCall(call: Call): Boolean {
        synchronized(lock) {
            if (!calls.containsKey(call) || call.state == Call.STATE_DISCONNECTED) return false
            publishLocked(call)
        }
        inCallService?.updateNotification()
        return true
    }

    private fun selectBestCallLocked(): Call? = calls.entries.filter { it.key.state != Call.STATE_DISCONNECTED }
        .sortedWith(compareByDescending<Map.Entry<Call, MutableCallSnapshot>> { it.key.state == Call.STATE_ACTIVE }
            .thenByDescending { it.key.state == Call.STATE_RINGING }
            .thenByDescending { it.key.state == Call.STATE_DIALING || it.key.state == Call.STATE_CONNECTING }
            .thenByDescending { it.key.state == Call.STATE_HOLDING })
        .firstOrNull()?.key

    private fun publishLocked(selected: Call?) {
        currentCall = selected
        val snapshot = selected?.let(calls::get)
        _callState.value = selected?.state ?: Call.STATE_DISCONNECTED
        _callNumber.value = snapshot?.number.orEmpty()
        _callerName.value = snapshot?.name
        _cnapName.value = snapshot?.cnapName
        _callerPhotoUri.value = snapshot?.photoUri
        _simInfo.value = snapshot?.simInfo
        _isOnHold.value = selected?.state == Call.STATE_HOLDING
        _duration.value = snapshot?.durationSeconds ?: 0L
        _calls.value = calls.map { (call, value) -> CallSnapshot(call, value.state, value.number, value.name, value.photoUri, value.simInfo, value.durationSeconds, call == selected, call.details.hasProperty(Call.Details.PROPERTY_CONFERENCE)) }
    }

    private fun updateDetailsLocked(call: Call, details: Call.Details) {
        val snapshot = calls[call] ?: return
        val context = inCallService?.applicationContext ?: return
        snapshot.number = details.handle?.schemeSpecificPart.orEmpty()
        snapshot.simInfo = resolveSimInfo(context, details.accountHandle)
        detailsJobs.remove(call)?.cancel()
        // CNAP: the carrier-delivered caller name, only for incoming
        // calls and only when the carrier marks it as allowed to show.
        val cnapName: String? = try {
            if (snapshot.isOutgoing) null
            else if (details.callerDisplayNamePresentation == TelecomManager.PRESENTATION_ALLOWED) {
                details.callerDisplayName?.takeIf { it.isNotBlank() }
            } else null
        } catch (_: Throwable) {
            null
        }
        if (snapshot.number.isBlank()) {
            snapshot.name = null
            snapshot.cnapName = null
            snapshot.photoUri = null
            return
        }
        val number = snapshot.number
        detailsJobs[call] = scope.launch(Dispatchers.IO) {
            var foundName: String? = null
            var foundPhoto: String? = null
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                try {
                    val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
                    val projection = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup.PHOTO_URI)
                    context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            foundName = cursor.getString(0)?.takeIf { it.isNotBlank() }
                            foundPhoto = cursor.getString(1)?.takeIf { it.isNotBlank() }
                        }
                    }
                } catch (t: Throwable) { Log.w(TAG, "Contact lookup failed", t) }
            }
            scope.launch {
                synchronized(lock) {
                    val current = calls[call] ?: return@synchronized
                    if (current.number == number) {
                        // A contact name wins; the CNAP name fills in
                        // for unknown numbers and stays as the subtitle.
                        if (cnapName != null) {
                            CnapStore.ensureInit(context)
                            CnapStore.putName(number, cnapName)
                            current.cnapName = cnapName
                        }
                        current.name = foundName ?: cnapName ?: current.name
                        current.photoUri = foundPhoto
                        publishLocked(currentCall ?: call)
                    }
                }
                inCallService?.updateNotification()
            }
        }
    }

    /** Resolve the actual Telecom account without using account-list position as a SIM identity. */
    private fun resolveSimInfo(context: Context, handle: android.telecom.PhoneAccountHandle?): String? {
        if (handle == null) return null
        return try {
            val telecom = context.getSystemService(TelecomManager::class.java)
            val account = telecom?.getPhoneAccount(handle)
            val label = account?.label?.toString()?.takeIf { it.isNotBlank() } ?: "Phone account"
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return label
            val subscriptions = context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
            val matched = subscriptions.firstOrNull { it.subscriptionId.toString() == handle.id || handle.id.contains(it.subscriptionId.toString(), ignoreCase = true) }
            when {
                matched != null && matched.simSlotIndex >= 0 -> "SIM ${matched.simSlotIndex + 1} • $label"
                account?.extras?.getInt("slot", -1)?.takeIf { it >= 0 } != null -> "SIM ${(account.extras?.getInt("slot", -1) ?: 0) + 1} • $label"
                account?.extras?.getInt("slot_id", -1)?.takeIf { it >= 0 } != null -> "SIM ${(account.extras?.getInt("slot_id", -1) ?: 0) + 1} • $label"
                else -> label
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SIM lookup failed", t)
            null
        }
    }

    private fun startDurationTickerLocked(call: Call) {
        if (durationJobs[call]?.isActive == true) return
        val connectTime = call.details.connectTimeMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        durationJobs[call] = scope.launch {
            while (isActive) {
                val active = synchronized(lock) {
                    val snapshot = calls[call]
                    if (snapshot == null || call.state != Call.STATE_ACTIVE) false else {
                        snapshot.durationSeconds = ((System.currentTimeMillis() - connectTime).coerceAtLeast(0L) / 1000L)
                        publishLocked(currentCall ?: call)
                        true
                    }
                }
                if (!active) break
                inCallService?.updateNotification()
                delay(1000L)
            }
            synchronized(lock) { durationJobs.remove(call) }
        }
    }

    private fun stopDurationTickerLocked(call: Call) { durationJobs.remove(call)?.cancel() }
    fun updateAudioState(state: CallAudioState) { _isMuted.value = state.isMuted; _audioRoute.value = state.route; inCallService?.updateNotification() }
    fun setDuration(seconds: Long) { synchronized(lock) { currentCall?.let { calls[it]?.durationSeconds = seconds.coerceAtLeast(0L) }; _duration.value = seconds.coerceAtLeast(0L) } }

    fun endCall() { val call = synchronized(lock) { currentCall } ?: return; if (call.state == Call.STATE_DISCONNECTED) return; try { call.disconnect() } catch (t: Throwable) { Log.e(TAG, "Disconnect failed", t) } }
    fun answer() { val call = synchronized(lock) { currentCall } ?: return; if (call.state != Call.STATE_RINGING) return; try { call.answer(VideoProfile.STATE_AUDIO_ONLY) } catch (t: Throwable) { Log.e(TAG, "Answer failed", t) } }
    fun reject() { val call = synchronized(lock) { currentCall } ?: return; if (call.state != Call.STATE_RINGING) return; try { call.reject(false, null) } catch (t: Throwable) { Log.e(TAG, "Reject failed", t) } }

    fun toggleHold() {
        val call = synchronized(lock) { currentCall } ?: return
        try {
            when (call.state) {
                Call.STATE_ACTIVE -> if (call.details.can(Call.Details.CAPABILITY_HOLD)) call.hold() else Log.w(TAG, "Hold unsupported")
                Call.STATE_HOLDING -> if (call.details.can(Call.Details.CAPABILITY_HOLD)) call.unhold() else Log.w(TAG, "Unhold unsupported")
            }
        } catch (t: Throwable) { Log.e(TAG, "Hold/unhold failed", t) }
    }

    fun swapCalls(): Boolean {
        val active = synchronized(lock) { calls.keys.firstOrNull { it.state == Call.STATE_ACTIVE } } ?: return false
        val held = synchronized(lock) { calls.keys.firstOrNull { it.state == Call.STATE_HOLDING } } ?: return false
        return try {
            if (!active.details.can(Call.Details.CAPABILITY_HOLD) || !held.details.can(Call.Details.CAPABILITY_HOLD)) return false
            active.hold(); held.unhold(); synchronized(lock) { publishLocked(held) }; true
        } catch (t: Throwable) { Log.e(TAG, "Swap failed", t); false }
    }

    fun mergeCalls(): Boolean {
        val active = synchronized(lock) { calls.keys.firstOrNull { it.state == Call.STATE_ACTIVE } } ?: return false
        val other = active.conferenceableCalls.firstOrNull { it.state != Call.STATE_DISCONNECTED } ?: return false
        return try {
            if (!active.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)) return false
            active.conference(other); true
        } catch (t: Throwable) { Log.e(TAG, "Conference merge failed", t); false }
    }

    fun toggleMute() { val service = inCallService ?: return; val call = synchronized(lock) { currentCall } ?: return; if (call.state == Call.STATE_DISCONNECTED) return; try { service.setMuted(!_isMuted.value) } catch (t: Throwable) { Log.e(TAG, "Mute failed", t) } }
    fun toggleSpeaker() { val service = inCallService ?: return; val call = synchronized(lock) { currentCall } ?: return; if (call.state == Call.STATE_DISCONNECTED) return; try { service.setAudioRoute(if (_audioRoute.value == CallAudioState.ROUTE_SPEAKER) CallAudioState.ROUTE_EARPIECE else CallAudioState.ROUTE_SPEAKER) } catch (t: Throwable) { Log.e(TAG, "Audio route change failed", t) } }
    private var dtmfStopJob: Job? = null

    /** Plays a DTMF tone for the configured length, then stops it.
     * The length comes from Settings > General > "Dialpad tone length". */
    fun playDtmf(digit: Char) {
        val call = synchronized(lock) { currentCall } ?: return
        val durationMs = try {
            val context = inCallService?.applicationContext ?: return
            when (context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).getString("dtmf_tone_length", "normal")) {
                "short" -> 120
                "long" -> 500
                else -> 250
            }
        } catch (_: Throwable) {
            250
        }
        try {
            call.playDtmfTone(digit)
        } catch (t: Throwable) {
            Log.e(TAG, "DTMF start failed", t)
            return
        }
        dtmfStopJob?.cancel()
        dtmfStopJob = scope.launch {
            delay(durationMs.toLong())
            try {
                call.stopDtmfTone()
            } catch (_: Throwable) {
            }
        }
    }

    fun stopDtmf() { val call = synchronized(lock) { currentCall } ?: return; try { call.stopDtmfTone() } catch (t: Throwable) { Log.e(TAG, "DTMF stop failed", t) } }

    fun toggleRecord(context: Context) {
        val call = synchronized(lock) { currentCall }
        if (call == null || call.state == Call.STATE_DISCONNECTED) { Toast.makeText(context, "No active call to record.", Toast.LENGTH_SHORT).show(); return }
        if (isRecording.value) {
            val saved = CallRecordingManager.stop(context)
            Toast.makeText(context, if (saved != null) "Recording saved" else (recordingStatus.value ?: "Recording stopped"), Toast.LENGTH_SHORT).show()
        } else if (call.state != Call.STATE_ACTIVE && call.state != Call.STATE_DIALING && call.state != Call.STATE_CONNECTING && call.state != Call.STATE_HOLDING) Toast.makeText(context, "Recording is available during a call.", Toast.LENGTH_SHORT).show()
        else {
            val started = CallRecordingManager.start(context, call, callNumber.value, callerName.value)
            Toast.makeText(context, if (started) "Recording started" else (recordingStatus.value ?: "Call recording could not start."), Toast.LENGTH_LONG).show()
        }
        inCallService?.updateNotification()
    }

    private fun stopRecordingFor(call: Call) { val context = inCallService?.applicationContext ?: return; if (CallRecordingManager.recordingCall === call && CallRecordingManager.isRecording.value) { CallRecordingManager.stopIfActive(context); inCallService?.updateNotification() } }

    private fun vibrateOnAnswer() {
        try {
            val context = inCallService?.applicationContext ?: return
            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("vibrate_on_answer", false)) return
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (t: Throwable) {
            Log.e(TAG, "Answer vibration failed", t)
        }
    }

    private fun vibrateOnEnd() {
        try {
            val context = inCallService?.applicationContext ?: return
            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("vibrate_on_end", false)) return
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (t: Throwable) {
            Log.e(TAG, "End vibration failed", t)
        }
    }

    /** Flash + flip-to-silence while the phone is ringing. */
    private fun startRingingEffects(call: Call) {
        try {
            val context = inCallService?.applicationContext ?: return
            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("flash_on_call", false) &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            ) {
                FlashCallController.start(context)
            }
            if (prefs.getBoolean("flip_to_silence", false)) {
                if (flipController == null) {
                    flipController = FlipSilenceController(context) { silenceRinger() }
                }
                flipController?.start()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Ringing effects start failed", t)
        }
    }

    private fun stopRingingEffects() {
        try {
            FlashCallController.stop()
        } catch (_: Throwable) {
        }
        try {
            flipController?.stop()
        } catch (_: Throwable) {
        }
    }

    private fun silenceRinger() {
        try {
            val context = inCallService?.applicationContext ?: return
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return
            telecom.silenceRinger()
        } catch (t: Throwable) {
            Log.w(TAG, "Silence ringer failed", t)
        }
    }

    private fun cancelAutoAnswer() {
        autoAnswerJob?.cancel()
        autoAnswerJob = null
    }

    private fun maybeAutoAnswer(call: Call) {
        cancelAutoAnswer()
        try {
            val context = inCallService?.applicationContext ?: return
            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("auto_answer_headset", false)) return
            if (!isHeadsetConnected(context)) return
            val delaySecs = prefs.getInt("auto_answer_delay_secs", 5).coerceIn(1, 30)
            autoAnswerJob = scope.launch {
                delay(delaySecs * 1000L)
                try {
                    if (call.state == Call.STATE_RINGING) call.answer(VideoProfile.STATE_AUDIO_ONLY)
                } catch (t: Throwable) {
                    Log.w(TAG, "Auto-answer failed", t)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Auto-answer setup failed", t)
        }
    }

    private fun isHeadsetConnected(context: Context): Boolean {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_BLE_BROADCAST ||
                    device.type == AudioDeviceInfo.TYPE_HEARING_AID
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun maybeAutoRedial(call: Call, number: String, name: String?, causeCode: Int, isOutgoing: Boolean, ringSecs: Long, wasActive: Boolean) {
        if (!isOutgoing || wasActive) return
        // Retryable endings: busy at any point, or a call that rang
        // for a while (10s+) and then ended unanswered — the caller
        // hung up after ringing, not a quick change of mind. There is
        // no NO_ANSWER/CONGESTION constant in DisconnectCause; the
        // ring duration is the signal.
        val retryable = causeCode == DisconnectCause.BUSY ||
            (ringSecs >= 10 && (causeCode == DisconnectCause.LOCAL || causeCode == DisconnectCause.REMOTE || causeCode == DisconnectCause.ERROR))
        if (!retryable) return
        try {
            val context = inCallService?.applicationContext ?: return
            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("auto_redial", false)) return
            val totalAttempts = prefs.getInt("auto_redial_attempts", 3).coerceIn(1, 5)
            val gapSecs = prefs.getInt("auto_redial_gap", 30).coerceIn(10, 120)
            val remaining = AutoRedialManager.chainRemainingFor(number).takeIf { it >= 0 } ?: totalAttempts
            if (remaining <= 0) return
            val handleId = try {
                call.details?.accountHandle?.id
            } catch (_: Throwable) {
                null
            }
            AutoRedialManager.schedule(context, number, name?.takeIf { it.isNotBlank() } ?: number, handleId, remaining, totalAttempts, gapSecs)
        } catch (t: Throwable) {
            Log.w(TAG, "Auto-redial setup failed", t)
        }
    }

    /** Sends a quick-response SMS after declining a call. The caller
     * owns the SEND_SMS permission request; false means "not sent". */
    fun sendQuickResponseSms(number: String, text: String): Boolean {
        return try {
            val context = inCallService?.applicationContext ?: return false
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return false
            if (number.isBlank() || text.isBlank()) return false
            SmsManager.getDefault().sendTextMessage(number, null, text, null, null)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Quick response SMS failed", t)
            false
        }
    }

    /** True when [number] matches a saved contact (PhoneLookup); unknown when blank or unmatched. */
    private fun isKnownCaller(context: Context, number: String): Boolean {
        if (number.isBlank()) return false
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)?.use { it.count > 0 } ?: false
        } catch (t: Throwable) {
            Log.e(TAG, "Contact lookup failed", t)
            false
        }
    }

    /**
     * Starts recording once per call when the user enabled auto-record.
     * Never crashes when the microphone permission is missing: the
     * existing recording status message is shown instead.
     */
    private fun attemptAutoRecord(call: Call) {
        val context = inCallService?.applicationContext ?: return
        try {
            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("auto_record_calls", false)) return
            if (prefs.getBoolean("auto_record_unknown_only", false) && isKnownCaller(context, callNumber.value)) return
            if (CallRecordingManager.isRecording.value) return
            if (call.state != Call.STATE_ACTIVE) return
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(context, CallRecordingManager.statusMessage.value ?: "Microphone permission is required to record calls.", Toast.LENGTH_LONG).show()
                return
            }
            val started = CallRecordingManager.start(context, call, callNumber.value, callerName.value)
            if (!started) {
                Toast.makeText(context, CallRecordingManager.statusMessage.value ?: "Call recording could not start.", Toast.LENGTH_LONG).show()
            }
            inCallService?.updateNotification()
        } catch (t: Throwable) {
            Log.e(TAG, "Auto-record failed", t)
        }
    }

    fun clear() {
        val service = inCallService
        service?.applicationContext?.let { if (CallRecordingManager.isRecording.value) CallRecordingManager.stopIfActive(it) }
        synchronized(lock) {
            calls.keys.toList().forEach { call ->
                try { call.unregisterCallback(callback) } catch (t: Throwable) { Log.w(TAG, "Callback cleanup failed", t) }
                durationJobs.remove(call)?.cancel(); detailsJobs.remove(call)?.cancel()
            }
            calls.clear(); currentCall = null; autoRecordAttempted.clear(); publishLocked(null); inCallService = null
        }
        service?.cancelNotification()
    }
}
