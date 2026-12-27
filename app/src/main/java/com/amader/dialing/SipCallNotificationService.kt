package com.amader.dialing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.RemoteViews
import org.linphone.core.Call

/** Keeps an outgoing SIP call alive in the background and exposes call controls. */
class SipCallNotificationService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var target = ""
    private var callerName = ""
    private var startedForeground = false
    private var callObserved = false
    private var startedAtMs = 0L
    // Identity of the dial this notification belongs to. Every control action
    // carries it so a queued action from a previous call is ignored.
    private var callSession = Long.MIN_VALUE
    // The row is posted once by startForeground(). Any later notify() makes
    // One UI collapse the shade and hide the three controls, so call-state,
    // Bluetooth and control-tap changes must never re-post it. There is no
    // notification chronometer either; the in-call screen owns the live timer.
    private val notifications: NotificationManager
        get() = getSystemService(NotificationManager::class.java)

    /** One silent, low-importance call channel for the whole call. The row stays
     *  in the panel / Samsung Now Bar, but LOW priority stops the heads-up
     *  popup. Switching channels on a posted notification made Samsung
     *  detach/repost the call row and left a stale ongoing notification. */
    private val refresh = object : Runnable {
        override fun run() {
            try {
                val state = LinphoneSipEngine.callState
                if (state != Call.State.Idle && state != Call.State.End &&
                    state != Call.State.Error && state != Call.State.Released
                ) {
                    callObserved = true
                }
                // A start that never produced a call must not leave a phantom
                // microphone foreground service alive forever.
                if (!callObserved && startedAtMs > 0L &&
                    System.currentTimeMillis() - startedAtMs > 20_000L
                ) {
                    finishNotification()
                    return
                }
                // A failed dial is also stopped by MainActivity's connect
                // callback. Only tear down once Linphone actually observed a
                // call that then ended — never on a slow/idle registration.
                if (callObserved && (state == Call.State.End || state == Call.State.Error ||
                    state == Call.State.Released)
                ) {
                    finishNotification()
                    return
                }
                if (startedForeground) {
                    // Re-assert voice focus, wake lock, Wi-Fi low latency and
                    // Bluetooth route once per second. Minimizing the app must
                    // never cut the caller's audio.
                    LinphoneSipEngine.keepAudioAlive()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Call refresh failed; retrying", t)
            } finally {
                // Never let one exception permanently stop the self-heal loop.
                if (startedForeground) handler.postDelayed(this, 1_000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Clear a row left behind by an older build or a killed process before
        // this service posts its own call notification.
        try { notifications.cancel(NOTIFICATION_ID) } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.deleteNotificationChannel("shtalk_sip_calls")
            manager.deleteNotificationChannel(QUIET_CHANNEL_ID)
            // Channel importance cannot be changed in place: delete the old
            // HIGH-importance channel so this build's LOW value actually takes
            // effect. LOW keeps the call row in the panel / One UI pill but
            // stops the full-screen heads-up popup over the in-call screen.
            manager.deleteNotificationChannel(CHANNEL_ID)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Ongoing SIP calls", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Caller, live duration and controls for an active SIP call"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                }
            )
        }
    }

    private val manager: NotificationManager
        get() = getSystemService(NotificationManager::class.java)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_START -> {
                handler.removeCallbacksAndMessages(null)
                if (startedForeground) {
                    try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
                    startedForeground = false
                }
                target = intent.getStringExtra(EXTRA_TARGET).orEmpty()
                callerName = intent.getStringExtra(EXTRA_CALLER_NAME).orEmpty()
                callSession = intent.getLongExtra(EXTRA_CALL_SESSION, Long.MIN_VALUE)
                callObserved = false
                startedAtMs = System.currentTimeMillis()
                serviceActive = true
            }
            ACTION_END -> {
                if (!startedForeground) {
                    finishNotification()
                    return START_NOT_STICKY
                }
                if (!isCurrentCallAction(intent)) return START_NOT_STICKY
                // End works for a live call and for a dial still registering.
                // Finish here as well so a cancelled dial cannot leave a pill.
                LinphoneSipEngine.endCallOrPending()
                finishNotification()
                return START_NOT_STICKY
            }
            ACTION_SPEAKER, ACTION_MUTE -> {
                if (!startedForeground) {
                    finishNotification()
                    return START_NOT_STICKY
                }
                if (!isCurrentCallAction(intent)) return START_NOT_STICKY
                when (action) {
                    ACTION_SPEAKER -> LinphoneSipEngine.toggleSpeaker()
                    ACTION_MUTE -> LinphoneSipEngine.toggleMute()
                }
                // Do not re-post here: One UI collapses the panel on every
                // notify(). The in-app controls refresh independently.
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                finishNotification()
                return START_NOT_STICKY
            }
            else -> {
                // A null/restarted intent must never create a phantom FGS.
                if (!startedForeground) {
                    finishNotification()
                    return START_NOT_STICKY
                }
            }
        }

        if (!startedForeground) {
            val notification = buildNotification()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // FOREGROUND_SERVICE_TYPE_MICROPHONE exists from API 30.
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                } else {
                    @Suppress("DEPRECATION") startForeground(NOTIFICATION_ID, notification)
                }
                startedForeground = true
                // startForeground() already published the row with all three
                // controls. Never notify() again while this call is live.
                handler.post(refresh)
            } catch (e: Exception) {
                Log.w(TAG, "startForeground failed", e)
                finishNotification()
                return START_NOT_STICKY
            }
        }
        // If Samsung kills the service mid-call, restart it rather than losing
        // the microphone session permanently.
        return if (action == ACTION_START) START_STICKY else START_NOT_STICKY
    }

    /** Reject controls queued for a different dial, and any control arriving
     *  when the engine no longer has a live call. */
    private fun isCurrentCallAction(intent: Intent?): Boolean {
        val session = intent?.getLongExtra(EXTRA_CALL_SESSION, Long.MIN_VALUE) ?: Long.MIN_VALUE
        return session != Long.MIN_VALUE && session == callSession &&
            LinphoneSipEngine.isCurrentControlSession(session)
    }

    private fun buildNotification(): Notification {
        // One immutable row: CallStyle keeps Samsung's Now Bar a call pill,
        // while a custom big content view keeps all three controls visible in
        // the shade. No chronometer means System UI never refreshes/collapses
        // the row; the in-call screen owns the live timer.
        val displayName = callerName.ifBlank { target }.ifBlank { "SIP call" }
        val detail = "SIP · In call"

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 100, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(displayName)
            .setContentText(detail)
            .setSubText("ShTalk${if (target.isNotBlank() && target != displayName) " · $target" else ""}")
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSound(null)
            .setVibrate(longArrayOf(0L))
            .setPriority(Notification.PRIORITY_DEFAULT)
            .setShowWhen(false)
            .setUsesChronometer(false)
            .setContentIntent(openPending)

        // Exactly three controls in the panel. CallStyle adds the Hang Up
        // control; these two actions complete the requested set of three.
        @Suppress("DEPRECATION")
        builder.addAction(
            android.R.drawable.ic_lock_silent_mode_off,
            "Mute",
            servicePending(ACTION_MUTE, 101)
        )
        @Suppress("DEPRECATION")
        builder.addAction(
            android.R.drawable.stat_sys_phone_call,
            "Speaker",
            servicePending(ACTION_SPEAKER, 102)
        )
        // Person is API 28 and CallStyle is API 31. On older devices a plain
        // ongoing notification with an explicit End action is used instead;
        // touching those classes there throws NoClassDefFoundError.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caller = Person.Builder().setName(displayName).build()
            builder.setStyle(Notification.CallStyle.forOngoingCall(caller, servicePending(ACTION_END, 104)))
        } else {
            @Suppress("DEPRECATION")
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "End",
                servicePending(ACTION_END, 104)
            )
        }

        // Samsung hides CallStyle actions in the collapsed shade. Our own
        // RemoteViews renders the three controls on the expanded call row.
        val controls = RemoteViews(packageName, R.layout.notification_call_controls).apply {
            setOnClickPendingIntent(R.id.call_end, servicePending(ACTION_END, 110))
            setOnClickPendingIntent(R.id.call_mute, servicePending(ACTION_MUTE, 111))
            setOnClickPendingIntent(R.id.call_speaker, servicePending(ACTION_SPEAKER, 112))
        }
        builder.setCustomContentView(controls)
        builder.setCustomBigContentView(controls)
        return builder.build()
    }

    private fun servicePending(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, SipCallNotificationService::class.java).setAction(action)
            .putExtra(EXTRA_CALL_SESSION, callSession)
        return PendingIntent.getService(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun finishNotification() {
        handler.removeCallbacksAndMessages(null)
        startedForeground = false
        serviceActive = false
        callSession = Long.MIN_VALUE
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        try { notifications.cancel(NOTIFICATION_ID) } catch (_: Exception) {}
        try { stopSelf() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        serviceActive = false
        try { notifications.cancel(NOTIFICATION_ID) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        internal const val NOTIFICATION_ID = 4201
        private const val TAG = "ShtalkCallNotify"
        private const val CHANNEL_ID = "shtalk_sip_calls_v2"
        @Deprecated("Kept only so old notifications can be deleted on upgrade")
        private const val QUIET_CHANNEL_ID = "shtalk_sip_calls_quiet"
        // True while this process owns the call foreground service. Activity
        // code uses it to avoid cancelling a healthy FGS during a pending dial.
        @Volatile internal var serviceActive: Boolean = false
        private const val EXTRA_TARGET = "sip_target"
        private const val EXTRA_CALLER_NAME = "sip_caller_name"
        private const val EXTRA_CALL_SESSION = "sip_call_session"
        private const val ACTION_START = "com.amader.dialing.action.SIP_CALL_START"
        private const val ACTION_SPEAKER = "com.amader.dialing.action.SIP_CALL_SPEAKER"
        private const val ACTION_MUTE = "com.amader.dialing.action.SIP_CALL_MUTE"
        private const val ACTION_END = "com.amader.dialing.action.SIP_CALL_END"
        private const val ACTION_STOP = "com.amader.dialing.action.SIP_CALL_STOP"

        fun start(context: Context, target: String, callerName: String = "") {
            val intent = Intent(context, SipCallNotificationService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TARGET, target)
                .putExtra(EXTRA_CALLER_NAME, callerName)
                .putExtra(EXTRA_CALL_SESSION, LinphoneSipEngine.beginControlSession())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            try {
                context.applicationContext.startService(
                    Intent(context, SipCallNotificationService::class.java).setAction(ACTION_STOP))
            } catch (_: IllegalStateException) {
                // Android 8+ forbids background startService() when the FGS
                // already stopped itself. That is the desired end state.
            }
        }

        fun dismissStale(context: Context) {
            if (serviceActive) return
            // A killed process leaves an FGS-flagged row that plain cancel()
            // cannot always remove on Samsung. Start the service with STOP so
            // it can call stopForeground(REMOVE) from a live process.
            try {
                context.applicationContext.startService(
                    Intent(context, SipCallNotificationService::class.java).setAction(ACTION_STOP)
                )
            } catch (_: IllegalStateException) {
                try {
                    context.getSystemService(NotificationManager::class.java)
                        .cancel(NOTIFICATION_ID)
                } catch (_: Exception) {}
            }
        }
    }
}
