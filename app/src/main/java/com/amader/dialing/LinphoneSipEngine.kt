package com.amader.dialing

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.Manifest
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import org.linphone.core.Account
import org.linphone.core.AccountParams
import org.linphone.core.AudioDevice
import org.linphone.core.AuthInfo
import org.linphone.core.Call
import org.linphone.core.CallParams
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.RegistrationState
import org.linphone.core.TransportType
import java.io.File

/** Small process-wide liblinphone owner for account registration and outgoing audio calls. */
object LinphoneSipEngine {
    private enum class Route { EARPIECE, SPEAKER, BLUETOOTH }
    @Volatile private var requestedRoute: Route = Route.EARPIECE
    private const val BT_TAG = "ShtalkBT"
    @Volatile var status: String = "Not configured"
        private set
    // Dedicated registration flag. The display string is not a state machine:
    // a Progress/Refreshing callback can overwrite it between REGISTER OK and
    // call(), which previously made a perfectly good call fail as "not online".
    @Volatile private var registered = false
    // The account that belongs to the current connect cycle. Nulled at teardown
    // so an in-flight REGISTER OK from the previous account cannot re-arm the
    // engine after the call has ended.
    @Volatile private var currentAccount: Account? = null
    // Incremented for every connect/teardown cycle. Callbacks and delayed
    // teardown retries from an older generation are dropped, so a retry for
    // call N can never clear the account/auth state of call N+1.
    @Volatile private var connectionGeneration: Int = 0
    // Identity of the call whose posted UI events are still allowed to run.
    @Volatile private var callGeneration: Long = 0L
    @Volatile private var lastEventCall: Call? = null
    // Token issued by the notification service when a dial starts. Notification
    // controls carry it and are rejected if they were queued for an older call.
    @Volatile private var controlSession: Long = 0L
    @Volatile private var activeControlSession: Long = -1L
    // Defer account removal while a REGISTER refresh is in flight: Linphone's
    // clearAccounts() does not send Expires:0 in that state, so the provider
    // would keep the line online and never forward incoming calls.
    private var teardownAttempts = 0
    @Volatile var lastError: String = ""
        private set
    @Volatile private var core: Core? = null
    // True when the last call's teardown stopped the liblinphone core. The
    // next outgoing call restarts it, so between calls there is no transport,
    // no keep-alive and no lingering REGISTER on the provider.
    @Volatile private var coreStopped: Boolean = false
    @Volatile private var activeCall: Call? = null
    @Volatile private var secondCall: Call? = null
    @Volatile private var conferenceActive = false
    @Volatile private var manualRecording: Boolean = false
    @Volatile private var activeRecordingFile: File? = null
    @Volatile private var recordingExportStarted: Boolean = false
    // True once any recording segment was captured during the current call,
    // so a recording the user stopped manually is still exported at call end.
    @Volatile private var recordedThisCall: Boolean = false
    @Volatile var recordingActive: Boolean = false
        private set
    @Volatile var recordingError: String = ""
        private set
    @Volatile var callState: Call.State = Call.State.Idle
        private set
    @Volatile var callStartedAt: Long = 0L
        private set
    @Volatile var lastCallDurationSeconds: Int = 0
        private set
    @Volatile var callStateListener: ((Call.State, String) -> Unit)? = null
    // inviteAddressWithParams() can emit a state synchronously before it returns
    // the Call reference. Queue it and replay once activeCall is assigned, so a
    // synchronous Error can never be masked by a manual OutgoingInit.
    @Volatile private var earlyCallState: Call.State? = null
    @Volatile private var earlyCallMessage: String = ""
    // Identity of the call that produced earlyCallState. A stale callback from
    // the just-ended call must never abort a new INVITE.
    @Volatile private var earlyCall: Call? = null
    @Volatile private var autoRecordingStarted: Boolean = false
    @Volatile private var autoRecordArmed: Boolean = true
    @Volatile private var speakerEnabled: Boolean = false
    // Last proximity reading from the in-call screen. Kept here so a headset
    // disconnect can restore the correct handset route even when the Activity
    // has been minimized and its sensor listener is gone.
    @Volatile private var proximityRouteEnabled = false
    @Volatile private var proximityNear = false
    @Volatile private var appContext: Context? = null
    @Volatile var statusListener: ((String, String) -> Unit)? = null
    // Set by the in-call screen so route changes can repaint the source control
    // without the engine ever touching a View from a Linphone thread.
    @Volatile var controlRefreshListener: (() -> Unit)? = null

    // Keep the voice path alive when the app is minimized. Android suspends
    // audio from background apps that do not hold focus + a partial wake lock.
    @Volatile private var callWakeLock: PowerManager.WakeLock? = null
    // A CPU wake lock alone does not keep SIP/RTP packets flowing through
    // Samsung Doze. Hold a low-latency Wi-Fi lock for the whole call as well.
    @Volatile private var callWifiLock: WifiManager.WifiLock? = null
    @Volatile private var focusRequest: AudioFocusRequest? = null
    @Volatile private var audioManagerRef: AudioManager? = null
    @Volatile private var bluetoothRouteActive = false
    // Short critical sections around route intent flags. Linphone calls are made
    // OUTSIDE this lock; the generation is re-checked immediately before devices
    // are assigned so a concurrent speaker tap always wins over a BT callback.
    private val routeLock = Any()
    @Volatile private var routeGeneration: Int = 0
    private val audioModeLock = Any()
    // Live headset state comes from BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.
    // The HFP profile proxy is async, so a headset that connects *during* a call
    // must be detected here — the proxy callback alone misses that case.
    @Volatile private var headsetConnected = false
    // True only while we intentionally tear SCO down (speaker switch / call end),
    // so a late SCO-DISCONNECTED broadcast cannot bounce audio back to Bluetooth.
    @Volatile private var suppressScoFallback = false
    @Volatile private var suppressScoFallbackUntilMs = 0L
    // Samsung keeps the headset as the default for each new call, but honours an
    // explicit "use earpiece/speaker" choice until that call ends.
    @Volatile private var btUserDisabled = false
    @Volatile private var bluetoothUserSelected = false
    @Volatile private var btConnectionReceiverRegistered = false
    // getProfileProxy() can silently never call back. Without a timeout the
    // "connecting" flag stays true forever and no headset is ever detected.
    private val btProfileTimeout = Runnable {
        if (btHeadset == null) {
            Log.d(BT_TAG, "HFP proxy callback timed out - allowing retry")
            btProfileConnecting = false
        }
    }

    // Samsung Phone routes every call to a connected Bluetooth headset via
    // the HFP/SCO profile. liblinphone does not start SCO by itself, so we
    // drive the Android SCO path here and only then hand the SCO device to
    // liblinphone for both mic (input) and speaker (output).
    @Volatile private var btHeadset: BluetoothHeadset? = null
    @Volatile private var btProfileConnecting = false
    @Volatile private var scoReceiverRegistered = false
    @Volatile private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    @Volatile private var audioModeChangedForCall = false
    @Volatile private var scoStartedForCall = false
    // startBluetoothSco() is a REQUEST, not a toggle. On Samsung it can leave
    // isBluetoothScoOn=false while SCO is still coming up; re-calling it every
    // self-heal tick produced CONNECT -> DISCONNECT -> CONNECT churn and no
    // stable route. Issue it at most once per call (or after a real teardown).
    @Volatile private var scoRequestIssued = false
    @Volatile private var scoRequestedAt = 0L
    @Volatile private var legacyScoFallbackTried = false
    // True only after a real SCO_AUDIO_STATE_CONNECTED broadcast. The legacy
    // startBluetoothSco() call is asynchronous; treating it as "connected"
    // made the route code run against a sink that did not exist yet.
    @Volatile private var scoConnected = false
    private val btProfileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            mainHandler.removeCallbacks(btProfileTimeout)
            btHeadset = proxy as? BluetoothHeadset
            btProfileConnecting = false
            headsetConnected = btHeadset?.connectedDevices?.isNotEmpty() == true
            Log.d(BT_TAG, "HFP proxy connected headset=$headsetConnected devices=${try { btHeadset?.connectedDevices?.size } catch (_: Exception) { -1 }}")
            Log.d(BT_TAG, "Available comm devices: ${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) try { (appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.availableCommunicationDevices?.map { it.type } } catch (_: Exception) { null } else "n/a"}")
            // If a call is already live, try to route immediately. SCO may
            // already be on, so no new SCO broadcast will arrive — apply the
            // Linphone route here as well.
            if (hasLiveCall()) {
                startBluetoothScoForCall()
                requestBluetoothRoute()
            }
        }
        override fun onServiceDisconnected(profile: Int) {
            btHeadset = null
            // Allow a later retry. Without this, a headset that disconnects
            // once can never be routed to again for the lifetime of the app.
            btProfileConnecting = false
        }
    }
    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED &&
                action != AudioManager.ACTION_SCO_AUDIO_STATE_CHANGED) return
            val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
            Log.d(BT_TAG, "SCO broadcast state=$state liveCall=${hasLiveCall()}")
            when (state) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                    // Guard FIRST: a broadcast delivered after the call ended
                    // must not leave stale SCO flags for the next call.
                    if (!hasLiveCall()) return
                    scoConnected = true
                    scoStartedForCall = true
                    // A real connect ends any teardown suppression window.
                    suppressScoFallback = false
                    suppressScoFallbackUntilMs = 0L
                    // SCO is up: pin Android's voice path to the headset now,
                    // then route both mic and speaker in Linphone. The short
                    // retry burst covers devices that enumerate the sink late.
                    setCommunicationDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
                    requestBluetoothRouteWithBurst()
                }
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                    scoConnected = false
                    scoStartedForCall = false
                    if (!hasLiveCall()) return
                    // A DISCONNECTED caused by our own teardown is consumed
                    // exactly once here. No fixed timer: a late Samsung
                    // broadcast can otherwise undo a deliberate speaker switch.
                    if (suppressScoFallback) {
                        val expected = System.currentTimeMillis() <= suppressScoFallbackUntilMs
                        suppressScoFallback = false
                        suppressScoFallbackUntilMs = 0L
                        if (expected) return
                    }
                    // Headset dropped mid-call: only hand back to the handset if
                    // Android/Linphone actually believed the SCO path was live.
                    val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                    @Suppress("DEPRECATION")
                    val legacyScoOn = try { am.isBluetoothScoOn } catch (_: Exception) { false }
                    val commIsSco = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        try { am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } catch (_: Exception) { false }
                    } else false
                    if (legacyScoOn || commIsSco || bluetoothRouteActive || isBluetooth) fallbackFromBluetooth()
                }
            }
        }
    }

    /** A headset can connect after the call has already started. The HFP
     *  profile proxy callback is unreliable for that, so listen to the
     *  platform broadcast directly and transfer the live call automatically. */
    private val btConnectionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED) return
            val btState = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            Log.d(BT_TAG, "HFP connection broadcast state=$btState liveCall=${hasLiveCall()}")
            when (btState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    headsetConnected = true
                    // A phone held to the ear owns the route. Merely seeing
                    // HFP connect must not steal the live call from earpiece
                    // and move it to Bluetooth in the middle of a call.
                    if (hasLiveCall() && (!proximityNear || bluetoothUserSelected) && !btUserDisabled) {
                        // A headset connected mid-call always wins over the
                        // proximity/speaker route: Shtalk audio must be on BT.
                        synchronized(routeLock) {
                            ++routeGeneration
                            btUserDisabled = false
                            speakerEnabled = false
                        }
                        // A headset that appeared mid-call needs a fresh SCO
                        // request; an earlier "no headset" attempt must not
                        // block it. Retry briefly because Samsung often publishes
                        // the SCO sink a beat after HFP says "connected".
                        scoRequestIssued = false
                        scoConnected = false
                        legacyScoFallbackTried = false
                        suppressScoFallback = false
                        suppressScoFallbackUntilMs = 0L
                        startBluetoothScoForCall()
                        requestBluetoothRouteWithBurst()
                        notifyControlRefresh()
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    headsetConnected = false
                    if (hasLiveCall() && (bluetoothRouteActive || isBluetooth || scoStartedForCall)) {
                        fallbackFromBluetooth()
                        // With no headset, the stored ear/speaker position decides
                        // the handset route.
                        mainHandler.postDelayed({ reapplyStoredProximityRoute() }, 250L)
                    }
                }
            }
        }
    }

    fun hasLiveCall(): Boolean {
        val s = callState
        return activeCall != null && s != Call.State.Idle && s != Call.State.End &&
            s != Call.State.Error && s != Call.State.Released
    }

    fun callQualitySummary(): String {
        val call = activeCall ?: return "Network: waiting"
        return try {
            val quality = call.currentQuality
            val stats = call.audioStats
            val level = when {
                quality >= 4.0f -> "Excellent"
                quality >= 3.0f -> "Good"
                quality >= 2.0f -> "Fair"
                else -> "Poor"
            }
            val loss = ((stats?.receiverLossRate ?: 0f) * 100f).coerceAtLeast(0f)
            val jitter = stats?.receiverInterarrivalJitter ?: 0f
            val rtt = stats?.roundTripDelay ?: 0f
            "$level · ${rtt.toInt()}ms · loss ${"%.1f".format(java.util.Locale.US,loss)}% · jitter ${jitter.toInt()}ms"
        } catch (_: Exception) {
            "Network: unavailable"
        }
    }

    /** Issued by SipCallNotificationService.start() before connectForCall().
     *  Every notification control carries this token; an action queued for a
     *  previous dial is therefore rejected even if its PendingIntent survived.
     *  Publish it as current immediately, so controls also work while the SIP
     *  line is still registering ("Connecting…"), not only after INVITE. */
    fun beginControlSession(): Long = synchronized(this) {
        ++controlSession
        activeControlSession = controlSession
        controlSession
    }

    fun isCurrentControlSession(session: Long): Boolean =
        session != Long.MIN_VALUE && session == activeControlSession &&
            (hasLiveCall() || pendingOutgoing != null)

    /** Notification End must cancel a dial that has not produced a call yet;
     *  hangup() alone is a no-op while REGISTER is still in flight. */
    fun endCallOrPending() {
        if (hasLiveCall()) hangup() else cancelPendingCall()
    }

    private fun cancelPendingCall() {
        cancelPending()
        registered = false
        publish("Call cancelled", "")
        disconnectAfterCall()
    }

    /** The in-call control card mirrors the real route, not the tap. Post on
     *  the UI thread so a Linphone callback can never touch views directly. */
    private fun notifyControlRefresh() {
        mainHandler.post { controlRefreshListener?.invoke() }
    }

    // Shtalk keeps the SIP account registered ONLY for the lifetime of an
    // outgoing call. While idle there is no REGISTER on the wire, so the SIP
    // provider is free to forward incoming calls to the user's mobile number.
    @Volatile private var pendingOutgoing: ((Boolean, String) -> Unit)? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var pendingTimeout: Runnable? = null
    // True once an INVITE was actually attempted for the current connect.
    // Guards the "late REGISTER OK" check so it cannot kill registration before
    // MainActivity has had a chance to place the call.
    @Volatile private var outgoingCallAttempted = false
    // Safety net: if registration succeeds but no call ever starts (callback
    // lost, screen left, invite never sent), unregister anyway. Without this the
    // provider sees us online forever and incoming calls are not forwarded.
    private val idleUnregisterWatchdog = Runnable {
        val gen = connectionGeneration
        if (connectionGeneration == gen && noLiveCall()) disconnectAfterCall(gen)
    }

    private fun noLiveCall(): Boolean {
        val s = callState
        return activeCall == null && (s == Call.State.Idle || s == Call.State.End ||
            s == Call.State.Error || s == Call.State.Released)
    }

    @Synchronized
    fun initialize(context: Context) {
        appContext = context.applicationContext
        val existing = core
        if (existing != null) {
            // A previous call ended and hard-stopped the core. Bring the same
            // core back up for this dial; the account is added afterwards.
            if (coreStopped) {
                try {
                    existing.start()
                    coreStopped = false
                } catch (_: Exception) { }
            }
            return
        }
        setupBluetooth(context.applicationContext)
        val factory = Factory.instance()
        val created = factory.createCore(null, null, context.applicationContext)
        // liblinphone can restore accounts from its default config file. Never
        // allow an idle app to stay registered (that would break call forwarding).
        try { created.clearAccounts(); created.clearAllAuthInfo() } catch (_: Exception) {}
        publish("Idle / not registered", "")
        created.addListener(object : CoreListenerStub() {
            override fun onAccountRegistrationStateChanged(core: Core, account: Account, state: RegistrationState, message: String) {
                // Ignore a response that belongs to a cleared connection.
                // disconnectAfterCall() nulls currentAccount under the same
                // lock, so an in-flight OK from the old account is dropped.
                // Wrapper identity is stable in Linphone 5.x.
                // Capture the connection generation at entry. Any callback that
                // arrives after a teardown/redial changed it is stale, even if the
                // wrapper happens to still be referenced somewhere.
                val gen = connectionGeneration
                if (connectionGeneration != gen || currentAccount == null || account !== currentAccount) return
                when (state) {
                    RegistrationState.Progress, RegistrationState.Refreshing -> {
                        // Never flicker the in-call UI with registration noise.
                        if (noLiveCall()) publish("Connecting for call", message)
                    }
                    RegistrationState.Ok -> {
                        // A synchronous OK delivered from addAccount() can arrive
                        // before accountList reflects the new wrapper. Being the
                        // installed currentAccount for this generation is proof
                        // enough at that instant.
                        val accountStillLive =
                            (account === currentAccount && connectionGeneration == gen) || try {
                                core?.accountList?.any { it === account && it.state == RegistrationState.Ok } == true
                            } catch (_: Exception) { false }
                        if (!accountStillLive) {
                            registered = false
                            publish("Idle / not registered", "")
                            return
                        }
                        // Registration that completed after the call vanished
                        // must never be advertised or left on the wire.
                        if (pendingOutgoing == null && noLiveCall()) {
                            disconnectAfterCall(gen)
                            return
                        }
                        registered = true
                        publish("Registered / Online", "")
                        finishOutgoing(gen, true, "")
                        if (pendingOutgoing == null && noLiveCall()) disconnectAfterCall(gen)
                    }
                    RegistrationState.Failed -> {
                        registered = false
                        publish("Failed", message)
                        val reason = message.ifBlank { "SIP registration failed" }
                        finishOutgoing(gen, false, reason)
                        // A REGISTER refresh can fail *during* a live call.
                        // Clearing accounts there kills re-INVITE/hold/DTMF and
                        // pushes the line online/offline mid-dialog.
                        if (noLiveCall()) disconnectAfterCall(gen)
                    }
                    RegistrationState.Cleared -> {
                        registered = false
                        publish("Idle / not registered", message)
                    }
                    else -> Unit
                }
            }

            override fun onCallStateChanged(core: Core, call: Call, state: Call.State, message: String) {
                handleCallState(call, state, message)
            }
        })
        // Publish the core BEFORE start(): a fast REGISTER OK can be delivered
        // from start() itself, and the listener must see a fully set-up engine.
        core = created
        created.start()
    }

    /** Only a state beyond OutgoingInit is worth replaying over the manual
     *  fallback. Terminal states are always replayed so a synchronous failure
     *  cannot leave a phantom call holding audio and the registration open. */
    private fun isAdvancedCallState(s: Call.State): Boolean = when (s) {
        Call.State.Idle, Call.State.OutgoingInit -> false
        else -> true
    }

    private fun handleCallState(call: Call, state: Call.State, message: String) {
        // Incoming SIP calls are intentionally unsupported in this
        // dialer. Reject them immediately so the phone never rings for
        // an incoming SIP invite and no media or recording starts.
        if (state == Call.State.IncomingReceived) {
            // Incoming SIP calls stay unsupported (they are forwarded to the
            // mobile number), but give a strong, unmistakable in-app haptic so
            // the user can actually feel that an invite arrived and was rejected.
            strongHaptic()
            // Reject ONLY this invite. A second INVITE during a live
            // outgoing call used to null activeCall, clear the listener
            // and unregister mid-dialog — killing the real call.
            try { call.terminate() } catch (_: Exception) { }
            return
        }
        // Every other callback must belong to the call we are running.
        // Stale states from a previous/rejected call are ignored.
        val current = activeCall
        if (current == null) {
            if (!outgoingCallAttempted) return
            // inviteAddressWithParams() can emit synchronously before it returns
            // the Call reference. Remember the most advanced state and replay it
            // in call() once activeCall has been assigned — but only for THAT
            // call. A late Released/Error from the previous call used to land
            // here, be replayed, and abort the new INVITE mid-connect.
            val known = earlyCall
            if (known == null || known === call) {
                earlyCall = call
                if (earlyCallState == null || !isAdvancedCallState(earlyCallState!!) || isAdvancedCallState(state)) {
                    earlyCallState = state
                    earlyCallMessage = message
                }
            }
            return
        } else if (call !== current) return
        // The UI listener is intentionally NOT cleared here: only a
        // genuine call-end (below) may detach it.
        callState = state
        // Pin the event to THIS call. A terminal callback from call A that was
        // queued on the main thread must never reach (or clear through) the
        // listener that call B installed in the meantime.
        val eventGen = callGeneration
        val eventCall = call
        if (state == Call.State.StreamsRunning && callStartedAt == 0L) {
            callStartedAt = System.currentTimeMillis()
            lastCallDurationSeconds = 0
            // Samsung Phone routes a call to a connected Bluetooth
            // headset automatically. liblinphone needs BOTH input and
            // output set explicitly or the mic stays on the earpiece
            // and the far end cannot hear the caller.
            // If SCO is already connected, route now; otherwise the
            // SCO receiver will route as soon as the headset is up.
            try {
                startBluetoothScoForCall()
                requestBluetoothRoute()
            } catch (_: Exception) { }
            // activeCall is assigned later in this callback, so wait a beat and
            // apply a near/far reading that arrived while the line was connecting.
            mainHandler.postDelayed({ reapplyProximityIfNeeded() }, 200L)
        }
        if ((state == Call.State.End || state == Call.State.Error || state == Call.State.Released) && callStartedAt > 0L) {
            lastCallDurationSeconds = ((System.currentTimeMillis() - callStartedAt) / 1_000L).toInt().coerceAtLeast(0)
        }
        // Linphone callbacks arrive on its own thread; never invoke UI
        // listeners there even if today's caller happens to wrap them.
        val terminal = state == Call.State.End || state == Call.State.Error || state == Call.State.Released
        mainHandler.post {
            if (callGeneration == eventGen && lastEventCall === eventCall) {
                callStateListener?.invoke(state, message)
            }
        }
        activeCall = if (terminal) null else call
        // One idempotent finalizer for ALL terminal states. Calls that jump
        // straight to Released used to skip stop/export and lose the WAV.
        if (terminal) {
            finishRecording(call)
            resetRecordingFlags()
            // The old 35 ms tick was too weak to notice in a pocket.
            strongHaptic()
            proximityRouteEnabled = false
        }
        if (state == Call.State.Error) publish(status, "Call failed: $message")
        if (terminal) {
            // Call finished — unregister right away so the provider can
            // forward any incoming SIP call to the mobile number again.
            disconnectAfterCall()
            releaseCallAudio()
            stopBluetoothScoForCall()
            bluetoothRouteActive = false
            speakerEnabled = false
            // Reset on EVERY terminal state. A call that jumps straight
            // to Released would otherwise leave a stale timestamp that
            // breaks the timer/notification of the next call.
            callStartedAt = 0L
        }
        // Auto-record only on the FIRST StreamsRunning. Hold/resume used to
        // restart a recording the user had deliberately stopped, and a
        // rejected "already recording" set recordingActive=false so the final
        // export was skipped entirely.
        if (state == Call.State.StreamsRunning && autoRecordArmed && !autoRecordingStarted &&
            call.params.recordFile?.isNotBlank() == true) {
            // Claim the auto-start flag first, then let the synchronized helper
            // decide: a manual toggle may already have claimed the recording.
            synchronized(this) { autoRecordingStarted = true }
            startRecordingFor(call)
        }
    }

    /**
     * Registers only long enough to place ONE outgoing call. Between calls the
     * liblinphone account list is empty, so no REGISTER is kept alive and the
     * SIP provider is free to forward incoming calls to the mobile number.
     */
    @Synchronized
    fun connectForCall(
        context: Context,
        username: String,
        authUser: String,
        password: String,
        domain: String,
        transportName: String,
        onReady: (Boolean, String) -> Unit
    ) {
        val host = domain.trim().removePrefix("sip:").removePrefix("sips:").substringBefore(';')
        if (username.isBlank() || password.isBlank() || host.isBlank()) {
            // A previous connect attempt must not survive this validation
            // failure and place a call unexpectedly a few seconds later.
            disconnectAfterCall()
            onReady(false, "Server, username and password are required")
            return
        }
        if (hasLiveCall()) {
            // Re-registering mid-dialog drops the live call's registration and
            // breaks hold/re-INVITE. Keep the existing line untouched.
            onReady(false, "A call is already in progress")
            return
        }
        cancelPending()
        // New connect generation: any delayed teardown or registration callback
        // from the previous attempt is now invalid.
        val gen = ++connectionGeneration
        outgoingCallAttempted = false
        teardownAttempts = 0
        currentAccount = null
        // Arm the one-shot listener BEFORE addAccount(), so a very fast
        // success/failure callback can never be dropped.
        pendingOutgoing = onReady
        pendingTimeout = Runnable { finishOutgoing(gen, false, "SIP connect timed out") }
            .also { mainHandler.postDelayed(it, 10_000L) }
        try {
            initialize(context)
            val engine = core ?: error("SIP core did not initialize")
            engine.clearAccounts()
            engine.clearAllAuthInfo()
            val factory = Factory.instance()
            val auth: AuthInfo = factory.createAuthInfo(username.trim(), authUser.trim().ifBlank { username.trim() }, password, null, null, host)
            engine.addAuthInfo(auth)
            val params: AccountParams = engine.createAccountParams()
            val identity = factory.createAddress("sip:${username.trim()}@$host") ?: error("Invalid SIP identity")
            val server = factory.createAddress("sip:$host") ?: error("Invalid SIP server")
            params.identityAddress = identity
            params.serverAddress = server
            val selectedTransport=if(transportName.equals("AUTO",true)) autoTransport(context) else transportName.uppercase()
            publish("Connecting for call", "Network auto-optimizer: ${networkRoute(context)} · SIP $selectedTransport")
            params.transport = when (selectedTransport) {
                "TCP" -> TransportType.Tcp
                "TLS" -> TransportType.Tls
                else -> TransportType.Udp
            }
            params.isRegisterEnabled = true
            val account = engine.createAccount(params)
            // Install account AND generation before addAccount(): liblinphone can
            // deliver REGISTER OK synchronously from addAccount(), and the old
            // ordering dropped that callback because currentAccount was still null.
            currentAccount = account
            val result = engine.addAccount(account)
            if (result != 0) {
                if (connectionGeneration == gen) currentAccount = null
                error("Could not add SIP account (error $result)")
            }
            engine.defaultAccount = account
            publish("Connecting for call", "Opening SIP line via $selectedTransport")
        } catch (e: Exception) {
            publish("Failed", e.localizedMessage ?: "SIP setup failed")
            disconnectAfterCall(gen)
            onReady(false, e.localizedMessage ?: "SIP setup failed")
        }
    }

    @Synchronized
    private fun finishOutgoing(gen: Int, ok: Boolean, message: String) {
        if (gen != connectionGeneration) return
        val cb = pendingOutgoing ?: return
        pendingOutgoing = null
        pendingTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingTimeout = null
        if (ok) {
            // Registration alone must never outlive a call that never starts.
            mainHandler.postDelayed(idleUnregisterWatchdog, 15_000L)
        } else disconnectAfterCall(gen)
        cb(ok, message)
    }

    @Synchronized
    private fun cancelPending() {
        pendingOutgoing = null
        pendingTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingTimeout = null
        // A watchdog armed by connection N must never survive into N+1.
        mainHandler.removeCallbacks(idleUnregisterWatchdog)
    }

    /** Drops the account (un-REGISTER) the moment a call is over or fails. */
    @Synchronized
    fun disconnectAfterCall() = disconnectAfterCall(connectionGeneration)

    @Synchronized
    private fun disconnectAfterCall(expectedGen: Int) {
        // A retry/callback captured from an older connect cycle must not clear
        // the account or auth state of the cycle that is now current.
        if (expectedGen != connectionGeneration) return
        val gen = ++connectionGeneration
        cancelPending()
        mainHandler.removeCallbacks(idleUnregisterWatchdog)
        outgoingCallAttempted = false
        registered = false
        // From this moment on, no registration callback belongs to us.
        currentAccount = null
        // Kill EVERY leg, not just the tracked one. A conference, a held
        // second call or a stuck dialog would otherwise keep media and the
        // account alive after the visible call has already ended.
        try {
            core?.terminateAllCalls()
        } catch (_: Exception) { }
        activeCall = null
        secondCall = null
        conferenceActive = false
        Log.d("ShtalkSIP", "teardown gen=$gen: all calls terminated, unregistering")
        // Keep the terminal state for the notification service and the call
        // screen to observe. hasLiveCall() already reports false because the
        // call references are cleared, so state=Idle here would hide the end
        // from the service poll and leave a stale call pill.
        publish("Idle / not registered", "")
        finishTeardown(gen)
    }

    /** Waits until the explicit un-REGISTER (Expires:0) has actually settled,
     *  then wipes accounts/auth and hard-stops the core. Nothing keeps a
     *  registration alive between calls. */
    @Synchronized
    private fun finishTeardown(gen: Int) {
        if (gen != connectionGeneration) return
        val engine = core ?: return
        val accounts = try { engine.accountList } catch (_: Exception) { null } ?: emptyArray()
        if (accounts.isEmpty()) {
            hardStopCore(gen)
            return
        }
        var waiting = false
        for (account in accounts) {
            val state = try { account.state } catch (_: Exception) { RegistrationState.None }
            // pauseRegister() sends REGISTER with Expires:0. Clearing the
            // account before that transaction settles can cancel it, leaving
            // the provider convinced the line is still online.
            try {
                if (state == RegistrationState.Ok || state == RegistrationState.Refreshing ||
                    state == RegistrationState.Progress || state == RegistrationState.None) {
                    account.pauseRegister()
                }
            } catch (_: Exception) { }
            if (state == RegistrationState.Ok || state == RegistrationState.Refreshing ||
                state == RegistrationState.Progress) waiting = true
        }
        if (waiting && teardownAttempts < 24) {
            teardownAttempts++
            mainHandler.postDelayed({
                if (connectionGeneration == gen) finishTeardown(gen)
            }, 250L)
            return
        }
        teardownAttempts = 0
        try { engine.clearAccounts() } catch (_: Exception) { }
        // Let the un-REGISTER flush over the network, then stop the core so
        // liblinphone cannot send a later keep-alive/refresh on its own.
        mainHandler.postDelayed({
            if (connectionGeneration == gen) hardStopCore(gen)
        }, 600L)
    }

    @Synchronized
    private fun hardStopCore(gen: Int) {
        if (gen != connectionGeneration) return
        // Never call core.stop() inside a liblinphone callback thread: it joins
        // native threads. Move the final stop to the main thread instead.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hardStopCore(gen) }
            return
        }
        val engine = core ?: return
        try { engine.clearAccounts() } catch (_: Exception) { }
        try { engine.clearAllAuthInfo() } catch (_: Exception) { }
        try { engine.stop() } catch (_: Exception) { }
        coreStopped = true
        registered = false
        currentAccount = null
        Log.d("ShtalkSIP", "engine hard-stopped gen=$gen: no accounts, no auth, no transport")
        publish("Idle / not registered", "")
    }

    fun call(context: Context, target: String, domain: String): Boolean {
        // A double-tap must never create a second INVITE and overwrite activeCall.
        if (hasLiveCall()) return false
        val engine = core ?: run {
            publish("Failed", "Configure and register a SIP account first")
            disconnectAfterCall()
            return false
        }
        if (!registered) {
            publish(status, if (lastError.isNotBlank()) lastError else "SIP account is not registered")
            // Registration that never produced a call must not stay on the wire.
            disconnectAfterCall()
            return false
        }
        // Fresh identity for posted UI events and notification controls, and a
        // fresh route generation so delayed callbacks from the last call cannot
        // reinstall Bluetooth audio over this call's initial route.
        callGeneration++
        activeControlSession = controlSession
        synchronized(routeLock) { routeGeneration++ }
        resetRecordingFlags()
        // Own the pre-call audio mode exactly once for this call. If another app
        // changes mode mid-call, ensureCommunicationMode() must not capture it
        // as the value to restore when we hang up.
        synchronized(audioModeLock) {
            previousAudioMode = AudioManager.MODE_NORMAL
            audioModeChangedForCall = false
        }
        return try {
            val host = domain.trim().removePrefix("sip:").removePrefix("sips:").substringBefore(';')
            val uri = if (target.startsWith("sip:", true) || target.startsWith("sips:", true)) target else "sip:${target.trim()}@$host"
            val address = Factory.instance().createAddress(uri) ?: error("Invalid SIP destination")
            val params = engine.createCallParams(null) ?: error("Could not create SIP call options")
            val folder = File(context.getExternalFilesDir(null) ?: context.filesDir, "CallRecordings").apply { mkdirs() }
            val safeTarget=target.replace(Regex("[^A-Za-z0-9+_-]"),"_").take(32).ifBlank{"call"}
            val recordingFile=File(folder, "SIP_${safeTarget}_${System.currentTimeMillis()}.wav")
            val recordKey=target.filter(Char::isDigit).takeLast(11)
            val autoRecordDisabled=context.getSharedPreferences("recording_settings",Context.MODE_PRIVATE)
                .getBoolean("auto_disabled_$recordKey",false)
            autoRecordArmed=!autoRecordDisabled
            params.recordFile = recordingFile.absolutePath
            activeRecordingFile=recordingFile
            // Arm these BEFORE inviteAddressWithParams(): Linphone can emit its
            // first state synchronously, while activeCall is still null.
            earlyCallState = null
            earlyCallMessage = ""
            earlyCall = null
            lastCallDurationSeconds = 0
            outgoingCallAttempted = true
            val call = engine.inviteAddressWithParams(address, params) ?: error("Could not start SIP call")
            mainHandler.removeCallbacks(idleUnregisterWatchdog)
            callStartedAt = 0L
            activeCall = call
            lastEventCall = call
            // Each call starts with the Samsung default: auto-route to a
            // connected headset, handset otherwise.
            btUserDisabled = false
            bluetoothUserSelected = false
            bluetoothRouteActive = false
            requestedRoute = if (hasConnectedHeadset()) Route.BLUETOOTH else Route.EARPIECE
            speakerEnabled = false
            scoConnected = false
            scoRequestIssued = false
            scoRequestedAt = 0L
            legacyScoFallbackTried = false
            suppressScoFallback = false
            suppressScoFallbackUntilMs = 0L
            // Ignore early callbacks belonging to a different (stale) Call.
            val early = if (earlyCall === call) earlyCallState else null
            val earlyMsg = earlyCallMessage
            earlyCallState = null
            earlyCallMessage = ""
            earlyCall = null
            // Never overwrite an already advanced (or terminal) state with a
            // manual OutgoingInit.
            callState = if (early != null && isAdvancedCallState(early)) early else Call.State.OutgoingInit
            if (early != null && isAdvancedCallState(early)) {
                handleCallState(call, early, earlyMsg)
                if (early == Call.State.Error || early == Call.State.End || early == Call.State.Released) return false
            }
            // acquireCallAudio() skips a call that is still Idle. The state
            // callback has not necessarily fired yet at this point, so mark the
            // outgoing call explicitly before taking focus / the wake lock.
            acquireCallAudio()
            // Route to a connected Bluetooth headset the same way the system
            // dialer does: start HFP/SCO early so the device appears in
            // liblinphone's list before media starts.
            startBluetoothScoForCall()
            true
        } catch (e: Exception) {
            publish(status, e.localizedMessage ?: "Could not start SIP call")
            disconnectAfterCall()
            return false
        }
    }

    /** Places a second outgoing SIP leg while the first leg is held. */
    fun startSecondCall(target:String, domain:String):Boolean {
        val engine=core ?: return false
        val first=activeCall ?: return false
        if(secondCall!=null || conferenceActive) return false
        return try {
            first.pause()
            val host=domain.trim().removePrefix("sip:").removePrefix("sips:").substringBefore(';')
            val uri=if(target.startsWith("sip:",true)||target.startsWith("sips:",true))target else "sip:${target.trim()}@$host"
            val address=Factory.instance().createAddress(uri) ?: return false
            val params=engine.createCallParams(null) ?: return false
            val call=engine.inviteAddressWithParams(address,params) ?: return false
            // Keep the held first leg reachable for swap/merge/hangup.
            secondCall=first
            activeCall=call
            callState=Call.State.OutgoingInit
            notifyControlRefresh()
            true
        } catch(_:Exception){ false }
    }
    fun hasSecondCall():Boolean = secondCall!=null
    fun isConferenceActive():Boolean = conferenceActive || try{core?.isInConference==true}catch(_:Exception){false}
    fun swapCalls():Boolean {
        val first=activeCall ?: return false
        val other=secondCall ?: return false
        return try { first.pause(); other.resume(); activeCall=other; secondCall=first; notifyControlRefresh(); true } catch(_:Exception){false}
    }
    fun mergeCalls():Boolean {
        val engine=core ?: return false
        if(activeCall==null || secondCall==null)return false
        return try { val result=engine.addAllToConference(); conferenceActive=result==0; notifyControlRefresh(); conferenceActive } catch(_:Exception){false}
    }

    // Read-only state mirrors so the in-call UI can highlight active controls.
    val isMuted: Boolean get() = try { activeCall?.microphoneMuted == true } catch (_: Exception) { false }
    // Read the actual live output for the UI. A requested route is not
    // considered active until Linphone confirms it.
    val isSpeaker: Boolean get() = speakerEnabled &&
        try { activeCall?.outputAudioDevice?.type == AudioDevice.Type.Speaker } catch (_: Exception) { false }
    val isHeld: Boolean get() { val s = activeCall?.state; return s == Call.State.Paused || s == Call.State.PausedByRemote }
    val isBluetooth: Boolean get() = bluetoothRouteActive || try { activeCall?.outputAudioDevice?.type == AudioDevice.Type.Bluetooth } catch (_: Exception) { false }
    /** A connected HFP headset, not merely a paired A2DP speaker. Proximity
     *  routing must stay out of the way while this is true. */
    val isBluetoothConnected: Boolean
        get() = !btUserDisabled && (headsetConnected || hasConnectedHeadset())

    fun hangup() {
        // A conference has more legs than active/second; terminateAllCalls()
        // makes the End button end the whole session, not just the focused leg.
        try {
            if (conferenceActive) core?.terminateAllCalls()
        } catch (_: Exception) { }
        try { activeCall?.terminate() } catch (_: Exception) { }
        if(secondCall!=null && secondCall!==activeCall)try{secondCall?.terminate()}catch(_:Exception){}
    }

    /** Near to the ear = earpiece; away from the ear = speaker. A connected
     *  Bluetooth headset wins, so proximity never steals audio from it. */
    fun routeForProximity(near: Boolean): Boolean {
        // Store the reading even before the SIP line is live. A sensor event that
        // arrives while the call is still connecting must not be lost: once the
        // call starts, reapplyProximityIfNeeded() puts it on the right device.
        proximityRouteEnabled = true
        proximityNear = near
        if (near) {
            // Near is always handset earpiece. Suppress automatic HFP
            // re-selection until the user explicitly taps Bluetooth.
            synchronized(routeLock) {
                ++routeGeneration
                btUserDisabled = true
                bluetoothUserSelected = false
                bluetoothRouteActive = false
                requestedRoute = Route.EARPIECE
                speakerEnabled = false
            }
            if (hasLiveCall()) teardownSco(false, clearCommunicationDevice = false)
        } else {
            // Far follows the explicit handset far rule; it must not
            // automatically jump to a connected Bluetooth device either.
            synchronized(routeLock) {
                ++routeGeneration
                requestedRoute = Route.SPEAKER
                speakerEnabled = true
            }
        }
        return reapplyProximityIfNeeded()
    }

    /** Re-apply the last sensor reading when a call becomes live, the call UI is
     *  reopened, or a Bluetooth headset disappears. A manual speaker tap clears
     *  proximityRouteEnabled so it cannot be overwritten by a late callback. */
    fun reapplyProximityIfNeeded(): Boolean {
        if (!proximityRouteEnabled || !hasLiveCall()) return false
        // A connected headset owns the audio for the whole call. Clear any old
        // speaker choice before proximity can be ignored, otherwise a previous
        // speaker tap would keep keepAudioAlive() from ever re-requesting SCO.
        if (isBluetoothConnected && (!proximityNear || bluetoothUserSelected) && !btUserDisabled) {
            synchronized(routeLock) {
                ++routeGeneration
                speakerEnabled = false
                btUserDisabled = false
                requestedRoute = Route.BLUETOOTH
            }
            requestBluetoothRouteWithBurst()
            notifyControlRefresh()
            return true
        }
        val engine = core ?: return false
        val call = activeCall ?: return false
        synchronized(routeLock) {
            ++routeGeneration
            speakerEnabled = !proximityNear
            btUserDisabled = proximityNear
            requestedRoute = if (proximityNear) Route.EARPIECE else Route.SPEAKER
        }
        return try {
            routeCallToInternal(
                engine,
                call,
                if (proximityNear) AudioDevice.Type.Earpiece else AudioDevice.Type.Speaker
            )
            notifyControlRefresh()
            true
        } catch (_: Exception) { false }
    }

    /** After a headset disappears, restore the last ear/speaker position. */
    private fun reapplyStoredProximityRoute() {
        reapplyProximityIfNeeded()
    }

    /** Repair only a read-back mismatch. Polling must never promote a call to
     * loudspeaker; it may only restore the last proximity decision. */
    private fun repairAutomaticRouteIfNeeded() {
        if (!proximityRouteEnabled || !hasLiveCall()) return
        val wanted=when {
            isBluetoothConnected && !btUserDisabled -> AudioDevice.Type.Bluetooth
            proximityNear -> AudioDevice.Type.Earpiece
            else -> AudioDevice.Type.Speaker
        }
        val actual=try { activeCall?.outputAudioDevice?.type } catch (_: Exception) { null }
        if(actual!=wanted) reapplyProximityIfNeeded()
    }

    /** All recording flags move together: at call start and in the finalizer. */
    private fun resetRecordingFlags() {
        synchronized(this) {
            manualRecording = false
            recordingActive = false
            recordingExportStarted = false
            recordingError = ""
            autoRecordingStarted = false
            autoRecordArmed = true
            recordedThisCall = false
        }
    }

    /** Claim the start under the engine lock, call Linphone outside it. The
     *  reservation prevents an auto-start and a manual tap from both issuing
     *  startRecording() for the same file. */
    private fun startRecordingFor(call: Call): Boolean {
        if(callState!=Call.State.StreamsRunning){recordingError="Recording is available after call connects";publish(status,recordingError);return false}
        if(call.params.recordFile.isNullOrBlank()){
            val folder=File(appContext?.getExternalFilesDir(null)?:appContext?.filesDir,"CallRecordings").apply{mkdirs()}
            val file=File(folder,"SIP_manual_${System.currentTimeMillis()}.wav");call.params.recordFile=file.absolutePath;activeRecordingFile=file
        }
        val claimed = synchronized(this) {
            if (manualRecording || recordingActive ||
                try { call.isRecording } catch (_: Exception) { false }) false
            else {
                manualRecording = true
                recordingActive = true
                true
            }
        }
        if (!claimed) return false
        return try {
            call.startRecording()
            synchronized(this) { recordingExportStarted = false; recordingError = ""; recordedThisCall = true }
            true
        } catch (e: Exception) {
            synchronized(this) {
                manualRecording = false
                recordingActive = false
                recordingError = e.localizedMessage ?: "Recording could not start"
            }
            publish(status, recordingError)
            false
        }
    }

    private fun stopRecordingFor(call: Call, export: Boolean = false): Boolean {
        val wasRecording = synchronized(this) {
            val active = manualRecording || recordingActive ||
                try { call.isRecording } catch (_: Exception) { false }
            manualRecording = false
            recordingActive = false
            active
        }
        if (wasRecording) {
            try { call.stopRecording() } catch (_: Exception) { }
        }
        // Export ONCE at call end. Exporting on every manual stop produced a
        // partial copy plus "name (1).wav" after a stop/restart mid-call.
        if (export && (wasRecording || recordedThisCall)) {
            exportRecordingToSelectedFolder(activeRecordingFile)
        }
        return false
    }

    /** Idempotent stop+export for every terminal call state. */
    private fun finishRecording(call: Call) { stopRecordingFor(call, export = true) }

    fun toggleRecording(): Boolean {
        val call = activeCall ?: return false
        val stopping = synchronized(this) { manualRecording || recordingActive }
        return if (stopping) stopRecordingFor(call) else startRecordingFor(call)
    }

    /** Keep Linphone's file-based recording path, then copy the finalized WAV
     *  into the user-selected SAF folder after recording stops. */
    private fun exportRecordingToSelectedFolder(file:File?){
        val source=file?:return
        val context=appContext?:return
        val treeUri=context.getSharedPreferences("recording_settings",Context.MODE_PRIVATE)
            .getString("tree_uri",null)?.let(android.net.Uri::parse)?:return
        synchronized(this){
            if(recordingExportStarted)return
            recordingExportStarted=true
        }
        Thread({
            try{
                if(!source.exists()||source.length()<=0L)return@Thread
                val resolver=context.contentResolver
                val treeId=android.provider.DocumentsContract.getTreeDocumentId(treeUri)
                val parent=android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri,treeId)
                val destination=android.provider.DocumentsContract.createDocument(
                    resolver,parent,"audio/wav",source.name
                )?:error("Could not create a recording in the selected folder")
                val output=resolver.openOutputStream(destination,"w")?:error("Could not open the selected folder")
                source.inputStream().use{input->output.use{input.copyTo(it)}}
                Log.i(BT_TAG,"Recording copied to selected folder")
            }catch(e:Exception){
                // Avoid exception messages/stack traces here: provider errors
                // may contain document paths or identifiers that reveal data.
                Log.e(BT_TAG,"Could not export recording (${e.javaClass.simpleName})")
                recordingError = "Could not save recording to selected folder"
                publish(status, recordingError)
            }
        },"ShtalkRecordingExport").start()
    }
    fun mute(enabled: Boolean) { try { activeCall?.microphoneMuted = enabled } catch (_: Exception) {} }
    fun toggleMute(): Boolean { val call=activeCall ?: return false;return try{call.microphoneMuted=!call.microphoneMuted;call.microphoneMuted}catch(_:Exception){false} }
    fun sendDtmf(digit: Char) { try { activeCall?.sendDtmf(digit) } catch (_: Exception) {} }
    fun toggleHold(): Boolean {
        val call = activeCall ?: return false
        val wasHeld = call.state == Call.State.Paused || call.state == Call.State.PausedByRemote
        return try {
            if (wasHeld) call.resume() else call.pause()
            // true = call is now on hold, false = call resumed.
            !wasHeld
        } catch (_: Exception) { isHeld }
    }
    fun toggleSpeaker(): Boolean {
        val engine=core ?: return false
        val call=activeCall ?: return false
        // Commit the user's choice and bump the route generation BEFORE any
        // teardown. A Linphone callback that is mid-route re-checks the
        // generation and backs off instead of reinstalling Bluetooth audio.
        val turningOn = synchronized(routeLock) {
            ++routeGeneration
            // A manual speaker/earpiece choice is authoritative until the next
            // real proximity transition; late call callbacks must not undo it.
            proximityRouteEnabled = false
            val next = !speakerEnabled
            speakerEnabled = next
            requestedRoute = if (next) Route.SPEAKER else Route.EARPIECE
            next
        }
        return try {
            if (!turningOn) {
                // Turning the speaker off always means the explicit earpiece
                // route. A stale/connected headset must not silently steal the
                // route during this user action; Bluetooth can be selected
                // separately with the Bluetooth control.
                synchronized(routeLock) { btUserDisabled = true; requestedRoute = Route.EARPIECE }
                if (bluetoothRouteActive || isBluetooth) teardownSco(false)
                routeCallToInternal(engine,call,AudioDevice.Type.Earpiece)
            } else {
                // Leaving Bluetooth must switch BOTH mic and speaker, and drop
                // SCO so the headset control never shows active at the same time.
                if (bluetoothRouteActive || isBluetooth) teardownSco(false)
                routeCallToInternal(engine,call,AudioDevice.Type.Speaker)
            }
            isSpeaker
        }catch(_:Exception){speakerEnabled}
    }

    /** True only while this route attempt is still the user's latest choice. */
    private fun isCurrentRoute(gen: Int, expectSpeaker: Boolean? = null): Boolean = synchronized(routeLock) {
        gen == routeGeneration && when (expectSpeaker) {
            true -> speakerEnabled
            false -> !speakerEnabled
            null -> true
        }
    }

    /** Route mic and speaker together to a built-in device. Setting only the
     *  output (the old bug) left the far end hearing the headset mic. */
    private fun routeCallToInternal(engine: Core, call: Call?, type: AudioDevice.Type) {
        val gen = routeGeneration
        requestedRoute = if (type == AudioDevice.Type.Speaker) Route.SPEAKER else Route.EARPIECE
        // Android gives priority to whichever app owns communication audio mode.
        // Setting a communication device without it is silently ignored on many
        // Samsung builds — that is why speaker/earpiece switches did nothing.
        ensureCommunicationMode()
        // Hand Android's voice path to the built-in device FIRST. Linphone opens
        // its stream right after this, so it enumerates the correct sink instead
        // of falling back to the speaker because a headset was still "current".
        val wanted=if (type==AudioDevice.Type.Speaker)
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        if (!setCommunicationDevice(wanted)) {
            // Never leave a dead SCO device selected after choosing earpiece.
            clearCommunicationDevice()
        }
        try { engine.reloadSoundDevices() } catch (_: Exception) { }
        // Never substitute another output here. A failed earpiece lookup must
        // not silently fall through to loudspeaker.
        val output=engine.audioDevices.firstOrNull{it.type==type} ?: return
        // A loudspeaker has NO microphone, and a headset we are leaving may
        // still be enumerated. Never hand the mic back to either of them.
        val input=engine.audioDevices.firstOrNull {
            it.type==AudioDevice.Type.Earpiece &&
                it.hasCapability(AudioDevice.Capabilities.CapabilityRecord)
        } ?: engine.audioDevices.firstOrNull {
            it.type!=AudioDevice.Type.Speaker && it.type!=AudioDevice.Type.Bluetooth &&
                it.hasCapability(AudioDevice.Capabilities.CapabilityRecord)
        } ?: output
        // Re-check immediately before assigning devices: a speaker tap on the
        // main thread may have superseded this route while we reloaded devices.
        if (!isCurrentRoute(gen)) return
        try { engine.defaultInputAudioDevice=input } catch (_: Exception) { }
        try { engine.defaultOutputAudioDevice=output } catch (_: Exception) { }
        // The live AudioTrack follows Core's CURRENT device, not just the
        // per-call preference. Without these two lines earpiece/speaker taps
        // looked selected but sound stayed on the previous device.
        try { engine.inputAudioDevice=input } catch (_: Exception) { }
        try { engine.outputAudioDevice=output } catch (_: Exception) { }
        if (call!=null) {
            try { call.inputAudioDevice=input } catch (_: Exception) { }
            try { call.outputAudioDevice=output } catch (_: Exception) { }
        }
        Log.d(BT_TAG, "Internal route applied: ${output.type}")
    }

    /** Android 12+ routes calls through a single "communication device". Modern
     *  Samsung builds ignore legacy SCO flags unless this is set too, so keep
     *  both paths in sync — this is what makes switching actually take effect. */
    private fun communicationDevice(type: Int): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return try { am.availableCommunicationDevices.firstOrNull { it.type == type } } catch (_: Exception) { null }
    }

    /** Own communication audio mode before touching device selection. The
     *  pre-call mode is captured once; another app changing mode mid-call must
     *  not become the value we restore at the end of this SIP call. */
    private fun ensureCommunicationMode(): Boolean {
        val am=appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val wanted=AudioManager.MODE_IN_COMMUNICATION
        synchronized(audioModeLock) {
            if (!audioModeChangedForCall) {
                val captured = am.mode
                am.mode = wanted
                previousAudioMode = captured
                audioModeChangedForCall = true
            } else if (am.mode != wanted) {
                am.mode = wanted
            }
        }
        return true
    }

    private fun restoreAudioMode() {
        val am=appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        synchronized(audioModeLock) {
            if (audioModeChangedForCall) {
                try { am.mode = previousAudioMode } catch (_: Exception) { }
                audioModeChangedForCall = false
            }
        }
    }

    private fun clearCommunicationDevice() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                (appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.clearCommunicationDevice()
            } catch (_: Exception) { }
        }
    }

    private fun setCommunicationDevice(type: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        ensureCommunicationMode()
        return try {
            val am=appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            val device=communicationDevice(type) ?: return false
            am.setCommunicationDevice(device)
            true
        } catch (_: Exception) { false }
    }

    /** Linphone exposes a headset as TWO separate Bluetooth AudioDevices:
     *  one with CapabilityRecord (mic) and one with CapabilityPlay (speaker).
     *  Assigning the record-only device as the output is silently rejected,
     *  which left Core.outputAudioDevice stuck on Earpiece even though SCO was
     *  connected. Always pick the two devices independently. */
    private fun bluetoothVoiceDevices(engine: Core): Pair<AudioDevice?, AudioDevice?> {
        val devices = engine.audioDevices.filter { it.type == AudioDevice.Type.Bluetooth }
        // No single-device fallback: a record-only device cannot be used as a
        // speaker and a play-only device has no mic. Missing either capability
        // means the route is not ready yet, never "applied".
        val input = devices.firstOrNull {
            it.hasCapability(AudioDevice.Capabilities.CapabilityRecord)
        }
        val output = devices.firstOrNull {
            it.hasCapability(AudioDevice.Capabilities.CapabilityPlay)
        }
        return input to output
    }

    /** Connect to the system Bluetooth headset profile and listen for SCO
     *  state changes. Mirrors what Android's own dialer does. */
    private fun setupBluetooth(context: Context) {
        // The receiver only needs registering once, but the profile proxy may
        // need a later retry (e.g. BLUETOOTH_CONNECT was granted after a SIP
        // call started), so it must not be gated behind the receiver flag.
        if (!scoReceiverRegistered) {
            try {
                // Both the legacy (<=API 30) and current (API 31+) SCO
                // broadcasts are still emitted on modern Android; listen to
                // either so the route is applied as soon as audio comes up.
                val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                filter.addAction(AudioManager.ACTION_SCO_AUDIO_STATE_CHANGED)
                context.registerReceiver(scoReceiver, filter)
                scoReceiverRegistered = true
            } catch (_: Exception) { }
        }
        if (!btConnectionReceiverRegistered) {
            try {
                val filter = IntentFilter(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                context.registerReceiver(btConnectionReceiver, filter)
                btConnectionReceiverRegistered = true
            } catch (_: Exception) { }
        }
        connectHeadsetProfile(context)
    }

    private fun connectHeadsetProfile(context: Context) {
        try {
            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter?.isEnabled == true && !btProfileConnecting && btHeadset == null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context, Manifest.permission.BLUETOOTH_CONNECT
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    return
                }
                btProfileConnecting = true
                Log.d(BT_TAG, "requesting HFP proxy")
                adapter.getProfileProxy(context, btProfileListener, BluetoothProfile.HEADSET)
                mainHandler.removeCallbacks(btProfileTimeout)
                mainHandler.postDelayed(btProfileTimeout, 3_000L)
            }
        } catch (_: Exception) { btProfileConnecting = false }
    }

    /** True when a Bluetooth headset (HFP, not just A2DP speakers) is connected. */
    private fun hasConnectedHeadset(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val ctx = appContext ?: return false
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.BLUETOOTH_CONNECT
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        }
        return try { (btHeadset?.connectedDevices?.isNotEmpty() == true) } catch (_: Exception) { false }
    }

    /** True when Android already exposes a Bluetooth SCO communication device. */
    private fun hasScoCommunicationDevice(): Boolean {
        if (communicationDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO) != null) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            return try { am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } catch (_: Exception) { false }
        }
        return false
    }

    /** Start the HFP/SCO audio path toward a connected Bluetooth headset. This
     *  is the step liblinphone never does itself, and the reason audio stayed
     *  on the earpiece. */
    private fun startBluetoothScoForCall() {
        val ctx = appContext ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        // Reconnect the profile proxy if it was not ready yet.
        if (btHeadset == null) {
            Log.d(BT_TAG, "SCO start: proxy missing, re-running setup")
            setupBluetooth(ctx)
        }
        if (btUserDisabled) { Log.d(BT_TAG, "SCO start skipped: user disabled BT for this call"); return }
        // The proxy is async; the connection-state broadcast is the authoritative
        // source when a headset connects while the proxy is still coming up.
        val proxyHeadset = hasConnectedHeadset()
        // On API 31+ the platform communication device is authoritative even
        // when the HFP proxy is missing and no broadcast was ever observed.
        val liveScoDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } catch (_: Exception) { false }
        } else false
        if (!proxyHeadset && !headsetConnected && !liveScoDevice) {
            Log.d(BT_TAG, "SCO start skipped: proxy=$proxyHeadset broadcast=$headsetConnected liveSco=$liveScoDevice")
            return
        }
        try {
            // VoIP calls use MODE_IN_COMMUNICATION. MODE_IN_CALL made Android
            // recompute its own "preferred communication device: earpiece"
            // after Linphone opened the stream, undoing our Bluetooth route.
            ensureCommunicationMode()
            @Suppress("DEPRECATION")
            if (!scoRequestIssued && !scoConnected) {
                am.startBluetoothSco()
                scoRequestIssued = true
                scoRequestedAt = System.currentTimeMillis()
                legacyScoFallbackTried = false
            }
            // On API 31+ the legacy flag is the fallback path only; forcing it
            // immediately can make Samsung ignore the modern route.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = true
            }
            // Do NOT set the platform communication device here. This runs on
            // every 1s self-heal tick; pinning SCO before Linphone has accepted
            // the route left Android on the headset while audio stayed on the
            // handset. routeCallToBluetooth() sets it after a successful route.
            // startBluetoothSco() is asynchronous. Marking SCO as started here
            // made the route code run before the sink existed. Only the real
            // SCO_CONNECTED broadcast or a verified Linphone route may set that.
            @Suppress("DEPRECATION")
            Log.d(BT_TAG, "SCO state: issued=$scoRequestIssued scoOn=${am.isBluetoothScoOn} connected=$scoConnected mode=${am.mode} available=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) try { am.availableCommunicationDevices.map { it.type } } catch (_: Exception) { emptyList() } else emptyList()}")
        } catch (e: Exception) { Log.d(BT_TAG, "SCO start FAILED: ${e.localizedMessage}") }
    }

    /** Some API31+ Samsung builds never raise SCO from startBluetoothSco()
     *  alone. After a short wait, try the legacy flag exactly once so a real
     *  SCO_CONNECTED broadcast can still arrive. */
    private fun maybeLegacyScoFallback(am: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scoConnected || legacyScoFallbackTried) return
        if (scoRequestedAt == 0L || System.currentTimeMillis() - scoRequestedAt < 400L) return
        if (!headsetConnected && !hasConnectedHeadset()) return
        try {
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = true
            // Only consume the one-shot after the setter actually succeeded, so
            // a transient exception still leaves room for a later retry.
            legacyScoFallbackTried = true
            Log.d(BT_TAG, "API31+ legacy SCO fallback applied")
        } catch (_: Exception) { }
    }

    /** Apply the SCO route now, and once more shortly after. Some Samsung builds
     *  enumerate the Bluetooth sink a beat after SCO_CONNECTED; without the
     *  retry the route silently stays on the earpiece. */
    private fun requestBluetoothRoute() {
        if (btUserDisabled || (proximityNear && !bluetoothUserSelected) || speakerEnabled || requestedRoute != Route.BLUETOOTH || !hasLiveCall()) return
        val gen = routeGeneration
        routeCallToBluetooth()
        mainHandler.postDelayed({
            if (hasLiveCall() && !btUserDisabled && (!proximityNear || bluetoothUserSelected) && isCurrentRoute(gen, expectSpeaker = false)) routeCallToBluetooth()
        }, 400L)
    }

    /** A headset that connects mid-call needs a short, bounded retry burst.
     *  Samsung often reports HFP "connected" before the SCO sink and Linphone's
     *  Bluetooth devices exist, so a single route attempt can leave no audio. */
    private fun requestBluetoothRouteWithBurst() {
        if (btUserDisabled || (proximityNear && !bluetoothUserSelected) || speakerEnabled || requestedRoute != Route.BLUETOOTH || !hasLiveCall()) return
        val gen = routeGeneration
        requestBluetoothRoute()
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        for (delay in longArrayOf(180L, 600L, 1_400L)) {
            mainHandler.postDelayed({
                if (!hasLiveCall() || btUserDisabled || (proximityNear && !bluetoothUserSelected) || speakerEnabled ||
                    !isCurrentRoute(gen, expectSpeaker = false)
                ) return@postDelayed
                maybeLegacyScoFallback(am)
                routeCallToBluetooth()
            }, delay)
        }
    }

    /** Route both mic and speaker to the SCO device once it is connected. */
    private fun routeCallToBluetooth() {
        val engine = core ?: return
        val call = activeCall ?: return
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val gen = routeGeneration
        // A late SCO-CONNECTED broadcast must not override a deliberate speaker
        // switch the user made after the headset came up.
        if (btUserDisabled || (proximityNear && !bluetoothUserSelected) || !isCurrentRoute(gen, expectSpeaker = false)) return
        val btComm = communicationDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        @Suppress("DEPRECATION")
        val legacyScoOn = try { am.isBluetoothScoOn } catch (_: Exception) { false }
        // API 31+ does not need the legacy SCO flag or a broadcast: a Bluetooth
        // SCO device in Android's communication list proves the route is live.
        // Waiting for a broadcast that Samsung never sends kept audio on the
        // earpiece/speaker even though the headset was connected.
        if (!scoConnected && !legacyScoOn && btComm == null) return
        try {
            // Hand Android's voice path to SCO BEFORE reloading Linphone. The
            // AudioTrack follows the platform communication device, and this is
            // what makes the BT sink show up in Linphone's device list at all.
            val platformApplied = if (btComm != null) {
                try { am.setCommunicationDevice(btComm); true } catch (_: Exception) { false }
            } else false
            engine.reloadSoundDevices()
            val devices = engine.audioDevices
            Log.d(BT_TAG, "Linphone devices: ${devices.map { "${it.type}:rec=${it.hasCapability(AudioDevice.Capabilities.CapabilityRecord)}:play=${it.hasCapability(AudioDevice.Capabilities.CapabilityPlay)}" }} platformSCO=$platformApplied")
            // Linphone enumerates one headset as TWO Bluetooth devices: a
            // record-only one (mic) and a play-only one (speaker). Assigning the
            // record-only device as the output is silently rejected, which kept
            // Core.outputAudioDevice on Earpiece even with SCO fully connected.
            val (btInput, btOutput) = bluetoothVoiceDevices(engine)
            if (btInput == null || btOutput == null) {
                // On modern Android keep the platform SCO route even while
                // Linphone is still enumerating: clearing it split the audio
                // path and left the call with no sound on either device.
                // (clearCommunicationDevice() does not exist before API 31.)
                Log.d(BT_TAG, "No Linphone Bluetooth device yet - platform SCO kept, will retry")
                return
            }
            // Check once more, immediately before mutating Linphone devices: a
            // speaker tap that landed while devices were reloading wins here.
            if (!isCurrentRoute(gen, expectSpeaker = false)) return
            // Set ALL THREE Linphone scopes. On 5.4 the call-level setter is
            // only a preference; the live AudioTrack follows Core's CURRENT
            // device, not the saved default.
            try { engine.defaultInputAudioDevice = btInput } catch (_: Exception) { }
            try { engine.defaultOutputAudioDevice = btOutput } catch (_: Exception) { }
            try { engine.inputAudioDevice = btInput } catch (_: Exception) { }
            try { engine.outputAudioDevice = btOutput } catch (_: Exception) { }
            try { call.inputAudioDevice = btInput } catch (_: Exception) { }
            try { call.outputAudioDevice = btOutput } catch (_: Exception) { }
            val coreOut = try { engine.outputAudioDevice?.type } catch (_: Exception) { null }
            val callOut = try { call.outputAudioDevice?.type } catch (_: Exception) { null }
            val coreIn = try { engine.inputAudioDevice?.type } catch (_: Exception) { null }
            val callIn = try { call.inputAudioDevice?.type } catch (_: Exception) { null }
            if (!bluetoothRouteActive) {
                Log.d(BT_TAG, "Route read-back: coreOut=$coreOut callOut=$callOut coreIn=$coreIn callIn=$callIn target=${btOutput.type}")
            }
            // Saved defaults prove nothing: both directions must read back as
            // Bluetooth on the live path (core or call scope) before we publish
            // success. A record-only or play-only device cannot satisfy this.
            val outputApplied = coreOut == AudioDevice.Type.Bluetooth || callOut == AudioDevice.Type.Bluetooth
            val inputApplied = coreIn == AudioDevice.Type.Bluetooth || callIn == AudioDevice.Type.Bluetooth
            if (!inputApplied || !outputApplied) {
                // Platform SCO stays on so the sink keeps existing, but the
                // 1s self-heal retry will keep trying until Linphone confirms.
                Log.d(BT_TAG, "Linphone read-back pending - platform SCO route kept")
                return
            }
            if (!isCurrentRoute(gen, expectSpeaker = false)) return
            val wasInactive = !bluetoothRouteActive
            scoStartedForCall = true
            bluetoothRouteActive = true
            headsetConnected = true
            if (wasInactive) {
                notifyControlRefresh()
                Log.d(BT_TAG, "Linphone BT route applied (input+output)")
            }
        } catch (e: Exception) { Log.d(BT_TAG, "BT route FAILED: ${e.localizedMessage}") }
    }

    /** Headset vanished mid-call: hand the live call back to the handset and
     *  clear SCO flags so the next call can auto-route to a headset again. */
    private fun fallbackFromBluetooth() {
        val engine = core ?: return
        // A late headset/SCO disconnect must not pull a call the user just put
        // on speaker back to the earpiece.
        if (speakerEnabled) return
        bluetoothRouteActive = false
        // Tear SCO down FIRST. routeCallToInternal() sets an explicit earpiece
        // device; clearing it afterwards made Android fall back to its own
        // default (the dead headset) and undid the handoff mid-call.
        teardownSco(false, clearCommunicationDevice = false)
        routeCallToInternal(engine, activeCall, AudioDevice.Type.Earpiece)
        notifyControlRefresh()
    }

    /** Stop SCO. MODE_IN_COMMUNICATION is kept while the call is alive (both
     *  the SDK and Android expect it); only restore the old mode at call end. */
    private fun teardownSco(restoreMode: Boolean, clearCommunicationDevice: Boolean = true) {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        suppressScoFallback = true
        // Bounded safety net only. Normally the flag is consumed by the next
        // SCO-DISCONNECTED broadcast or cleared on SCO_CONNECTED / call start,
        // so a delayed broadcast can never undo a deliberate route switch.
        suppressScoFallbackUntilMs = System.currentTimeMillis() + 3_000L
        scoConnected = false
        try {
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            am.stopBluetoothSco()
        } catch (_: Exception) { }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && clearCommunicationDevice) {
            try { am.clearCommunicationDevice() } catch (_: Exception) { }
        }
        scoStartedForCall = false
        scoRequestIssued = false
        legacyScoFallbackTried = false
        bluetoothRouteActive = false
        if (restoreMode) restoreAudioMode()
    }

    /** Tear down the SCO path when the SIP call ends. */
    private fun stopBluetoothScoForCall() {
        btUserDisabled = false
        // Do not blindly forget a connected headset when the HFP proxy is not
        // available: the connection-state broadcast is the authoritative source
        // then, and clearing it hid a still-connected device from the next call.
        if (btHeadset != null) {
            headsetConnected = try { btHeadset?.connectedDevices?.isNotEmpty() == true } catch (_: Exception) { false }
        }
        scoConnected = false
        teardownSco(true)
        // A partial failure could have set MODE_IN_CALL without marking SCO as
        // started; restore it independently so call mode never leaks.
        restoreAudioMode()
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { am.clearCommunicationDevice() } catch (_: Exception) { }
        }
    }

    fun toggleBluetoothRoute(): Boolean {
        val engine=core ?: return false
        val call=activeCall ?: return false
        return try {
            if (bluetoothRouteActive || isBluetooth) {
                // Explicit switch away from Bluetooth: SCO down, both mic and
                // speaker to the earpiece, and keep it that way for this call.
                synchronized(routeLock) {
                    ++routeGeneration
                    btUserDisabled = true
                    speakerEnabled = false
                    requestedRoute = Route.EARPIECE
                }
                teardownSco(false)
                routeCallToInternal(engine,call,AudioDevice.Type.Earpiece)
                false
            } else {
                // The HFP proxy is async and can fail entirely on some builds.
                // Android's own communication-device list is authoritative on
                // API 31+, so do not report "unavailable" when SCO is there.
                if (!headsetConnected && !hasConnectedHeadset() &&
                    communicationDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO) == null) return false
                synchronized(routeLock) {
                    ++routeGeneration
                    btUserDisabled = false
                    bluetoothUserSelected = true
                    speakerEnabled = false
                    requestedRoute = Route.BLUETOOTH
                }
                startBluetoothScoForCall()
                requestBluetoothRoute()
                // routeCallToBluetooth() publishes this only after a read-back
                // confirms BOTH mic and speaker. "Pending" must read as false.
                bluetoothRouteActive
            }
        } catch (_:Exception) { false }
    }

    /** Re-request audio focus when focus is transiently lost (e.g. the app is
     *  minimized), so the voice path keeps working in the background. Called
     *  again by the foreground service while the call is live; idempotent. */
    fun keepAudioAlive() {
        acquireCallAudio()
        // Self-heal the route once per second while a call is live. On Samsung,
        // the HFP proxy callback and SCO broadcasts are both asynchronous and
        // can be missed entirely; a retry loop still converges on the headset.
        if (hasLiveCall() && !btUserDisabled && !speakerEnabled && !proximityNear) {
            val ctx = appContext ?: return
            connectHeadsetProfile(ctx)
            // Samsung often rejects the first SCO request because HFP has not
            // selected its active device yet. Retry until Android publishes the
            // sink; once SCO is live scoConnected stops the retry churn.
            if (!scoConnected && !hasScoCommunicationDevice() && scoRequestedAt > 0L &&
                System.currentTimeMillis() - scoRequestedAt > 800L
            ) {
                scoRequestIssued = false
            }
            startBluetoothScoForCall()
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            maybeLegacyScoFallback(am)
            // Always retry the Linphone route. A previous attempt that found no
            // BT sink must not disable future retries via a premature flag.
            routeCallToBluetooth()
            // Re-assert only after a VERIFIED Linphone BT route. Re-asserting on
            // a failed attempt pinned Android on SCO while Linphone stayed on
            // the handset, which is exactly the one-way audio failure mode.
            if (scoConnected && bluetoothRouteActive) {
                setCommunicationDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            }
        }
        // Also covers minimized calls with no headset: only a confirmed
        // output mismatch is repaired, so this cannot spontaneously enable
        // the loudspeaker.
        repairAutomaticRouteIfNeeded()
    }

    private fun acquireCallAudio() {
        val ctx = appContext ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManagerRef = am
        // Re-requesting an already-held AUDIOFOCUS_GAIN is a no-op on Android,
        // but skip it when the call is not live to avoid churn while idle.
        val s = callState
        if (s == Call.State.Idle || s == Call.State.End || s == Call.State.Error || s == Call.State.Released) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Build ONCE per call and reuse the same instance: rebuilding on
                // every keepAudioAlive() tick left all but the last request
                // unabandoned after the call ended.
                val request = synchronized(this) {
                    focusRequest ?: run {
                        val attrs = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(attrs)
                            .setOnAudioFocusChangeListener { focus ->
                                if (focus == AudioManager.AUDIOFOCUS_GAIN) {
                                    // Focus restored — liblinphone keeps the stream alive.
                                }
                            }
                            .setAcceptsDelayedFocusGain(true)
                            .build().also { focusRequest = it }
                    }
                }
                am.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN)
            }
        } catch (_: Exception) { }
        try {
            if (callWakeLock?.isHeld != true) {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                callWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Shtalk:SipCall")
                    ?.apply { setReferenceCounted(false); acquire(60 * 60 * 1000L) }
            }
        } catch (_: Exception) { }
        try {
            if (callWifiLock?.isHeld != true) {
                val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                callWifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Shtalk:SipCallWifi")
                    ?.apply { setReferenceCounted(false); acquire() }
            }
        } catch (_: Exception) { }
    }

    private fun releaseCallAudio() {
        try {
            val am = audioManagerRef
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am?.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION") am?.abandonAudioFocus(null)
            }
        } catch (_: Exception) { }
        focusRequest = null
        audioManagerRef = null
        try { callWakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        callWakeLock = null
        try { callWifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        callWifiLock = null
    }

    /** Firm, tight double pulse for call end/rejected invite, matching the
     *  compact two-tap completion cue used by modern phone apps. */
    fun strongHaptic() {
        try {
            val context = appContext ?: return
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else @Suppress("DEPRECATION") context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (vibrator?.hasVibrator() != true) return
            val timings = longArrayOf(0L, 52L, 42L, 52L)
            val amplitudes = intArrayOf(0, 185, 0, 185)
            vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
        } catch (_: Exception) { }
    }

    private fun shortHaptic() = strongHaptic()

    private fun publish(newStatus: String, error: String) {
        status = newStatus
        lastError = error
        val listener = statusListener ?: return
        mainHandler.post { listener(newStatus, error) }
    }
    private fun networkRoute(context:Context):String{
        val cm=context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps=cm?.getNetworkCapabilities(cm.activeNetwork)
        return when{
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true->"Wi‑Fi"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)==true->"Mobile data"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)==true->"Ethernet"
            else->"Offline"
        }
    }
    private fun autoTransport(context:Context):String{
        val cm=context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps=cm?.getNetworkCapabilities(cm.activeNetwork)
        return if(caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true)"UDP" else "TCP"
    }
}
