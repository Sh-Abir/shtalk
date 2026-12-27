package com.amader.dialing

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.CallLog
import android.provider.MediaStore
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import androidx.core.content.FileProvider
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import org.json.JSONArray
import org.json.JSONObject
import org.linphone.core.Call
import java.net.HttpURLConnection
import java.net.URL
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.HashSet
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val metadataExecutor=Executors.newSingleThreadExecutor()
    private val metadataDb by lazy { CallMetadataDbHelper(this) }
    private fun indexSipCall(number:String, duration:Int) {
        val stamp=System.currentTimeMillis()
        metadataExecutor.execute { try { metadataDb.insertCall(number, contactNameFor(number), "SIP", "Outgoing", stamp, duration) } catch(_:Exception) {} }
    }
    private fun indexLatestSipRecording(number:String, duration:Int) {
        metadataExecutor.execute {
            try {
                val key=(normalizeSipTarget(number)?:number).filter(Char::isDigit).takeLast(11)
                val file=listOf(getExternalFilesDir(null),filesDir).map{File(it,"CallRecordings")}.flatMap{it.listFiles()?.toList().orEmpty()}
                    .filter{it.isFile&&it.name.filter(Char::isDigit).contains(key)}.maxByOrNull{it.lastModified()}
                if(file!=null) metadataDb.insertRecording(null,number,file.absolutePath,null,duration)
            } catch(_:Exception) {}
        }
    }
    private data class T9Contact(val name:String,val phone:String,val digits:String,val photo:String?)
    private val defaultUpdateManifest="https://amader-net.com/static/downloads/shtalk/update.json"
    private val githubReleaseApi="https://api.github.com/repos/Sh-Abir/shtalk/releases/latest"
    private val githubReleasePage="https://github.com/Sh-Abir/shtalk/releases/latest"
    private val welcomeSeenKey="welcome_seen_v1"
    private data class ReleaseUpdate(val versionName:String,val versionCode:Int?,val apkUrl:String,val sha256:String?,val notes:String,val source:String)
    private val uiRegular by lazy { Typeface.DEFAULT }
    private val uiMedium by lazy { Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    // Match Samsung Phone by rendering text with the device font, the same
    // typeface the system dialer uses.
    private val brandTypeface by lazy { Typeface.DEFAULT }
    private var contactsPermissionAsked=false
    private var callLogPermissionAsked=false
    private var lastHapticCallState:Call.State?=null
    private val contactNameCache=HashMap<String,String?>()
    private val contactPhotoCache=HashMap<String,Uri?>()
    // One bulk contacts directory replaces the per-row PhoneLookup queries that
    // used to run on the UI thread while the Recents tab was being built.
    @Volatile private var contactsDirectoryLoaded=false
    @Volatile private var contactsDirectoryLoading=false
    private var contactsDirectory:Map<String,String> = emptyMap()
    private data class ContactEntry(val id:Long,val name:String,val number:String,val photo:String?)
    private data class ContactsSnapshot(
        val items:List<ContactEntry>,
        val favourites:List<Pair<String,String>>,
        val favouritePhotos:Map<String,String?>,
        val profileName:String,
        val profilePhoto:String?
    )
    private var contactsSnapshot:ContactsSnapshot?=null
    private var contactEntries:List<ContactEntry> = emptyList()
    private var contactRenderIndex=0
    private var contactRenderLetter=""
    private var contactCard:LinearLayout?=null
    private var appendingContacts=false
    private var contactsLoadGeneration=0
    private fun googleContactsOnly():Boolean =
        getSharedPreferences("contact_filters",MODE_PRIVATE).getBoolean("google_only",false)
    /** WindowInsets.Type exists only on API 30+. minSdk is 26, so older
     *  devices read the deprecated system-window insets instead. */
    @Suppress("DEPRECATION")
    private fun insetTop(insets:android.view.WindowInsets):Int = if(Build.VERSION.SDK_INT>=30)
        insets.getInsets(android.view.WindowInsets.Type.statusBars()).top else insets.systemWindowInsetTop
    @Suppress("DEPRECATION")
    private fun insetBottom(insets:android.view.WindowInsets):Int = if(Build.VERSION.SDK_INT>=30)
        insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom else insets.systemWindowInsetBottom
    private fun navigationInsetPx():Int = if(Build.VERSION.SDK_INT>=30)
        window.decorView.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: dp(26)
    else dp(26)
    private fun openAppSettings(){try{startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))}catch(_:Exception){toast("Android settings unavailable")}}
    private fun callHaptic(view:View=window.decorView, accepted:Boolean=true){
        // Keep user-action feedback crisp and short. Call-state transitions
        // have their own single pulse, so never stack a heavy waveform here.
        view.performHapticFeedback(if(accepted) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.REJECT,
            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
    }
    private fun statusInsetPx():Int = if(Build.VERSION.SDK_INT>=30)
        window.decorView.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: dp(24)
    else dp(24)
    // Appearance can follow the system or be explicitly pinned by the user.
    private val darkMode: Boolean
        get() = when(getSharedPreferences("ui",MODE_PRIVATE).getString("theme","one_system")){
            "one_dark","ultimate_dark","dark"->true
            "one_light","ultimate_light","light"->false
            else->(resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)==android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
    private val themeName:String get()=getSharedPreferences("ui",MODE_PRIVATE).getString("theme","one_system")?:"one_system"
    private val ultimateTheme:Boolean get()=themeName.startsWith("ultimate_")||themeName=="aurora"
    // Exact Samsung One UI tokens (values/colors.xml):
    //  basic_token_gray_100 #010102 (primary), gray_50 #848487 (secondary light),
    //  gray_40 #A3A3A7 (secondary dark), sys_background_light #F3F3F5.
    private val ink get() = if(darkMode) 0xFFF7F5FF.toInt() else if(ultimateTheme) 0xFF17152A.toInt() else 0xFF010102.toInt()
    private val mutedInk get() = if(darkMode) 0xFFAAA5B8.toInt() else if(ultimateTheme) 0xFF706B86.toInt() else 0xFF848487.toInt()
    // One UI uses a slightly lifted charcoal for the keypad tab and a true black
    // for the call log / contacts lists (sampled from the Samsung reference).
    private val page get() = if(ultimateTheme) (if(darkMode) 0xFF0F1020.toInt() else 0xFFF7F5FF.toInt()) else if(!darkMode) { if(tab=="Keypad") 0xFFFCFCFF.toInt() else 0xFFF3F3F5.toInt() } else { if(tab=="Keypad") 0xFF17171A.toInt() else 0xFF000000.toInt() }
    private val surface get() = if(ultimateTheme) (if(darkMode) 0xFF191A31.toInt() else 0xFFFFFFFF.toInt()) else if(darkMode) 0xFF17171A.toInt() else 0xFFFCFCFF.toInt()
    private val softSurface get() = if(ultimateTheme) (if(darkMode) 0xFF292A49.toInt() else 0xFFF0EDFF.toInt()) else if(darkMode) 0xFF2D2D30.toInt() else 0xFFF3F3F5.toInt()
    // Samsung One UI list divider: #e4e4e7 light / #3a3a3d dark (sesl_list_divider_color).
    private val divider get() = if(ultimateTheme) (if(darkMode) 0xFF3B3C60.toInt() else 0xFFE2DDF5.toInt()) else if(darkMode) 0xFF3A3A3D.toInt() else 0xFFE4E4E7.toInt()
    // calllog_list_missedcall_nametext = #e93b0c (values/colors.xml:222).
    private val missedInk get() = 0xFFE93B0C.toInt()
    private val blue = Color.rgb(56, 122, 255)
    private val accent get() = if(ultimateTheme) (if(darkMode) 0xFFB8A1FF.toInt() else 0xFF6650D9.toInt()) else if(darkMode) 0xFF11A85F.toInt() else 0xFF009F50.toInt()
    // Samsung InCallUI tokens (values/colors.xml): basic_token_green_50/20 and
    // basic_token_red_50. Used for the SIP in-call control states and End Call.
    private val callActive get() = if(darkMode) Color.rgb(90,224,160) else Color.rgb(17,168,95)
    private val callActiveBg get() = if(darkMode) Color.rgb(26,58,42) else Color.rgb(224,245,232)
    private val callDisc get() = if(darkMode) Color.rgb(42,42,48) else Color.WHITE
    private val callEnd get() = Color.rgb(217,62,54)
    private val sourceBlue = Color.rgb(226, 239, 250)
    private var number = ""
    // EditText (not TextView) so the typed number has a real movable cursor,
    // selection handles and Android's native long-press Paste action.
    private lateinit var input: EditText
    private var syncingNumberInput = false
    private var pasteSuggestionView: View? = null
    private var pasteSuggestionLabel: TextView? = null
    private var keypadDeleteView: TextView? = null
    private var keypadT9View: LinearLayout? = null
    private var mainRootView: FrameLayout? = null
    private var toneGenerator: android.media.ToneGenerator? = null
    private val clipboardListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
        runOnUiThread { refreshPasteSuggestion() }
    }
    private var clipboardListenerAttached=false
    private var settingsDraft:Triple<String,String,String>?=null
    private val recordingTreeRequestCode=470
    private val ringtoneRequestCode=471
    private var pendingRingtoneContactId:Long?=null
    private var balancePortalWebView:android.webkit.WebView?=null
    private var balanceFetchWebView:android.webkit.WebView?=null
    // Hidden WebViews outlive the screen that created them. Each callback must
    // prove it still belongs to the current fetch/portal before touching UI.
    private var balanceFetchGeneration = 0L
    private var balancePortalGeneration = 0L
    private var sipBalanceStatusView:TextView?=null
    private var inCallBalanceView:TextView?=null
    private var cachedSipBalanceAmount:String?=null
    // In-app SMS composer: Message quick actions must never open the system
    // Messages app. Credentials always come from the saved SIP account.
    private var smsComposerOpen = false
    private var smsReturnTab: String? = null
    private var smsReceiver = ""
    private var smsBalanceView: TextView? = null
    private var smsThreadView: LinearLayout? = null
    private var smsThreadScroll: ScrollView? = null
    private var smsEmptyView: TextView? = null
    private var smsComposeInput: EditText? = null
    private var smsSendIcon: TextView? = null
    private class SmsBubble(val wrap:LinearLayout,val sub:TextView,val bubble:TextView)
    private val smsBubbles = mutableListOf<SmsBubble>()
    private data class SmsLogEntry(val text:String,val time:Long,var status:String,var id:String,var error:String)
    private var smsLogEntries = mutableListOf<SmsLogEntry>()
    private var cachedSmsBalance: String? = null
    private var cachedSmsBalanceAccount: String? = null
    @Volatile private var smsSending = false
    @Volatile private var smsBalanceLoading = false
    // Generation tokens: a callback from an older request must never unlock
    // the latch held by a newer send/balance fetch.
    private var smsSendRequestToken = 0L
    private var smsBalanceRequestToken = 0L
    private var inCallBalanceRequestToken = 0L
    private lateinit var body: LinearLayout
    private var tab = "Keypad"
    private var callFilter = "All"
    private var recentsPage = "Call Logs"
    private var contactDetailOpen = false
    private var queryText = ""
    // Samsung keeps search inside the same page: tapping the icon swaps the
    // header for an inline field and filters the list below in place.
    private var searchOpen = false
    private var searchEditText: EditText? = null
    private var pendingSipTarget: String? = null
    private var pendingContact: Triple<String, String, String>? = null
    private var sipStatusView: TextView? = null
    private var mainSipStatusView: TextView? = null
    private var mainVisible = true
    private var welcomeOpen = false
    @Volatile private var updateCheckInProgress = false
    @Volatile private var updateDownloadInProgress = false
    private var updateProgressDialog: android.app.ProgressDialog? = null
    private val updateHandler = Handler(Looper.getMainLooper())
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeConsumed = false
    private var transitionDirection = 1f
    private val callUiHandler = Handler(Looper.getMainLooper())
    // Provider-backed search is debounced so rapid typing does not rebuild the
    // entire Contacts/Recents screen for every single key event.
    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearchRefresh: Runnable? = null
    private var appMenuPopup: android.widget.PopupWindow? = null
    private val t9Handler = Handler(Looper.getMainLooper())
    private var pendingT9Search: Runnable? = null
    @Volatile private var t9SearchGeneration = 0
    private var pendingNotificationSipTarget: String? = null
    // Bluetooth is optional for SIP audio. Ask at most once: re-entering
    // startSipCall() after a denial used to re-request it forever.
    private var btPermissionRequested = false
    private var callStatusView: TextView? = null
    // In-call control icons must follow automatic audio-route changes (a BT
    // headset connecting mid-call) even when the user did not tap anything.
    private var sipControlRefresh: (() -> Unit)? = null
    private var callTimerView: TextView? = null
    private var callTarget: String = ""
    // Explicit screen state: mainVisible alone cannot distinguish the in-call
    // screen from SIP settings/detail screens.
    private var inSipCallScreen = false
    // True while the caller screen draws a full-bleed contact photo; light text
    // and translucent controls are then used.
    private var callScreenPhotoBackdrop = false
    // Add Contact is a nested screen; remember where it was opened from.
    private var addContactReturnTab: String? = null
    // A call-end callback must not yank the user back to Main if they have
    // already navigated somewhere else in the meantime.
    private var navigationToken = 0
    // The inline search header owns its area: a caret drag there must never be
    // stolen by the global tab pager, even if the EditText briefly loses focus.
    private var searchBarView: View? = null
    private var searchTouchActive = false
    // Swipe gestures belong to the row under the finger. The global tab pager
    // must not hijack them while a contact/recents/T9 row is being dragged.
    private var rowSwipeGestureActive = false
    // Set by onUserLeaveHint (Home / Recents), not by in-app navigation. A
    // launcher re-entry then starts with an empty dialpad instead of revealing
    // the previous number again.
    private var leftToBackground = false
    private var activeSipRecentTimestamp: Long = 0L
    private var recordingPlayer: MediaPlayer? = null
    private var playingRecording: java.io.File? = null
    private var recordingPlayButton: TextView? = null
    private var recordingSeekBar: SeekBar? = null
    // While the user drags the timeline, the progress updater must not fight
    // the thumb by writing playback position back into it every 250ms.
    private var recordingSeeking = false
    private val recordingProgressHandler=Handler(Looper.getMainLooper())
    private var recordingProgressTask:Runnable?=null
    private val externalRecordingUris=java.util.concurrent.ConcurrentHashMap<String,Uri>()
    private var recordingSearchQuery=""
    @Volatile private var recordingImportInProgress=false
    private var lastRecordingImportAt=0L
    private val recordingUndoHandler=Handler(Looper.getMainLooper())
    private var recordingUndoTask:Runnable?=null
    private var renderedScreenKey=""
    private var expandedRecentKey:String?=null
    private var renderedExpandedRecentKey:String?=null
    private var expandedContactKey:String?=null
    private var renderedExpandedContactKey:String?=null
    // Collapses the currently expanded contact row in place. Kept as a lambda
    // so only one contact is open at a time without rebuilding (and re-querying)
    // the whole Contacts list on every tap.
    private var collapseExpandedContactRow:(()->Unit)?=null
    // Recents used to call showMain() on every tap, which re-queried the call
    // log twice and inflated the whole screen. This collapses the open card
    // in place instead, so only one row is swapped.
    private var collapseExpandedRecentRow:(()->Unit)?=null
    // Samsung-style long-press multi-select for the call log. Each selected
    // key is the entry key ("number|date") plus its SIP flag so both the
    // system CallLog provider and SIP SharedPreferences rows can be deleted.
    private var callLogSelectMode=false
    // WRITE_CALL_LOG is a separate dangerous permission from READ_CALL_LOG.
    // Samsung grants READ on install but WRITE only on request, so the delete
    // action asks for it just before showing the confirmation dialog.
    private var pendingDeleteConfirm=false
    private var pendingHistoryDelete:String?=null
    private val selectedCallLogs=linkedMapOf<String,Triple<String,Long,Boolean>>()
    // Keys of the rows currently rendered, for the "All" checkbox.
    private val callLogVisibleEntries=linkedMapOf<String,Triple<String,Long,Boolean>>()
    private var contactsBodyCache:LinearLayout?=null
    private var recentsBodyCache:LinearLayout?=null
    // Keep already-rendered tab roots alive. Rebuilding the complete header,
    // ScrollView and navigation pill on every tab tap caused a visible pause
    // even when the list body itself was cached.
    private val screenRootCache=HashMap<String,FrameLayout>()
    private var keypadCollapsed=false
    private fun oneHandModeEnabled():Boolean=getSharedPreferences("dialer_feedback",MODE_PRIVATE).getBoolean("one_hand",false)
    private var bottomNavView:View?=null
    private var overflowAnchor:View?=null
    private var addContactAction:View?=null
    private var deleteActionView:View?=null
    private var proximityManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var proximityWakeLock: PowerManager.WakeLock? = null
    private var lastProximityNear: Boolean? = null
    private val refreshHandler=Handler(Looper.getMainLooper())
    private val refreshIdleRunnable=Runnable{requestInteractiveRefresh(false)}
    private var interactiveRefreshState:Boolean?=null
    /** Let the system use adaptive low refresh while idle, and request the
     * device-supported high mode (capped at 120Hz) during interaction. */
    private fun requestInteractiveRefresh(interactive:Boolean){
        if(Build.VERSION.SDK_INT<31)return
        if(interactiveRefreshState==interactive)return
        try{
            val maxHz=windowManager.defaultDisplay.supportedModes.maxOfOrNull{it.refreshRate}?.coerceAtMost(120f)?:0f
            if(maxHz<=0f)return
            window.attributes=window.attributes.apply{preferredRefreshRate=if(interactive)maxHz else 0f}
            interactiveRefreshState=interactive
        }catch(_:Exception){}
    }
    private val proximityListener=object:SensorEventListener{
        override fun onSensorChanged(event:SensorEvent){
            if(event.sensor.type!=Sensor.TYPE_PROXIMITY)return
            // Binary Samsung sensors report 0f (near) / 5f (far); analogue
            // sensors report distance in centimetres. Only a transition should
            // repaint the call controls, not every tiny reading.
            // Binary Samsung sensors report maxRange (far) / 0 (near). A small
            // guard keeps floating noise at "far" from looking like "near".
            val maxRange=proximitySensor?.maximumRange ?: 5f
            val threshold=(maxRange-0.25f).coerceAtLeast(0.1f)
            val near=event.values[0]<threshold
            try{
                if(near){if(proximityWakeLock?.isHeld!=true)proximityWakeLock?.acquire()}
                else if(proximityWakeLock?.isHeld==true)proximityWakeLock?.release()
            }catch(_:Exception){}
            if(lastProximityNear==near)return
            lastProximityNear=near
            // Earpiece near the ear, speaker as soon as the phone is pulled
            // away. Keep routing while a minimized call is live too; a connected
            // Bluetooth headset is handled inside the engine and always wins.
            if(LinphoneSipEngine.hasLiveCall()){
                LinphoneSipEngine.routeForProximity(near)
                if(inSipCallScreen)sipControlRefresh?.invoke()
            }
        }
        override fun onAccuracyChanged(sensor:Sensor?,accuracy:Int){}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLogStore.install(this)
        // Inline search needs the keyboard on demand; the old ALWAYS_HIDDEN flag
        // made the field focusable but never showed the IME.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        window.statusBarColor = page
        window.navigationBarColor = page
        window.decorView.systemUiVisibility = if(darkMode) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        getSharedPreferences("ui",MODE_PRIVATE).edit().remove("dark").apply()
        // An explicit call link is a user action and may place the call. The
        // intent is consumed at once: a later launcher entry must never reveal
        // the last dialled number by itself.
        var callLinkOnCreate:Intent?=null
        if(intent?.action==Intent.ACTION_DIAL||intent?.action==Intent.ACTION_CALL||intent?.action==Intent.ACTION_VIEW){
            if(intent.data!=null)callLinkOnCreate=intent
            setIntent(Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
        }
        savedInstanceState?.let { state ->
            // Deliberately no state_number restore: instance state survived by
            // the task is the "last number appears by itself" bug.
            tab = state.getString("state_tab", tab) ?: tab
            queryText = state.getString("state_query", "") ?: ""
            searchOpen = state.getBoolean("state_search_open", false)
            callFilter = state.getString("state_filter", callFilter) ?: callFilter
            recentsPage = state.getString("state_recents_page", recentsPage) ?: recentsPage
            inSipCallScreen = state.getBoolean("state_in_call", false)
            callTarget = state.getString("state_call_target", "") ?: ""
            activeSipRecentTimestamp = state.getLong("state_sip_recent_ts", 0L)
        }
        LinphoneSipEngine.initialize(this)
        Thread {
            try { contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,arrayOf(ContactsContract.CommonDataKinds.Phone.CONTACT_ID),null,null,null)?.close() } catch(_:Exception) {}
            try { contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.DATE),null,null,CallLog.Calls.DATE+" DESC")?.close() } catch(_:Exception) {}
            // Warm the CallLog provider off the UI thread. The first Recents
            // render otherwise pays the provider/database cold-start cost on
            // the tap itself, which is perceived as a frozen tab switch.
            try { contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.NUMBER,CallLog.Calls.DATE,CallLog.Calls.TYPE),null,null,CallLog.Calls.DATE+" DESC")?.use{while(it.moveToNext()){} } } catch(_:Exception) {}
        }.start()
        // Deliberately NO SIP registration at startup: an idle Shtalk must stay
        // offline so the provider forwards incoming calls to the mobile number.
        val welcomeNeeded = !getSharedPreferences("ui",MODE_PRIVATE).getBoolean(welcomeSeenKey,false) &&
            callLinkOnCreate==null &&
            !(inSipCallScreen && callTarget.isNotBlank())
        if(welcomeNeeded) showWelcome()
        else {
            showMain()
            scheduleAutomaticUpdateCheck(2500L)
        }
        // Rotation during a call: the engine is process-wide, so reopen the
        // call UI and reattach its callbacks instead of showing the dialpad.
        if(inSipCallScreen && callTarget.isNotBlank() &&
            !LinphoneSipEngine.callState.let{it==Call.State.Idle||it==Call.State.End||it==Call.State.Error||it==Call.State.Released}){
            showSipCallControls(callTarget)
        }
        // Only after the base screen exists: a SIP link replaces it with the
        // in-call UI instead of being overwritten by showMain().
        callLinkOnCreate?.let { handleCallLink(it) }
    }

    /** Bind hardware volume keys to the communication stream while a SIP call
     * is live.  Without this, Samsung devices can adjust media/ringtone volume
     * instead of the call audio depending on the last focused surface. */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN &&
            (event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) &&
            LinphoneSipEngine.hasLiveCall()) {
            val direction = if (event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP)
                android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER
            (getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.adjustStreamVolume(
                android.media.AudioManager.STREAM_VOICE_CALL, direction, android.media.AudioManager.FLAG_SHOW_UI
            )
            return true
        }
        return super.dispatchKeyEvent(event)
    }
    /** A second call link must not create a stacked Activity (launchMode is
     *  singleTop). Handle it in place and consume it like onCreate does. */
    override fun onNewIntent(newIntent: Intent?) {
        super.onNewIntent(newIntent)
        if(newIntent==null)return
        setIntent(newIntent)
        if(newIntent.action==Intent.ACTION_DIAL||newIntent.action==Intent.ACTION_CALL||newIntent.action==Intent.ACTION_VIEW){
            val link=newIntent.takeIf{it.data!=null}
            setIntent(Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
            link?.let { handleCallLink(it) }
        }
    }
    /** Leaving the in-call screen (Minimize / End / Back) must stop the stale
     *  control refresh and give up the proximity wake lock. The foreground
     *  service owns the call pill independently of this Activity. */
    private fun leaveSipCallScreen() {
        inSipCallScreen=false
        callScreenPhotoBackdrop=false
        // A nested screen opened during dialling must not outlive the call
        // screen, otherwise Back returns there instead of minimizing the call.
        addContactReturnTab=null
        mainVisible=true
        if(LinphoneSipEngine.controlRefreshListener===sipControlRefresh)
            LinphoneSipEngine.controlRefreshListener=null
        sipControlRefresh=null
        inCallBalanceRequestToken++
        inCallBalanceView=null
        callUiHandler.removeCallbacksAndMessages(null)
        // A minimized call must keep sensing proximity for automatic earpiece /
        // speaker routing. Release only when the call is actually over.
        if(!LinphoneSipEngine.hasLiveCall())releaseProximity()
    }
    private fun releaseProximity() {
        try { proximityManager?.unregisterListener(proximityListener) } catch (_: Exception) {}
        try { proximityWakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        proximityWakeLock=null
        proximityManager=null
        proximitySensor=null
        lastProximityNear=null
    }
    override fun onBackPressed() {
        hideDialKeyboard()
        navigationToken++
        if(appMenuPopup!=null){appMenuPopup?.dismiss();return}
        if(welcomeOpen){finishWelcome();return}
        if(balancePortalWebView!=null){
            val web=balancePortalWebView
            if(web?.canGoBack()==true)web.goBack() else closeBalancePortal()
            return
        }
        when {
            contactDetailOpen -> { contactDetailOpen=false; showContacts() }
            callLogSelectMode -> { exitCallLogSelectMode() }
            // Recordings is a nested page of Recents, not a sibling tab: Back
            // must return to the call log instead of jumping to the keypad.
            mainVisible && tab=="Recents" && recentsPage=="Call Recordings" -> {
                stopRecordingPlayback()
                recentsPage="Call Logs"; recentsBodyCache=null; renderedScreenKey=""; showMain()
            }
            // The live call screen wins over every nested screen, including
            // Add Contact opened while registration was still in progress.
            inSipCallScreen -> {
                leaveSipCallScreen(); renderedScreenKey=""; recentsBodyCache=null; if(tab!="Recents") tab="Keypad"; showMain()
            }
            smsComposerOpen -> { closeSmsComposer() }
            addContactReturnTab != null -> {
                tab=addContactReturnTab!!; addContactReturnTab=null
                mainVisible=true; renderedScreenKey=""; showMain()
            }
            !mainVisible -> { mainVisible=true; renderedScreenKey=""; recentsBodyCache=null; if(tab!="Recents") tab="Keypad"; showMain() }
            searchOpen -> { searchOpen=false; queryText=""; renderedScreenKey=""; recentsBodyCache=null; contactsBodyCache=null; showMain() }
            tab=="Contacts" || tab=="Recents" || tab=="Favourites" -> { tab="Keypad"; queryText=""; showMain() }
            number.isNotEmpty() -> { number=""; renderedScreenKey=""; showMain() }
            // The root keypad is the app's home screen. Do not finish the
            // activity when the system Back key is pressed here; Samsung Phone
            // keeps the dialer available and only backs out of nested states.
            else -> { }
        }
    }
    override fun dispatchTouchEvent(event: android.view.MotionEvent):Boolean {
        if(event.action==android.view.MotionEvent.ACTION_DOWN){
            requestInteractiveRefresh(true)
            refreshHandler.removeCallbacks(refreshIdleRunnable)
            refreshHandler.postDelayed(refreshIdleRunnable,900L)
            swipeStartX=event.x;swipeStartY=event.y;swipeConsumed=false
            // Structural check: focus can be lost for many reasons, but a drag
            // that starts inside the search header is still a caret/text drag.
            val bar=searchBarView
            searchTouchActive=false
            if(searchOpen&&bar!=null){
                val loc=IntArray(2);bar.getLocationOnScreen(loc)
                val rawX=event.rawX;val rawY=event.rawY
                searchTouchActive=rawX>=loc[0]&&rawX<=loc[0]+bar.width&&rawY>=loc[1]&&rawY<=loc[1]+bar.height
            }
        }
        if(event.action==android.view.MotionEvent.ACTION_UP||event.action==android.view.MotionEvent.ACTION_CANCEL)searchTouchActive=false
        val swipeOnContactRow=tab=="Contacts"&&swipeStartY>dp(160)
        // Recents owns horizontal gestures for direct call actions; never let
        // the global tab pager redirect a swipe to Keypad.
        val swipeOnCallRow=tab=="Recents"&&swipeStartY>dp(160)
        // Dragging the caret inside the inline search field is not a tab swipe.
        val swipeOnSearch=searchOpen && (searchTouchActive || currentFocus is EditText)
        if(event.action==android.view.MotionEvent.ACTION_MOVE&&mainVisible&&!swipeConsumed&&!rowSwipeGestureActive&&!swipeOnContactRow&&!swipeOnCallRow&&!swipeOnSearch){
            val dx=event.x-swipeStartX;val dy=event.y-swipeStartY
            if(kotlin.math.abs(dx)>dp(72)&&kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.25f){
                val tabs=listOf("Keypad","Recents","Contacts");val index=tabs.indexOf(tab)
                val next=(index+if(dx<0)1 else -1).coerceIn(0,tabs.lastIndex)
                if(index>=0&&next!=index){swipeConsumed=true;transitionDirection=if(dx<0)1f else -1f;tab=tabs[next];queryText="";showMain();return true}
            }
        }
        if(swipeConsumed)return true
        return super.dispatchTouchEvent(event)
    }

    // Scale to the *current app window*, not smallestScreenWidthDp (which is
    // rotation-independent and doesn't describe split-screen/foldable panes).
    // The baseline is the phone-sized window this UI was designed against.
    // Use both axes: short screens need a more compact keypad even when wide.
    private val screenScale: Float
        get() {
            val c = resources.configuration
            val width = c.screenWidthDp.takeIf { it > 0 } ?: c.smallestScreenWidthDp
            val height = c.screenHeightDp.takeIf { it > 0 } ?: 800
            return minOf(width / 384f, height / 800f).coerceIn(0.82f, 1.18f)
        }
    // Short-window keypad layout: reclaim the deliberately blank T9 area and
    // shorten rows while keeping each digit's touch target comfortably large.
    private val compactHeight get() = resources.configuration.screenHeightDp in 1..699
    private fun dp(n: Int) = (n * resources.displayMetrics.density * screenScale).toInt()
    /** Text counterpart of dp(); setTextSize(float) uses SP units. */
    private fun sp(n: Float) = n * screenScale
    /** Samsung vector icon button for detail/header actions — no Unicode glyphs. */
    private fun vectorButton(res:Int,desc:String,click:(()->Unit)?=null,size:Int=44,tint:Boolean=true):ImageView = ImageView(this).apply{
        setImageResource(res)
        // Multi-colour Samsung assets (SIM badge, green video icon) must keep
        // their own palette; tinting turns them into solid blobs.
        if(tint)setColorFilter(ink)
        scaleType=ImageView.ScaleType.CENTER_INSIDE
        contentDescription=desc
        isClickable=click!=null;isFocusable=click!=null
        val pad=((size-24)/2).coerceAtLeast(0)
        setPadding(dp(pad),dp(pad),dp(pad),dp(pad))
        if(click!=null)setOnClickListener{click()}
    }
    /** Delegate long-press recognition to Android so a held key consumes the
     *  gesture instead of also inserting its digit on release. */
    private fun attachStillLongPress(view:View, targetContent: View = view, action:()->Unit){
        view.setOnLongClickListener{action();true}
        applySamsungTap(view, targetContent)
    }
    private fun rounded(color: Int, radius: Int = 24): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius=dp(if(ultimateTheme)(radius+4).coerceAtMost(34) else radius).toFloat()
        if(ultimateTheme&&color!=Color.TRANSPARENT)setStroke(dp(1),if(darkMode)0x553F4270 else 0x332F285E)
    }
    private fun roundedGradient(colors: IntArray, radius: Int = 24): GradientDrawable = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors).apply { cornerRadius = dp(radius).toFloat() }
    /**
     * Samsung's swipe-to-call snap-back uses the SESL recover animator's
     * PathInterpolator(0.22, 0.25, 0.0, 1.0) — y5/c0.java in the decompiled APK.
     * Main tab changes themselves have NO content animation (plain fragment
     * show/hide), so enter() only resets view state.
     */
    private val samsungSwipeInterpolator by lazy {
        android.view.animation.PathInterpolator(android.graphics.Path().apply {
            moveTo(0f, 0f)
            cubicTo(0.33f, 0f, 0.2f, 1f, 1f, 1f)
        })
    }
    
    // Original applySamsungTap scaled the whole view.
    // Samsung ONLY scales the content (texts/icons) inside the button, NOT the bounds/ripple.
    // We pass targetContent as the view to scale.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun applySamsungTap(view: View, targetContent: View = view) {
        view.setOnTouchListener { _, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    targetContent.animate().cancel()
                    targetContent.animate().scaleX(0.75f).scaleY(0.75f).setDuration(50).setInterpolator(android.view.animation.AccelerateDecelerateInterpolator()).start()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    targetContent.animate().cancel()
                    targetContent.animate().scaleX(1f).scaleY(1f).setDuration(350).setInterpolator(samsungSwipeInterpolator).start()
                }
            }
            false
        }
    }

    private fun enter(view:View, fromX:Float=0f, delay:Long=0L){
        view.animate().cancel()
        if (fromX != 0f) {
            view.translationX = fromX * 150f
            // We ONLY translate, we DO NOT change alpha here to prevent screen flashing.
            view.animate().translationX(0f).setDuration(180).setInterpolator(samsungSwipeInterpolator).setStartDelay(delay).start()
        } else {
            view.alpha=1f;view.translationX=0f;view.translationY=0f
        }
    }
    private fun animateRows(container:LinearLayout){for(i in 0 until minOf(container.childCount,24)){val child=container.getChildAt(i);child.alpha=1f;child.translationX=0f;child.translationY=0f}}
    /** Short fade + slide so an expanded card settles in instead of snapping. */
    private fun animateCardReveal(view:View){
        view.alpha=0.84f
        view.translationY=dp(7).toFloat()
        view.animate().alpha(1f).translationY(0f).setDuration(170)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }
    private fun press(view:View,action:()->Unit){action();view.animate().scaleX(.97f).scaleY(.97f).setDuration(20).withEndAction{view.animate().scaleX(1f).scaleY(1f).setDuration(25).start()}.start()}
    private fun label(text: String, size: Float, color: Int = ink, bold: Boolean = false): TextView = TextView(this).apply {
        this.text = text; textSize = sp(size); setTextColor(color); gravity = Gravity.CENTER; includeFontPadding=false
        if(ultimateTheme)letterSpacing=if(size>=16f).01f else .005f
        setTypeface(if(bold)uiMedium else uiRegular)
    }
    /** Samsung dialpad sizes come from dp dimens (43dp digits, 33dp keys,
     *  12dp letters), so the keypad ignores the system font scale exactly
     *  like the stock dialer. */
    private fun dpLabel(text: String, size: Float, color: Int = ink, bold: Boolean = false): TextView =
        label(text, 0f, color, bold).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, size * screenScale)
        }
    private fun button(text: String, color: Int, textColor: Int = Color.WHITE, click: () -> Unit): TextView = label(text, 15f, textColor, true).apply {
        val base=rounded(color,if(ultimateTheme)20 else 16); if(color!=Color.TRANSPARENT&&!ultimateTheme)base.setStroke(dp(1),if(darkMode)0x445B6570 else 0x223A4854)
        background = RippleDrawable(ColorStateList.valueOf(if(darkMode) 0x29FFFFFF else 0x1A000000),base,rounded(0xFFFFFFFF.toInt(),16))
        setPadding(dp(if(ultimateTheme)18 else 14), dp(if(ultimateTheme)12 else 10), dp(if(ultimateTheme)18 else 14), dp(if(ultimateTheme)12 else 10)); minimumHeight=dp(if(ultimateTheme)54 else 50); elevation=dp(if(ultimateTheme)3 else 1).toFloat(); isClickable = true; isFocusable=true
        setOnClickListener { click() }
        applySamsungTap(this)
    }
    private fun row(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; weightSum = 3f }

    /** Samsung's expanded call/contact quick-action bar: icon + label, no card. */
    private fun samsungQuickActions(actions:List<Triple<Int,String,Int>>,onAction:(String)->Unit):LinearLayout{
        val bar=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(0,dp(6),0,dp(6));setBackgroundColor(Color.TRANSPARENT)}
        // Equal weights keep the actions aligned. Five actions (Call,
        // WhatsApp, Message, Video call, Call history) stay on one row; the
        // discs shrink slightly so no label is clipped on 360dp screens.
        val visible=actions.take(5)
        val compact=visible.size>=5
        val disc=if(compact)dp(46) else dp(52)
        val inner=if(compact)dp(10) else dp(12)
        visible.forEach{(icon,title,tint)->
            bar.addView(LinearLayout(this).apply{
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER
                isClickable=true;isFocusable=true;contentDescription=title
                setOnClickListener{onAction(title)}
                addView(ImageView(this@MainActivity).apply{
                    setImageResource(icon);imageTintList=ColorStateList.valueOf(tint)
                    scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(inner,inner,inner,inner)
                    background=rounded(if(darkMode)0xff252528.toInt() else 0xffe9e9ec.toInt(),40)
                },LinearLayout.LayoutParams(disc,disc))
                addView(label(title,if(compact)11f else 12f,if(darkMode)0xffcfcfd2.toInt() else 0xff5a5a5e.toInt(),false).apply{setPadding(0,dp(4),0,0);maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END},LinearLayout.LayoutParams(-1,dp(24)))
            },LinearLayout.LayoutParams(0,dp(86),1f))
        }
        return bar
    }

    private fun updateNumberInput(){
        if(!::input.isInitialized)return
        val value=if(number.isBlank())"" else number
        // If another action changes the model, retain the old caret/selection
        // where possible instead of jumping it to the end on every refresh.
        if(input.text?.toString()!=value){
            val start=input.selectionStart.coerceAtLeast(0)
            val end=input.selectionEnd.coerceAtLeast(start)
            syncingNumberInput=true
            input.setText(value)
            input.setSelection(start.coerceAtMost(value.length),end.coerceAtMost(value.length))
            syncingNumberInput=false
        }
        input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, when(number.length){0->43f;in 1..12->43f;in 13..16->36f;else->30f} * screenScale)
        refreshPasteSuggestion()
        // Samsung hides the floating tab pill as soon as a number is entered,
        // which also frees the space the call button needs.
        bottomNavView?.visibility=if(number.isBlank()||tab!="Keypad")View.VISIBLE else View.GONE
        val typing=number.isNotBlank()
        // The pill floats over the list and reserves 56dp of scroll padding.
        // While typing on the keypad the pill is hidden, so give that space
        // back to the dial grid/call button exactly as it was before.
        if(::body.isInitialized){
            (body.parent as? ScrollView)?.setPadding(0,0,0,if(typing&&tab=="Keypad")0 else dp(56))
        }
        addContactAction?.visibility=if(typing)View.VISIBLE else View.INVISIBLE
        deleteActionView?.visibility=if(typing)View.VISIBLE else View.INVISIBLE
        // T9 rows are inserted above the dial pad after the first digit. Keep
        // the complete keypad/action row inside the viewport instead of letting
        // the call button slide underneath the bottom navigation pill.
        if(::body.isInitialized && tab=="Keypad") {
            body.translationY=0f
            // Digit taps update the existing keypad in place; keep the dial
            // grid anchored instead of jumping upward as T9 rows appear.
            (body.parent as? ScrollView)?.postDelayed({
                val sc=body.parent as? ScrollView
                sc?.scrollTo(0,0)
            },120L)
        }
    }

    /** Samsung suggests pasting when the clipboard holds something that looks
     *  like a phone number. Extract the most number-like token without silently
     *  rewriting the user's formatting (important for +country / SIP targets). */
    private fun clipboardNumber():String?{
        val cm=getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return null
        val raw=try{cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim()}catch(_:Exception){null} ?: return null
        if(raw.isBlank()||raw.length>80)return null
        val token=raw.split(Regex("[^+0-9()\\-\\s]")).map{it.trim()}.firstOrNull{it.count(Char::isDigit)>=7}
            ?: return null
        val digits=token.count(Char::isDigit)
        return if(digits in 7..20) token.take(40) else null
    }

    private fun refreshPasteSuggestion(){
        val prompt=pasteSuggestionView ?: return
        val candidate=clipboardNumber()
        val show=candidate!=null && number.isBlank() && tab=="Keypad"
        prompt.visibility=if(show)View.VISIBLE else View.GONE
    }

    private fun insertNumberAtCursor(value:String){
        if(!::input.isInitialized)return
        val text=input.text ?: return
        val start=input.selectionStart.coerceIn(0,text.length)
        val end=input.selectionEnd.coerceIn(start,text.length)
        text.replace(start,end,value)
        val caret=(start+value.length).coerceAtMost(input.text?.length ?: 0)
        input.setSelection(caret)
        updateNumberInput()
        keypadT9View?.let{showT9Matches(it)}
    }

    private fun deleteNumberAtCursor(){
        if(!::input.isInitialized)return
        val text=input.text ?: return
        val start=input.selectionStart.coerceIn(0,text.length)
        val end=input.selectionEnd.coerceIn(start,text.length)
        if(start==end && start==0)return
        val deleteStart=if(start==end)start-1 else start
        text.delete(deleteStart,end)
        input.setSelection(deleteStart.coerceAtMost(input.text?.length ?: 0))
        updateNumberInput()
        keypadT9View?.let{showT9Matches(it)}
    }

    private fun keypadFeedback(key:String){
        val prefs=getSharedPreferences("dialer_feedback",MODE_PRIVATE)
        val toneDefault=try{android.provider.Settings.System.getInt(contentResolver,android.provider.Settings.System.DTMF_TONE_WHEN_DIALING,1)!=0}catch(_:Exception){true}
        if(prefs.getBoolean("keypad_tone",toneDefault)){
            val tone=when(key){
                "*"->android.media.ToneGenerator.TONE_DTMF_S
                "#"->android.media.ToneGenerator.TONE_DTMF_P
                else->android.media.ToneGenerator.TONE_DTMF_0+(key.toIntOrNull()?:0)
            }
            try{
                val generator=toneGenerator?:android.media.ToneGenerator(android.media.AudioManager.STREAM_DTMF,42).also{toneGenerator=it}
                generator.startTone(tone,90)
            }catch(_:Exception){}
        }
        val hapticDefault=try{android.provider.Settings.System.getInt(contentResolver,android.provider.Settings.System.HAPTIC_FEEDBACK_ENABLED,1)!=0}catch(_:Exception){true}
        if(prefs.getBoolean("keypad_haptic",hapticDefault))
            input.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun performSwipeCall(phone:String,swipedRight:Boolean){
        number=phone
        val prefs=getSharedPreferences("dialer_gestures",MODE_PRIVATE)
        val action=prefs.getString(if(swipedRight)"right_action" else "left_action",if(swipedRight)"SIP" else "SIM")
        when(action){
            "SIP"->startSipCall(phone)
            "SIM"->callSim()
            else->Unit
        }
    }

    private fun recordingFolderDescription():String{
        val raw=getSharedPreferences("recording_settings",MODE_PRIVATE).getString("tree_uri",null)
            ?:return "Current folder: ShTalk app storage"
        return try{
            val uri=Uri.parse(raw)
            val treeId=android.provider.DocumentsContract.getTreeDocumentId(uri)
            val grants=contentResolver.persistedUriPermissions.any{it.uri==uri&&it.isReadPermission&&it.isWritePermission}
            "Selected folder: ${treeId.substringAfter(':',treeId)} · ${if(grants)"Access granted" else "Access needs attention"}"
        }catch(_:Exception){"Selected folder"}
    }

    private fun importSelectedRecordings():List<java.io.File>{
        externalRecordingUris.clear()
        val tree=getSharedPreferences("recording_settings",MODE_PRIVATE).getString("tree_uri",null)
            ?.let(Uri::parse)?:return emptyList()
        val results=ArrayList<java.io.File>()
        try{
            val treeId=android.provider.DocumentsContract.getTreeDocumentId(tree)
            val children=android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree,treeId)
            contentResolver.query(children,arrayOf(
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_SIZE,
                android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
            ),null,null,null)?.use{cursor->
                while(cursor.moveToNext()){
                    val name=cursor.getString(1)?.takeIf{it.isNotBlank()}?:continue
                    if(name.substringAfterLast('.', "").lowercase() !in setOf("wav","m4a","mp3","3gp"))continue
                    val id=cursor.getString(0)?:continue
                    val uri=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,id)
                    val cacheDir=java.io.File(cacheDir,"recording-folder-imports").apply{mkdirs()}
                    val safeName=name.replace(Regex("[^A-Za-z0-9._-]"),"_").take(90)
                    val cacheFile=java.io.File(cacheDir,safeName)
                    val size=if(cursor.isNull(2))-1L else cursor.getLong(2)
                    val modified=if(cursor.isNull(3))0L else cursor.getLong(3)
                    val marker=java.io.File(cacheDir,cacheFile.name+".meta")
                    val expected="$size|$modified"
                    if(!cacheFile.exists()||!marker.exists()||marker.readText()!=expected){
                        try{
                            val input=contentResolver.openInputStream(uri)?:continue
                            input.use{source->cacheFile.outputStream().use{source.copyTo(it)}}
                            marker.writeText(expected)
                        }catch(_:Exception){cacheFile.delete();continue}
                    }
                    externalRecordingUris[cacheFile.absolutePath]=uri
                    results.add(cacheFile)
                }
            }
        }catch(_:Exception){}
        try{
            val keep=results.map{it.absolutePath}.toSet()
            java.io.File(cacheDir,"recording-folder-imports").listFiles()?.forEach{cached->
                if(cached.extension.lowercase() in setOf("wav","m4a","mp3","3gp")&&cached.absolutePath !in keep){
                    cached.delete();java.io.File(cached.parentFile,cached.name+".meta").delete()
                }
            }
        }catch(_:Exception){}
        return results
    }

    private fun startRecordingImportIfNeeded(){
        val uri=getSharedPreferences("recording_settings",MODE_PRIVATE).getString("tree_uri",null)?:return
        val now=System.currentTimeMillis()
        if(recordingImportInProgress||now-lastRecordingImportAt<5000L)return
        recordingImportInProgress=true;lastRecordingImportAt=now
        Thread({
            importSelectedRecordings()
            runOnUiThread{
                recordingImportInProgress=false
                if(mainVisible&&tab=="Recents"&&recentsPage=="Call Recordings"){
                    recentsBodyCache=null;renderedScreenKey="";showMain()
                }
            }
        },"ShTalkRecordingImport").start()
    }

    private fun retryRecordingExports(){
        val tree=getSharedPreferences("recording_settings",MODE_PRIVATE).getString("tree_uri",null)?.let(Uri::parse)
        if(tree==null){toast("Choose a recording folder first");return}
        toast("Checking recordings to export…")
        Thread({
            var copied=0
            try{
                val treeId=android.provider.DocumentsContract.getTreeDocumentId(tree)
                val parent=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,treeId)
                val children=android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree,treeId)
                val existing=HashSet<String>()
                contentResolver.query(children,arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME),null,null,null)
                    ?.use{c->while(c.moveToNext())existing.add(c.getString(0).orEmpty())}
                val sourceFolders=listOf(java.io.File(getExternalFilesDir(null),"CallRecordings"),java.io.File(filesDir,"CallRecordings"))
                sourceFolders.flatMap{it.listFiles()?.filter{f->f.isFile&&f.extension.lowercase() in setOf("wav","m4a","mp3","3gp")}.orEmpty()}
                    .distinctBy{it.name}.forEach{file->
                        if(file.name in existing)return@forEach
                        val mime=when(file.extension.lowercase()){"wav"->"audio/wav";"mp3"->"audio/mpeg";"3gp"->"audio/3gpp";else->"audio/mp4"}
                        val destination=android.provider.DocumentsContract.createDocument(contentResolver,parent,mime,file.name)
                            ?:return@forEach
                        val output=contentResolver.openOutputStream(destination,"w")?:return@forEach
                        file.inputStream().use{input->output.use{input.copyTo(it)}}
                        copied++
                    }
            }catch(_:Exception){}
            runOnUiThread{toast(if(copied>0)"Exported $copied recording(s)" else "No pending recordings exported")}
        },"ShTalkRecordingRetry").start()
    }

    private fun confirmDeleteRecording(file:java.io.File){
        android.app.AlertDialog.Builder(this).setTitle("Delete recording?")
            .setMessage("This recording will be deleted. You can undo for 5 seconds.")
            .setPositiveButton("Delete"){_,_->deleteRecordingWithUndo(file)}
            .setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }

    private fun deleteRecordingWithUndo(file:java.io.File){
        recordingUndoTask?.let(recordingUndoHandler::removeCallbacks)
        val externalUri=externalRecordingUris[file.absolutePath]
        var deletedUri:Uri?=null
        var trashFile:java.io.File?=null
        var originalName=file.name
        try{
            if(externalUri!=null){
                originalName=android.provider.DocumentsContract.getDocumentId(externalUri).substringAfterLast(':').substringAfterLast('/')
                if(android.provider.DocumentsContract.deleteDocument(contentResolver,externalUri))deletedUri=externalUri
                else{toast("Could not delete recording from selected folder");return}
            }else{
                val hidden=java.io.File(file.parentFile,".pending_${System.currentTimeMillis()}_${file.name}")
                if(!file.renameTo(hidden)){toast("Could not delete recording");return}
                trashFile=hidden
            }
        }catch(_:Exception){toast("Could not delete recording");return}

        val removedUri=deletedUri
        val undoFile=trashFile
        var undoHandled=false
        val sourceTree=getSharedPreferences("recording_settings",MODE_PRIVATE).getString("tree_uri",null)?.let(Uri::parse)
        val finalize={
            try{
                undoFile?.delete()
                if(removedUri!=null){
                    file.delete()
                    listOf(java.io.File(getExternalFilesDir(null),"CallRecordings"),java.io.File(filesDir,"CallRecordings"))
                        .forEach{dir->java.io.File(dir,originalName).takeIf{it.exists()}?.delete()}
                }
                java.io.File(file.parentFile,file.name+".meta").delete()
            }catch(_:Exception){}
            externalRecordingUris.remove(file.absolutePath)
            refreshRecordingsPage()
        }
        val undo={
            undoHandled=true
            try{
                if(undoFile!=null)undoFile.renameTo(file)
                else if(removedUri!=null&&sourceTree!=null){
                    val treeId=android.provider.DocumentsContract.getTreeDocumentId(sourceTree)
                    val parent=android.provider.DocumentsContract.buildDocumentUriUsingTree(sourceTree,treeId)
                    val mime=when(file.extension.lowercase()){"wav"->"audio/wav";"mp3"->"audio/mpeg";"3gp"->"audio/3gpp";else->"audio/mp4"}
                    val restored=android.provider.DocumentsContract.createDocument(contentResolver,parent,mime,originalName)
                    if(restored!=null){
                        contentResolver.openOutputStream(restored,"w")?.use{out->file.inputStream().use{it.copyTo(out)}}
                        externalRecordingUris[file.absolutePath]=restored
                    }
                }
            }catch(_:Exception){toast("Undo failed; the recording may need to be restored manually")}
            if(removedUri==null)externalRecordingUris.remove(file.absolutePath)
            refreshRecordingsPage()
        }
        val dialog=android.app.AlertDialog.Builder(this).setTitle("Recording deleted")
            .setMessage("Undo is available for 5 seconds.")
            .setPositiveButton("Undo"){_,_->recordingUndoTask?.let(recordingUndoHandler::removeCallbacks);recordingUndoTask=null;undo()}
            .setNegativeButton("Done"){_,_->recordingUndoTask?.let(recordingUndoHandler::removeCallbacks);recordingUndoTask=null;undoHandled=true;finalize()}
            .create()
        recordingUndoTask=Runnable{recordingUndoTask=null;undoHandled=true;finalize();try{dialog.dismiss()}catch(_:Exception){}}
        dialog.setOnDismissListener{
            recordingUndoTask?.let(recordingUndoHandler::removeCallbacks);recordingUndoTask=null
            if(!undoHandled){undoHandled=true;finalize()}
        }
        dialog.show()
        styleHistoryDialog(dialog)
        styleHistoryDialog(dialog)
        recordingUndoHandler.postDelayed(recordingUndoTask!!,5000L)
    }

    private fun refreshRecordingsPage(){
        // Rebuilding the list detaches the play button/seek bar. Stop playback
        // first, and never replace a screen the user has already left (e.g.
        // the 5-second undo timeout firing while Settings is open).
        stopRecordingPlayback()
        recentsBodyCache=null;renderedScreenKey=""
        if(mainVisible&&tab=="Recents"&&recentsPage=="Call Recordings")showMain()
    }
    private fun recordingsForNumber(number:String):List<java.io.File>{
        val digits=number.filter(Char::isDigit)
        if(digits.isBlank())return emptyList()
        return listOf(java.io.File(getExternalFilesDir(null),"CallRecordings"),java.io.File(filesDir,"CallRecordings"))
            .flatMap{it.listFiles()?.filter{f->f.isFile&&f.extension.lowercase() in setOf("m4a","3gp","wav","mp3")&&f.name.filter(Char::isDigit).contains(digits)}.orEmpty()}
    }
    private fun openHistoryRecordings(number:String){
        if(recordingsForNumber(number).isEmpty()){toast("No recording for this call");return}
        recordingSearchQuery=number
        recentsPage="Call Recordings"
        showMain()
    }

    private fun chooseRecordingFolder(){
        try{
            val intent=Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply{
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            }
            startActivityForResult(intent,recordingTreeRequestCode)
        }catch(_:Exception){toast("Could not open folder picker")}
    }

    @Deprecated("Uses the system document-tree picker for a persistable folder grant")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==ringtoneRequestCode&&resultCode==RESULT_OK){
            val id=pendingRingtoneContactId
            val uri=data?.getParcelableExtra<Uri>(android.media.RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            pendingRingtoneContactId=null
            if(id!=null)try{
                val values=ContentValues().apply{put(ContactsContract.Contacts.CUSTOM_RINGTONE,uri?.toString())}
                contentResolver.update(ContactsContract.Contacts.CONTENT_URI,values,"${ContactsContract.Contacts._ID}=?",arrayOf(id.toString()))
                toast("Contact ringtone saved")
            }catch(_:Exception){toast("Could not save contact ringtone")}
            return
        }
        if(requestCode!=recordingTreeRequestCode||resultCode!=RESULT_OK)return
        val uri=data?.data?:return
        val flags=(data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        try{contentResolver.takePersistableUriPermission(uri,flags)}catch(_:Exception){}
        getSharedPreferences("recording_settings",MODE_PRIVATE).edit().putString("tree_uri",uri.toString()).apply()
        showSipSetup()
    }

    private fun pasteFromClipboard(){
        if(!::input.isInitialized)return
        val value=clipboardNumber() ?: run{toast("No number found in clipboard");return}
        number=value
        syncingNumberInput=true
        input.setText(value)
        input.setSelection(value.length)
        syncingNumberInput=false
        input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, when(value.length){0->43f;in 1..12->43f;in 13..16->36f;else->30f} * screenScale)
        keypadDeleteView?.visibility=View.VISIBLE
        keypadT9View?.let{showT9Matches(it)}
        updateNumberInput()
        toast("Number pasted")
    }

    /** First-run and re-openable welcome screen. Samsung-style soft surfaces,
     *  one-touch entry into the dialer, and a real tappable developer credit. */
    private fun showWelcome() {
        welcomeOpen=true
        mainVisible=false
        hideDialKeyboard()
        navigationToken++
        appMenuPopup?.dismiss()
        window.statusBarColor=page
        window.navigationBarColor=page
        window.decorView.systemUiVisibility=if(darkMode) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val root=FrameLayout(this).apply{
            setBackgroundColor(page)
            setPadding(0,statusInsetPx()+dp(10),0,(navigationInsetPx()-dp(6)).coerceAtLeast(dp(12)))
            setOnApplyWindowInsetsListener{view,insets->
                view.setPadding(0,
                    insetTop(insets)+dp(10),
                    0,
                    (insetBottom(insets)-dp(6)).coerceAtLeast(dp(12)))
                insets
            }
        }
        // Ambient One UI glows sit behind the content, never over the text.
        root.addView(View(this).apply{
            background=rounded(if(darkMode)0xff123a2c.toInt() else 0xffd8f3e5.toInt(),160)
            alpha=0.55f
        },FrameLayout.LayoutParams(dp(240),dp(240)).apply{gravity=Gravity.TOP or Gravity.START;leftMargin=-dp(80);topMargin=-dp(70)})
        root.addView(View(this).apply{
            background=rounded(if(darkMode)0xff12315c.toInt() else 0xffdceaff.toInt(),160)
            alpha=0.5f
        },FrameLayout.LayoutParams(dp(260),dp(260)).apply{gravity=Gravity.TOP or Gravity.END;rightMargin=-dp(90);topMargin=dp(30)})
        val content=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL
            gravity=Gravity.CENTER_HORIZONTAL
            setPadding(dp(22),dp(10),dp(22),dp(4))
        }
        val mark=FrameLayout(this).apply{
            background=rounded(if(darkMode)0xff17171a.toInt() else 0xffffffff.toInt(),30)
            elevation=dp(10).toFloat()
        }
        mark.addView(ImageView(this).apply{
            setImageResource(R.drawable.ic_launcher_foreground)
            scaleType=ImageView.ScaleType.FIT_CENTER
            setPadding(dp(10),dp(10),dp(10),dp(10))
        },FrameLayout.LayoutParams(dp(92),dp(92)))
        content.addView(mark,LinearLayout.LayoutParams(dp(104),dp(104)).apply{bottomMargin=dp(24)})
        content.addView(label("BANGLADESHI SIP DIALER",11f,accent,true).apply{
            typeface=brandTypeface
            setPadding(dp(10),dp(5),dp(10),dp(5))
            background=rounded(if(darkMode)0xff17352a.toInt() else 0xffe5f6ec.toInt(),12)
        },LinearLayout.LayoutParams(-2,-2).apply{bottomMargin=dp(12)})
        content.addView(label("ShTalk",36f,ink,true).apply{typeface=brandTypeface},LinearLayout.LayoutParams(-2,-2).apply{bottomMargin=dp(8)})
        content.addView(label("Not a native dialer — a Bangladeshi SIP\ndialer mobile app, inspired by Samsung One UI.",15f,mutedInk).apply{
            setLineSpacing(0f,1.12f)
            setPadding(dp(12),0,dp(12),0)
        },LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
        content.addView(label("বাংলাদেশের জন্য তৈরি · স্যামসাং ওয়ান UI দ্বারা অনুপ্রাণিত",12.5f,mutedInk).apply{
            setPadding(dp(14),0,dp(14),0)
        },LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(22)})
        val features=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL}
        fun featureChip(title:String,subtitle:String,iconRes:Int){
            val chip=LinearLayout(this).apply{
                orientation=LinearLayout.HORIZONTAL
                gravity=Gravity.CENTER_VERTICAL
                background=rounded(if(darkMode)0xff17171b.toInt() else 0xffffffff.toInt(),18)
                elevation=dp(3).toFloat()
                setPadding(dp(13),dp(10),dp(16),dp(10))
            }
            chip.addView(ImageView(this).apply{
                setImageResource(iconRes)
                setColorFilter(accent)
                scaleType=ImageView.ScaleType.CENTER_INSIDE
            },LinearLayout.LayoutParams(dp(26),dp(26)).apply{rightMargin=dp(12)})
            val text=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.START}
            text.addView(label(title,13.5f,ink,true).apply{gravity=Gravity.START},LinearLayout.LayoutParams(-2,-2))
            text.addView(label(subtitle,11f,mutedInk).apply{gravity=Gravity.START},LinearLayout.LayoutParams(-2,-2).apply{topMargin=dp(2)})
            chip.addView(text,LinearLayout.LayoutParams(0,-2,1f))
            features.addView(chip,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(9)})
        }
        featureChip("SIM + SIP কল","দুটো রুট, এক অ্যাপে",R.drawable.contacts_drawer_ic_sim)
        featureChip("কল রেকর্ডিং","গুরুত্বপূর্ণ কল সংরক্ষণ",R.drawable.ic_call_record)
        featureChip("Samsung One UI","পরিচিত কন্ট্রোল ও লেআউট",R.drawable.ic_nav_keypad)
        content.addView(features,LinearLayout.LayoutParams(-1,-2))
        content.addView(Space(this),LinearLayout.LayoutParams(1,0,1f))
        content.addView(button("Get started",accent,Color.WHITE){finishWelcome()}.apply{
            width=dp(220)
            textSize=sp(17f)
            typeface=brandTypeface
        },LinearLayout.LayoutParams(dp(220),dp(54)).apply{bottomMargin=dp(18)})
        val credit=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER}
        credit.addView(label("Developed by Shabir Banik",12f,mutedInk),LinearLayout.LayoutParams(-2,-2))
        credit.addView(label("facebook.com/shabirbanik",13f,blue,true).apply{
            setPaintFlags(android.graphics.Paint.UNDERLINE_TEXT_FLAG)
            isClickable=true
            isFocusable=true
            contentDescription="Open developer Facebook page"
            setOnClickListener{openDeveloperLink()}
            setPadding(dp(6),dp(6),dp(6),dp(6))
        },LinearLayout.LayoutParams(-2,-2).apply{topMargin=dp(2)})
        content.addView(credit)
        root.addView(content,FrameLayout.LayoutParams(-1,-1))
        setContentView(root)
    }
    private fun finishWelcome(){
        if(!welcomeOpen)return
        welcomeOpen=false
        getSharedPreferences("ui",MODE_PRIVATE).edit().putBoolean(welcomeSeenKey,true).apply()
        renderedScreenKey=""
        showMain()
        scheduleAutomaticUpdateCheck(1800L)
    }
    private fun openDeveloperLink(){
        val intent=Intent(Intent.ACTION_VIEW,Uri.parse("https://facebook.com/shabirbanik"))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try{startActivity(intent)}catch(_:Exception){toast("Could not open browser")}
    }

    /** Search updates the visible list in place. The header, search field and
     *  IME stay attached, so typing never rebuilds the whole screen. */
    private fun applySearchQuery(newQuery:String){
        queryText=newQuery
        // Mark the cached root stale; the current root stays on screen and only
        // its body is refreshed.
        renderedScreenKey=""
        when(tab){
            "Contacts"->{
                val current=body
                current.removeAllViews()
                contactsBodyCache=current
                showContactsContent()
            }
            "Recents"->{
                val current=body
                current.removeAllViews()
                recentsBodyCache=current
                showRecentsContent()
            }
        }
        // A search that shortens the list while the user was scrolled far down
        // must not leave them staring at empty space below the new rows.
        var parent:android.view.ViewParent?=body.parent
        while(parent is android.view.ViewGroup && parent !is ScrollView) parent=parent.parent
        (parent as? ScrollView)?.scrollTo(0,0)
    }
    private fun rememberSearchQuery(value:String){
        val q=value.trim()
        if(q.isBlank())return
        val prefs=getSharedPreferences("search_history",MODE_PRIVATE)
        val old=prefs.getStringSet("items",emptySet()).orEmpty().toMutableList()
        old.remove(q);old.add(0,q)
        prefs.edit().putStringSet("items",old.take(12).toSet()).apply()
    }
    private fun showSearchHistory(field:EditText){
        val items=getSharedPreferences("search_history",MODE_PRIVATE).getStringSet("items",emptySet()).orEmpty().toList()
        if(items.isEmpty()){toast("No recent searches");return}
        android.app.AlertDialog.Builder(this).setTitle("Recent searches").setItems(items.toTypedArray()){_,which->
            field.setText(items[which]);field.setSelection(field.text?.length?:0)
        }.setNeutralButton("Clear"){_,_->getSharedPreferences("search_history",MODE_PRIVATE).edit().remove("items").apply()}
            .setNegativeButton("Close",null).show().also{styleHistoryDialog(it)}
    }
    private fun showMain() {
        mainVisible=true
        contactDetailOpen=false
        // A debounced search refresh must never yank the user back to the list
        // after they have already navigated into a detail/composer screen.
        pendingSearchRefresh?.let{searchHandler.removeCallbacks(it)}
        pendingSearchRefresh=null
        appMenuPopup?.dismiss()
        // Playback must stop no matter HOW the Recordings page was left
        // (overflow menu, tab swipe, Back or call-end navigation).
        if(recordingPlayer!=null && !(tab=="Recents" && recentsPage=="Call Recordings"))
            stopRecordingPlayback()
        // Call-log selection belongs only to the Call Logs page. Leaving that
        // page (Recordings, another tab, a detail screen) must not leave an
        // invisible selection whose Delete bar still mutates rows.
        if(callLogSelectMode && (tab!="Recents" || recentsPage!="Call Logs")){
            callLogSelectMode=false;selectedCallLogs.clear();callLogVisibleEntries.clear()
        }
        if(!searchOpen)searchEditText=null
        val screenKey="$tab|$recentsPage|$queryText|$callFilter|$keypadCollapsed|$themeName|$expandedRecentKey|$expandedContactKey|$searchOpen|$callLogSelectMode|${selectedCallLogs.size}"
        // An empty rendered key is the existing invalidation signal used by
        // contact/call-log/theme updates. Do not reuse an old root after one
        // of those updates.
        if(renderedScreenKey.isEmpty())screenRootCache.clear()
        screenRootCache[screenKey]?.let{cached->
            mainRootView=cached
            body=cached.findViewWithTag("screenBody") ?: body
            bottomNavView=cached.findViewWithTag("bottomNav")
            renderedScreenKey=screenKey
            setContentView(cached)
            return
        }
        // Recreate the keypad after returning from a details/call screen.  A
        // reused ScrollView can retain its previous scroll offset, making the
        // dial pad appear to jump upward when Back is pressed.
        if(renderedScreenKey==screenKey && ::body.isInitialized && tab!="Keypad")return
        if(tab!="Keypad"){pasteSuggestionView=null;pasteSuggestionLabel=null;keypadDeleteView=null;keypadT9View=null}
        renderedScreenKey=screenKey
        val dark=darkMode
        window.statusBarColor=page;window.navigationBarColor=page
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(page))
        window.decorView.setBackgroundColor(page)
        window.decorView.systemUiVisibility=if(dark)0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        // Reserve the real system-bar insets instead of a fixed guess. This is
        // what keeps the bottom pill and keypad action row above the gesture
        // bar, and the header below the status bar on every screen size.
        // Samsung floats a translucent pill OVER the scrolling list: contact
        // rows keep running behind it and stay faintly visible on the left and
        // right of the selected tab. A vertical LinearLayout used to reserve a
        // solid black strip for the pill, so nothing existed behind it. Use a
        // FrameLayout so the pill can overlay the list instead.
        val root = FrameLayout(this).apply { setBackgroundColor(page) }
        if(oneHandModeEnabled()){
            root.pivotX=0f
            root.post{root.scaleX=.88f;root.translationX=root.width*.06f}
        }
        mainRootView=root
        root.setPadding(0, statusInsetPx()+dp(8), 0, (navigationInsetPx()-dp(6)).coerceAtLeast(dp(8)))
        root.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0,
                insetTop(insets) + dp(8),
                0,
                (insetBottom(insets) - dp(6)).coerceAtLeast(dp(8)))
            insets
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val filterButton=ImageButton(this).apply{
            setImageResource(R.drawable.ic_filter_list); imageTintList=ColorStateList.valueOf(ink)
            background=ColorDrawable(Color.TRANSPARENT); contentDescription="Filter call log"
            setPadding(dp(10),dp(10),dp(10),dp(10))
            setOnClickListener { android.app.AlertDialog.Builder(this@MainActivity).setTitle("Filter call log").setItems(arrayOf("All","Missed","Rejected","Outgoing","Incoming")){_,i->callFilter=arrayOf("All","Missed","Rejected","Outgoing","Incoming")[i];recentsBodyCache=null;renderedScreenKey="";showMain()}.show().also{styleHistoryDialog(it)} }
        }
        val searchButton=button("⌕", Color.TRANSPARENT, ink) {
            // Samsung search is inline: no dialog / separate page. The header
            // becomes a text field and the list below filters as you type.
            if(tab=="Keypad")tab="Contacts"
            // Search and call-log multi-select cannot coexist: the search
            // header hides the "n selected" toolbar but the rows/bottom bar
            // would still act on the invisible selection.
            if(callLogSelectMode){callLogSelectMode=false;selectedCallLogs.clear();callLogVisibleEntries.clear()}
            searchOpen=true
            renderedScreenKey=""
            recentsBodyCache=null;contactsBodyCache=null
            showMain()
            searchEditText?.let{field->
                field.requestFocus()
                field.setSelection(field.text?.length ?: 0)
                (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                    ?.showSoftInput(field,0)
            }
        }.apply { textSize=sp(30f);setPadding(0,0,0,0);gravity=Gravity.CENTER;contentDescription="Search" }
        val overflowButton=button("⋮", Color.TRANSPARENT, ink) { showAppMenuFull() }.apply { textSize=sp(28f);setPadding(0,0,0,0);gravity=Gravity.CENTER;contentDescription="More options" }
        overflowAnchor=overflowButton
        if(searchOpen && (tab=="Recents" || tab=="Contacts")){
            // Samsung's ContactSearchView stays on the same screen: a back
            // arrow, the editable query, and a clear icon replace the title.
            val bar=LinearLayout(this).apply{
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                setPadding(dp(6),dp(2),dp(10),dp(2))
                background=rounded(if(darkMode)0xff1c1c1f.toInt() else 0xffe7e7eb.toInt(),26)
            }
            bar.addView(ImageButton(this).apply{
                setImageResource(R.drawable.contacts_tw_ic_ab_back_mtrl_stroke)
                imageTintList=ColorStateList.valueOf(ink)
                background=ColorDrawable(Color.TRANSPARENT);contentDescription="Close search"
                setPadding(dp(10),dp(10),dp(10),dp(10))
                setOnClickListener{
                    hideDialKeyboard();searchOpen=false;queryText=""
                    renderedScreenKey="";recentsBodyCache=null;contactsBodyCache=null;showMain()
                }
            },LinearLayout.LayoutParams(dp(46),dp(48)))
            val field=EditText(this).apply{
                setSingleLine(true);setText(queryText);hint="Search name or number"
                textSize=sp(16f);setTextColor(ink);setHintTextColor(mutedInk);background=null
                setPadding(dp(6),dp(4),dp(6),dp(4))
                addTextChangedListener(object: android.text.TextWatcher{
                    override fun beforeTextChanged(s: CharSequence?,start:Int,count:Int,after:Int){}
                    override fun onTextChanged(s: CharSequence?,start:Int,before:Int,count:Int){}
                    override fun afterTextChanged(s: android.text.Editable?){
                        queryText=s?.toString().orEmpty()
                        if(queryText.isNotBlank())rememberSearchQuery(queryText)
                        pendingSearchRefresh?.let{searchHandler.removeCallbacks(it)}
                        // Rebuild only the result list. Recreating the whole
                        // root also recreated this EditText (and the IME), which
                        // was the freeze felt while typing a search query.
                        val refresh=Runnable{applySearchQuery(queryText)}
                        pendingSearchRefresh=refresh
                        searchHandler.postDelayed(refresh,220L)
                    }
                })
            }
            field.setOnLongClickListener{showSearchHistory(field);true}
            searchEditText=field
            searchBarView=bar
            bar.addView(field,LinearLayout.LayoutParams(0,dp(48),1f))
            bar.addView(ImageButton(this).apply{
                setImageResource(R.drawable.tw_ic_clear_search_api_mtrl)
                imageTintList=ColorStateList.valueOf(mutedInk)
                background=ColorDrawable(Color.TRANSPARENT);contentDescription="Clear search"
                setPadding(dp(10),dp(10),dp(10),dp(10))
                setOnClickListener{field.text?.clear();field.requestFocus()}
            },LinearLayout.LayoutParams(dp(42),dp(48)))
            head.addView(bar,LinearLayout.LayoutParams(-1,dp(56)).apply{topMargin=if(tab=="Recents")dp(8) else dp(3)})
        }else if(tab=="Recents"){
            if(recentsPage=="Call Recordings"){
                // Samsung opens call recordings as a sub-page with its own
                // compact back toolbar instead of the big Recents header.
                val bar=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(8),0,dp(17),0)}
                bar.addView(ImageButton(this).apply{
                    setImageResource(R.drawable.contacts_tw_ic_ab_back_mtrl_stroke)
                    imageTintList=ColorStateList.valueOf(ink)
                    background=ColorDrawable(Color.TRANSPARENT);contentDescription="Back to call logs"
                    setPadding(dp(10),dp(10),dp(10),dp(10))
                    setOnClickListener{stopRecordingPlayback();recentsPage="Call Logs";recentsBodyCache=null;renderedScreenKey="";showMain()}
                },LinearLayout.LayoutParams(dp(48),dp(48)))
                bar.addView(label("Call recordings",22f,ink,true).apply{typeface=brandTypeface;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(6),0,0,0)},LinearLayout.LayoutParams(0,dp(54),1f))
                head.addView(bar,LinearLayout.LayoutParams(-1,dp(56)).apply{topMargin=if(compactHeight)dp(2) else dp(10)})
            } else if(callLogSelectMode){
                // Samsung's selection header swaps the big "ShTalk" title for a
                // centred "<n> selected" (21sp bold). The action row keeps the
                // search icon and adds the All checkbox on the left plus a plain
                // "Cancel" text button on the right — matching the stock app.
                val titleRow=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER}
                titleRow.addView(label("${selectedCallLogs.size} selected",21f,ink,true).apply{typeface=brandTypeface},LinearLayout.LayoutParams(-2,dp(44)))
                head.addView(titleRow,LinearLayout.LayoutParams(-1,dp(44)).apply{topMargin=dp(69)})
                val allSelected=callLogVisibleEntries.isNotEmpty()&&callLogVisibleEntries.keys.all{selectedCallLogs.containsKey(it)}
                val tools=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(14),0,dp(10),0)}
                val selectAll=LinearLayout(this).apply{
                    orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER
                    isClickable=true;isFocusable=true;contentDescription="Select all"
                    setPadding(dp(10),dp(2),dp(10),dp(2))
                }
                selectAll.addView(ImageView(this).apply{
                    setImageResource(if(allSelected)R.drawable.calllog_ic_checked else R.drawable.calllog_ic_unchecked)
                    imageTintList=ColorStateList.valueOf(if(allSelected)accent else mutedInk)
                    scaleType=ImageView.ScaleType.CENTER_INSIDE
                    importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },LinearLayout.LayoutParams(dp(32),dp(32)))
                selectAll.addView(label("All",12f,ink).apply{includeFontPadding=false;gravity=Gravity.CENTER},LinearLayout.LayoutParams(-2,dp(16)))
                selectAll.setOnClickListener{press(selectAll){
                    if(allSelected)selectedCallLogs.clear() else callLogVisibleEntries.forEach{(k,v)->selectedCallLogs[k]=v}
                    recentsBodyCache=null;renderedScreenKey="";showMain()
                }}
                tools.addView(selectAll,LinearLayout.LayoutParams(-2,dp(56)))
                tools.addView(Space(this),LinearLayout.LayoutParams(0,dp(56),1f))
                tools.addView(button("Cancel",Color.TRANSPARENT,ink){exitCallLogSelectMode()}.apply{
                    textSize=sp(16f);setPadding(dp(14),0,dp(14),0);gravity=Gravity.CENTER;contentDescription="Cancel selection"
                },LinearLayout.LayoutParams(-2,dp(56)))
                tools.addView(searchButton,LinearLayout.LayoutParams(dp(48),dp(56)))
                head.addView(tools,LinearLayout.LayoutParams(-1,dp(56)).apply{topMargin=dp(74)})
            }else{
            // Samsung expands the call log title into a large centred header
            // and pushes the filter/search/overflow icons to their own row.
            val titleRow=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER}
            val phoneTitle=label("ShTalk",27f,ink,true).apply{typeface=brandTypeface}
            titleRow.addView(phoneTitle,LinearLayout.LayoutParams(-2,dp(44)))
            head.addView(titleRow,LinearLayout.LayoutParams(-1,dp(44)).apply{topMargin=dp(69)})
            // Samsung's call-log action row measures ~60dp tall (dx450:
            // 169px). Use 56dp so each icon has a >=48dp touch target while
            // keeping the stock vertical rhythm.
            val tools=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.END or Gravity.CENTER_VERTICAL;setPadding(0,0,dp(17),0)}
            tools.addView(filterButton,LinearLayout.LayoutParams(dp(40),dp(56)))
            tools.addView(searchButton,LinearLayout.LayoutParams(dp(40),dp(56)))
            tools.addView(overflowButton,LinearLayout.LayoutParams(dp(36),dp(56)))
            head.addView(tools,LinearLayout.LayoutParams(-1,dp(56)).apply{topMargin=dp(74)})
            }
        }else{
            if(ultimateTheme){
                val hero=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(16),dp(14),dp(14));background=roundedGradient(if(darkMode)intArrayOf(0xFF242650.toInt(),0xFF171A35.toInt()) else intArrayOf(0xFFEDE9FF.toInt(),0xFFF9F7FF.toInt()),28);elevation=dp(4).toFloat()}
                val top=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
                top.addView(label(if(tab=="Contacts")"Contacts" else if(tab=="Keypad")"Dialer" else "Favourites",24f,ink,true).apply{gravity=Gravity.START},LinearLayout.LayoutParams(0,dp(42),1f))
                if(tab=="Contacts")top.addView(button("＋",Color.TRANSPARENT,accent){showAddContact()}.apply{textSize=sp(26f);contentDescription="Add contact"},LinearLayout.LayoutParams(dp(44),dp(44)))
                top.addView(searchButton,LinearLayout.LayoutParams(dp(44),dp(44)));top.addView(overflowButton,LinearLayout.LayoutParams(dp(40),dp(44)));hero.addView(top)
                hero.addView(label(if(tab=="Keypad")"Fast dial · SIM + SIP" else "Your people, ready when you are",12f,mutedInk).apply{gravity=Gravity.START;setPadding(0,dp(3),0,0)})
                head.addView(hero,LinearLayout.LayoutParams(-1,dp(96)).apply{setMargins(dp(12),dp(8),dp(12),dp(10))})
            }else{
                val bar=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(28),0,dp(17),0)}
                if(tab=="Keypad") bar.addView(Space(this),LinearLayout.LayoutParams(0,dp(44),1f))
                else bar.addView(label(if(tab=="Contacts") "ShTalk" else "Favourites",22f,ink,true).apply{typeface=brandTypeface;gravity=Gravity.CENTER_VERTICAL},LinearLayout.LayoutParams(0,dp(54),1f))
                if(tab=="Contacts") bar.addView(button("＋", Color.TRANSPARENT, ink) { showAddContact() }.apply{textSize=sp(28f);setPadding(0,0,0,0);contentDescription="Add contact"},LinearLayout.LayoutParams(dp(40),dp(48)))
                bar.addView(searchButton,LinearLayout.LayoutParams(dp(40),dp(48)));bar.addView(overflowButton,LinearLayout.LayoutParams(dp(36),dp(48)))
                head.addView(bar,LinearLayout.LayoutParams(-1,dp(56)).apply{topMargin=if(tab=="Keypad")dp(0) else dp(3)})
            }
        }
        // For Recents the header (big "ShTalk" title + tools) lives INSIDE the
        // scroll content so it scrolls away and returns naturally, exactly like
        // Samsung's call log. Keeping it outside with a scroll-driven resize
        // changed the ScrollView viewport mid-scroll and caused a feedback loop
        // (scroll -> resize -> clamp -> scroll) plus a sudden content jump.
        if(tab!="Recents") content.addView(head)
        // SIP registration belongs in the SIP settings/call surfaces; Samsung's
        // Contacts tab keeps the header clean without a status banner.
        mainSipStatusView=null
        bindSipStatus()
        // Reserve the pill's height as bottom padding but keep clipToPadding off
        // so the last list rows still paint behind the translucent pill. This
        // also keeps the keypad grid at exactly the same height as before.
        val scroll=ScrollView(this).apply{isFillViewport=true;clipToPadding=false;setPadding(0,0,0,dp(56))}
        // Expanded recents rows change the structure of the cached list; force
        // a fresh render so the selected row receives its detail fields and
        // action pills instead of reusing the collapsed cached view.
        if(tab=="Recents" && renderedExpandedRecentKey!=expandedRecentKey){
            // Keep the previous list painted while the provider query rebuilds
            // the expanded row. Hiding it here produced a full black frame on
            // slower devices and looked like the screen was stuck loading.
            if(::body.isInitialized) body.visibility=View.VISIBLE
            recentsBodyCache=null
            renderedExpandedRecentKey=expandedRecentKey
        }
        if(tab=="Contacts" && renderedExpandedContactKey!=expandedContactKey){
            contactsBodyCache=null
            renderedExpandedContactKey=expandedContactKey
        }
        val cachedBody=when(tab){"Contacts"->contactsBodyCache;"Recents"->recentsBodyCache;else->null}
        val needsBodyRender=cachedBody==null
        body = cachedBody ?: LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0,dp(4),0,dp(12)) }
        body.tag="screenBody"
        body.visibility=View.VISIBLE
        body.setBackgroundColor(page)
        (body.parent as? android.view.ViewGroup)?.removeView(body)
        if(tab=="Recents"){
            // Header + list share one scroll host. The ScrollView's own height
            // never changes, so there is no viewport feedback loop and the
            // title simply scrolls off / scrolls back in with zero jank.
            val scrollHost=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
            scrollHost.addView(head,LinearLayout.LayoutParams(-1,-2))
            scrollHost.addView(body,LinearLayout.LayoutParams(-1,-2))
            scroll.addView(scrollHost,android.view.ViewGroup.LayoutParams(-1,-2))
        }else{
            scroll.addView(body,android.view.ViewGroup.LayoutParams(-1,-2))
        }
        content.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        root.addView(content,FrameLayout.LayoutParams(-1,-1))
        // Samsung fades the Recents/Contacts list into the page colour behind
        // the floating pill (#17171a card -> #010102 page over ~114dp). Without
        // this scrim the bright card runs straight under the bar and the pill
        // looks glued to the list instead of separated from it. Added before
        // the nav so the pill still draws on top; touches pass through to the
        // list because this view is not clickable.
        if(tab!="Keypad"){
            root.addView(View(this).apply{
                background=android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.TRANSPARENT,page))
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },FrameLayout.LayoutParams(-1,dp(103)).apply{gravity=Gravity.BOTTOM})
        }
        // Lazy-append the contact list as the user scrolls, so the screen can
        // show every contact without inflating thousands of rows at once.
        if(tab=="Contacts"){
            scroll.setOnScrollChangeListener{_,_,_,_,_ -> if(!scroll.canScrollVertically(1)) appendContactRows(40) }
        }
        if(needsBodyRender)body.addView(label("",1f,Color.TRANSPARENT),LinearLayout.LayoutParams(1,dp(1)))
        // The Figma keypad frame has no persistent bottom navigation. Recents and Contacts
        // remain reachable through the hamburger menu and the existing swipe gesture.
        // Recents/Contacts use the Samsung bottom pill directly; do not add a
        // second floating keypad button that compresses the pill after expand.
        // Measured from the live Samsung dialer: 233x56dp pill with 64dp tab
        // items, 8dp gaps and 12dp side padding; #252526 body, #3b3b3c highlight.
        // Sampled from the live Samsung dialer: pill body #212626 (top) ->
        // #252527 (middle) -> #232325 (bottom), cool slate tint, and an opaque
        // finish — list content must NOT show through the pill. The old alpha
        // version leaked sharp contact text into the bar, so use solid colours.
        val nav=row().apply{tag="bottomNav";setPadding(dp(12),dp(4),dp(12),dp(4));setBackground(if(dark)roundedGradient(intArrayOf(0xff212626.toInt(),0xff252527.toInt(),0xff252527.toInt(),0xff232325.toInt()),26) else roundedGradient(intArrayOf(0xfff7f7f9.toInt(),0xfff6f6f8.toInt(),0xfff6f6f8.toInt(),0xfff5f5f7.toInt()),26));elevation=dp(2).toFloat()}
        // Exact Samsung One UI tab glyphs: the unselected states are outlined,
        // the selected states are solid (phone_tab_ic_*_focused). Only the
        // keypad has a single shared glyph, so it is used for both states.
        listOf(
            Triple("Keypad",com.amader.dialing.R.drawable.ic_nav_keypad,com.amader.dialing.R.drawable.ic_nav_keypad),
            Triple("Recents",com.amader.dialing.R.drawable.ic_nav_recents,com.amader.dialing.R.drawable.ic_nav_recents_selected),
            Triple("Contacts",com.amader.dialing.R.drawable.ic_nav_contacts,com.amader.dialing.R.drawable.ic_nav_contacts_selected)
        ).forEachIndexed{index,(title,icon,selectedIcon)->
            val selected=tab==title
            // Samsung's selected highlight is #3b3b3c -> #3e3e3f -> #3c3c3d
            // (dark) with a clear vertical gradient, fully opaque. Unselected
            // icons are near-white #e9e9ec rather than the grey we used before.
            val idleTint=if(dark)0xffe9e9ec.toInt() else 0xff88888d.toInt()
            val item=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;isClickable=true;contentDescription="Open $title";setPadding(0,dp(2),0,dp(2));if(selected)background=if(dark)roundedGradient(intArrayOf(0xff3b3b3c.toInt(),0xff3e3e3f.toInt(),0xff3c3c3d.toInt()),21) else roundedGradient(intArrayOf(0xffdbdbdb.toInt(),0xffddddde.toInt(),0xffdadadc.toInt()),21);setOnClickListener{if(tab!=title){hideDialKeyboard();if(tab=="Recents"&&recentsPage=="Call Recordings")stopRecordingPlayback();tab=title;queryText="";searchOpen=false;if(title=="Recents")recentsPage="Call Logs";showMain()}}}
            item.addView(ImageView(this).apply{setImageResource(if(selected)selectedIcon else icon);setColorFilter(if(selected)ink else idleTint);scaleType=ImageView.ScaleType.CENTER
                // Samsung draws the glyphs 3px higher inside the pill; align
                // the baseline so all three icons sit exactly on its rows.
                translationY=-3f},LinearLayout.LayoutParams(-1,dp(25)))
            item.addView(label(title,12f,if(selected)ink else idleTint,selected).apply{typeface=brandTypeface},LinearLayout.LayoutParams(-1,dp(17)))
            nav.addView(item,LinearLayout.LayoutParams(0,dp(48),1f).apply{if(index<2)rightMargin=dp(8)})
        }
        if(tab=="Recents"&&callLogSelectMode){
            // Samsung swaps the bottom tab pill for a contextual action bar
            // while call-log rows are selected: Copy phone number + Delete.
            val selectBar=buildCallLogBottomBar()
            root.addView(selectBar,FrameLayout.LayoutParams(dp(233),dp(56)).apply{gravity=Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL})
            bottomNavView=null
        }else{
            root.addView(nav,FrameLayout.LayoutParams(dp(233),dp(56)).apply{gravity=Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL})
            nav.visibility=if(number.isBlank()||tab!="Keypad")View.VISIBLE else View.GONE
            bottomNavView=nav
        }
        if(needsBodyRender){
            body.removeAllViews()
            if(tab=="Recents"){showRecentsContent();recentsBodyCache=body}
            else if(tab=="Contacts"){showContactsContent();contactsBodyCache=body}
            else if(tab=="Favourites") showFavoritesContent()
            else showKeypad()
        }
        root.isFocusableInTouchMode=true
        // Stealing focus here while the inline search field is open hid the
        // keyboard on every debounced rebuild.
        if(!searchOpen){ root.requestFocus(); searchBarView=null }
        screenRootCache[screenKey]=root
        setContentView(root)
        // A rebuilt search header creates a new EditText. Restore focus/IME so
        // inline search stays editable after any refresh or Back navigation.
        if(searchOpen) searchEditText?.post(Runnable{
            val field=searchEditText ?: return@Runnable
            field.requestFocus()
            field.setSelection(field.text?.length ?: 0)
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(field,0)
        })
        if(tab=="Keypad"){
            // Keep the Samsung keypad anchored while T9 matches are displayed.
            scroll.postDelayed({scroll.scrollTo(0,0);body.translationY=0f},120L)
        }
        enter(root,transitionDirection)
        transitionDirection=1f
    }
    private fun showKeypad() {
        body.gravity=Gravity.CENTER_HORIZONTAL or Gravity.TOP
        body.setPadding(0,dp(8),0,dp(4))
        // Keep the keypad anchored to the same bottom position while T9 rows appear.
        // Results occupy the upper area and must not push the dial grid below the fold.
        body.translationY = 0f
        val numberLine=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        val t9Results=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            gravity=Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            // T9 matches are constrained to their reserved area; otherwise a
            // provider returning tall rows can draw over and hide keypad keys.
            clipChildren=true
            clipToPadding=true
            setPadding(dp(12),0,dp(12),dp(4))
        }
        lateinit var deleteButton:TextView
        // Samsung keeps the same typography, but a real EditText gives the
        // number a movable caret, selection handles and long-press Paste.
        input = EditText(this).apply {
            setText(if(number.isEmpty()) "" else number)
            // Samsung DialpadEditTextStyle: dialpad_digits_text_size = 43dp.
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 43f * screenScale)
            setTextColor(ink)
            setTypeface(uiRegular)
            setSingleLine(true)
            ellipsize=android.text.TextUtils.TruncateAt.END
            minimumHeight=dp(64)
            gravity=Gravity.CENTER
            background=null
            isCursorVisible=true
            inputType=android.text.InputType.TYPE_CLASS_PHONE
            // Samsung's dialer gives the number a real caret but keeps the
            // built-in keypad as the only keyboard. Never raise the IME here.
            setShowSoftInputOnFocus(false)
            setPadding(dp(4),0,dp(4),0)
            // Keypad taps replace the text programmatically; only user edits
            // should write back into `number`.
            addTextChangedListener(object: android.text.TextWatcher{
                override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
                override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){}
                override fun afterTextChanged(s:android.text.Editable?){
                    if(syncingNumberInput)return
                    val typed=s?.toString().orEmpty()
                    if(typed==number)return
                    number=typed
                    input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, when(number.length){0->43f;in 1..12->43f;in 13..16->36f;else->30f} * screenScale)
                    keypadDeleteView?.visibility=if(number.isBlank())View.INVISIBLE else View.VISIBLE
                    keypadT9View?.let{showT9Matches(it)}
                    refreshPasteSuggestion()
                }
            })
            // Long press shows Android's native Paste action. Refreshing here
            // also reveals our clipboard chip if the keyboard hides its toolbar.
            setOnLongClickListener{ refreshPasteSuggestion(); false }
        }
        numberLine.addView(input,LinearLayout.LayoutParams(0,dp(96),1f))
        keypadT9View=t9Results
        // Match Samsung Phone's centered clipboard prompt: clipboard icon +
        // “Paste number from clipboard” in a compact floating surface.
        val pasteOverlay=FrameLayout(this).apply{
            visibility=View.GONE
            isClickable=false
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val pastePrompt=LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL
            gravity=Gravity.CENTER_VERTICAL
            setPadding(dp(16),dp(8),dp(16),dp(8))
            background=GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xffe2e8ff.toInt(),0xffe0f8f3.toInt())
            ).apply{cornerRadius=dp(40).toFloat()}
            elevation=dp(5).toFloat()
            isClickable=true;isFocusable=true
            contentDescription="Paste number from clipboard"
            setOnClickListener{pasteFromClipboard()}
            addView(ImageView(this@MainActivity).apply{
                setImageResource(R.drawable.ic_paste_rectangle_portrait_on_clipboard)
                setColorFilter(0xFF010102.toInt())
                scaleType=ImageView.ScaleType.CENTER_INSIDE
            },LinearLayout.LayoutParams(dp(19),dp(18)).apply{rightMargin=dp(6)})
            val pasteText=label("Paste number from clipboard",12f,0xFF010102.toInt(),true).apply{
                typeface=brandTypeface
                maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END
            }
            pasteSuggestionLabel=pasteText
            addView(pasteText,LinearLayout.LayoutParams(-2,-2))
        }
        val promptParams=FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        pasteOverlay.addView(pastePrompt,promptParams)
        pasteOverlay.post{
            val root=mainRootView ?: return@post
            val regionLoc=IntArray(2);val rootLoc=IntArray(2)
            t9Results.getLocationOnScreen(regionLoc);root.getLocationOnScreen(rootLoc)
            val centerY=regionLoc[1]-rootLoc[1]+t9Results.height/2+dp(20)
            val lp=pastePrompt.layoutParams as? FrameLayout.LayoutParams ?: return@post
            lp.topMargin=(centerY-pastePrompt.height/2).coerceAtLeast(0)
            pastePrompt.layoutParams=lp
        }
        mainRootView?.addView(pasteOverlay,FrameLayout.LayoutParams(-1,-1))
        pasteSuggestionView=pasteOverlay
        deleteButton=button("",Color.TRANSPARENT,mutedInk){deleteNumberAtCursor()}.apply{setCompoundDrawablesWithIntrinsicBounds(R.drawable.phone_keypad_ic_delete,0,0,0);compoundDrawableTintList=ColorStateList.valueOf(mutedInk);visibility=if(number.isBlank())View.INVISIBLE else View.VISIBLE;setOnLongClickListener{number="";updateNumberInput();showT9Matches(t9Results);deleteButton.visibility=View.INVISIBLE;true}}
        deleteButton.contentDescription="Delete number"
        keypadDeleteView=deleteButton
        refreshPasteSuggestion()
        // Samsung reserves a generous blank area above the dial grid and keeps
        // the number row and keypad anchored while typing.
        body.addView(t9Results,LinearLayout.LayoutParams(-1,dp(if(compactHeight)54 else 146)))
        if(number.isNotBlank())showT9Matches(t9Results)
        body.addView(numberLine, LinearLayout.LayoutParams(-1,dp(if(compactHeight)78 else 96)))
        val keys = listOf(listOf("1","2","3"),listOf("4","5","6"),listOf("7","8","9"),listOf("*","0","#"))
        val letters=mapOf("0" to "+","2" to "ABC","3" to "DEF","4" to "GHI","5" to "JKL","6" to "MNO","7" to "PQRS","8" to "TUV","9" to "WXYZ")
        keys.forEach { line ->
            val r=row().apply{setPadding(0,0,0,0)}; line.forEach { key ->
                val keyButton=LinearLayout(this).apply{
                    orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER
                     background=if(ultimateTheme)RippleDrawable(ColorStateList.valueOf(if(darkMode)0x35FFFFFF else 0x18000000),roundedGradient(if(darkMode)intArrayOf(0xFF25274A.toInt(),0xFF1D1F3A.toInt()) else intArrayOf(0xFFFFFFFF.toInt(),0xFFF0EDFF.toInt()),28),null) else RippleDrawable(ColorStateList.valueOf(if(darkMode)0x29FFFFFF else 0x1A000000),rounded(Color.TRANSPARENT,40),rounded(Color.WHITE,40))
                     elevation=dp(if(ultimateTheme)4 else 0).toFloat()
                    isClickable=true;isFocusable=true;contentDescription=if(key=="*")"Star" else if(key=="#")"Pound" else key
                    
                    val contentGroup = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                        isClickable=false; isFocusable=false
                        addView(dpLabel(key,if(key=="*"||key=="#")35f else if(compactHeight)30f else 33f,ink,false),LinearLayout.LayoutParams(-1,dp(if(compactHeight)38 else 42)))
                        // Samsung marks "1" with a voicemail glyph rather than letters.
                        val sub:View=if(key=="1") FrameLayout(this@MainActivity).apply{
                            addView(VoicemailGlyph(this@MainActivity, mutedInk),FrameLayout.LayoutParams(dp(18),dp(10),Gravity.CENTER))
                        } else dpLabel(letters[key].orEmpty(),12f,mutedInk,false)
                        // Samsung tucks the letters/voicemail glyph tightly under
                        // the digit; translation keeps the digit itself anchored.
                        sub.translationY=-dp(11).toFloat()
                        addView(sub,LinearLayout.LayoutParams(-1,dp(18)))
                    }
                    addView(contentGroup, LinearLayout.LayoutParams(-1, -2))
                    
                    setOnClickListener { keypadFeedback(key);insertNumberAtCursor(key);deleteButton.visibility=View.VISIBLE }
                    attachStillLongPress(this, contentGroup) {
                    if(key=="0"){
                        val balanceTarget=getSharedPreferences("dialer",MODE_PRIVATE).getString("long_press_zero","").orEmpty().trim()
                        if(balanceTarget.isNotBlank()) startSipCall(balanceTarget,allowShortServiceCode=true)
                        else insertNumberAtCursor("+")
                    }else{
                        val saved=getSharedPreferences("dialer",MODE_PRIVATE).getString("speed_$key",null)
                        if(saved.isNullOrBlank())toast("No speed dial assigned to $key")
                        else{
                            number=saved
                            if(!getSharedPreferences("sim_calls",MODE_PRIVATE).getBoolean("ask_before_call",true)) startSipCall(saved)
                            else{showMain();callSim()}
                        }
                    }
                    }
                }
                    // Keep every keypad row at one fixed height.  Previously the
                    // typed/T9 state used a shorter row than the blank state,
                    // which made the entire keypad jump upward on the first tap.
                     val lp=LinearLayout.LayoutParams(0,dp(if(compactHeight)62 else if(ultimateTheme)78 else 72),1f).apply{if(ultimateTheme){setMargins(dp(5),dp(5),dp(5),dp(5))}};r.addView(keyButton,lp)
            }; body.addView(r)
        }
        // Samsung shows only the green call button on an empty keypad; the
        // add-contact and delete controls appear once a number is entered.
        val actions=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(0,0,0,0)}
        val addContact=button("＋",Color.TRANSPARENT,mutedInk){showAddContact()}.apply{textSize=sp(30f);setPadding(0,0,0,0);contentDescription="Add contact";visibility=if(number.isBlank())View.INVISIBLE else View.VISIBLE}
        addContactAction=addContact
        actions.addView(addContact,LinearLayout.LayoutParams(0,dp(if(compactHeight)64 else 72),1f))
        val callButton=ImageButton(this).apply{
            setImageResource(R.drawable.phone_keypad_ic_call)
            imageTintList=ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(18),dp(18),dp(18),dp(18))
            background=RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),rounded(accent,40),rounded(Color.WHITE,40))
            contentDescription="Call"
            setOnClickListener{dialButtonAction()}
        }
        val callSize=if(compactHeight)56 else 64
        val callWrap=LinearLayout(this).apply{gravity=Gravity.CENTER;addView(callButton,LinearLayout.LayoutParams(dp(callSize),dp(callSize)))}
        
        applySamsungTap(addContact)
        applySamsungTap(callWrap, callButton)
        applySamsungTap(deleteButton)
        
        actions.addView(callWrap,LinearLayout.LayoutParams(0,dp(callSize),1f))
        deleteActionView=deleteButton
        actions.addView(deleteButton,LinearLayout.LayoutParams(0,dp(if(compactHeight)64 else 72),1f))
        body.addView(actions,LinearLayout.LayoutParams(-1,dp(if(compactHeight)70 else 89)))
        // The built-in keypad is the only keyboard on this screen. Dismiss any
        // IME left open by the search field / another screen.
        hideDialKeyboard()
    }
    private fun showCallChooser(){
        if(number.isBlank()){toast("Enter a number first");return}
        // Settings → SIM calls. When the SIM/SIP prompt is disabled every
        // generic Call button dials straight over SIP (no extra dialog).
        // Explicit SIM surfaces (swipe action, Contacts SIM chip, history
        // detail "Call via SIM") still call callSim() directly.
        if(!getSharedPreferences("sim_calls",MODE_PRIVATE).getBoolean("ask_before_call",true)){
            startSipCall(number)
            return
        }
        // The green dial button and the row's Call action must place a call
        // directly. Opening a history dialog here forced a second tap and made
        // one-tap calling from Recents effectively broken.
        val options=arrayOf("Call via SIM","Call via SIP")
        android.app.AlertDialog.Builder(this).setTitle("Choose calling method").setItems(options){dialog,which->
            // The list item callback does not reliably auto-dismiss on all
            // platform versions. Dismiss first so the call screen (or system
            // dialer) is never left behind a modal dialog.
            dialog.dismiss()
            if(which==0)callSim() else startSipCall(number)
        }.setNegativeButton("Cancel"){_,_->
            hideDialKeyboard()
            renderedScreenKey=""
            if(tab=="Keypad") showMain()
        }.show().also{styleHistoryDialog(it)}
    }
    private fun dialButtonAction(){
        hideDialKeyboard()
        if(number.isBlank()){
            val last=getSharedPreferences("dialer",MODE_PRIVATE).getString("last_dialed","").orEmpty()
            if(last.isBlank()){toast("Enter a number first");return}
            number=last
            showCallChooser()
            return
        }
        showCallChooser()
    }
    private fun callSim() {
        if(number.isBlank()){ toast("Enter a number first"); return }
        normalizeDialTarget(number)?.let{number=it}
        getSharedPreferences("dialer",MODE_PRIVATE).edit().putString("last_dialed",number).apply()
        if(checkSelfPermission(Manifest.permission.CALL_PHONE)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE),10)
            return
        }
        // Hand the call to the system telephony stack so the carrier call flow,
        // dual-SIM choice and in-call UI stay system-owned.
        placeSimCall()
    }
    // One normalizer for every SIM and SIP call entry point. Contacts and
    // call logs may store a number as +8801..., +88 01..., 8801... or the
    // bare +8817... (country code without the trunk 0). Collapse all of them
    // to the 11-digit local form the carrier/SIP provider expects:
    // 01XXXXXXXXX (mobile) and 096XXXXXXXX (internet/voice line).
    private fun normalizeBdNumber(raw:String):String?{
        val value=raw.trim()
        // SIP history may be stored as sip:+8801xxxxxxxxx@domain; use only
        // its user part so it matches the same number in the SIM call log.
        val body=if(value.startsWith("sip:",true)||value.startsWith("sips:",true))
            value.substringAfter(':').substringBefore('@').substringBefore(';').trim()
        else value
        val d=body.filter(Char::isDigit)
        if(d.isBlank())return null
        val local=when{
            d.startsWith("00880")&&d.length>=15->"0"+d.substring(5).removePrefix("0").take(10)
            d.startsWith("880")&&d.length>=13->"0"+d.substring(3).removePrefix("0").take(10)
            d.startsWith("88")&&d.length>=12->"0"+d.substring(2).removePrefix("0").take(10)
            d.startsWith("0")&&d.length>=11->d.take(11)
            else->Regex("(01\\d{9}|096\\d{8})").find(d)?.value
                ?:Regex("(1\\d{9}|96\\d{8})").find(d)?.value?.let{"0$it"}
                ?:d
        }
        return local.takeIf{it.length==11&&(it.startsWith("01")||it.startsWith("096"))}
    }
    /** SIM dialing keeps USSD/MMI codes (*121#), pause characters and a leading
     *  '+' intact. Only plain Bangladeshi numbers are collapsed to 01XXXXXXXXX. */
    private fun normalizeDialTarget(raw:String):String?{
        val trimmed=raw.trim()
        if(trimmed.isBlank())return null
        if(trimmed.any{it=='*'||it=='#'})
            return trimmed.filter{it.isDigit()||it in "*#+,;"}.ifBlank{null}
        normalizeBdNumber(trimmed)?.let{return it}
        val digits=trimmed.filter(Char::isDigit)
        if(digits.isBlank())return trimmed
        return if(trimmed.startsWith("+"))"+$digits" else digits
    }
    private fun formatPhoneForDisplay(raw:String):String{
        val country=try{
            (getSystemService(TELEPHONY_SERVICE) as? android.telephony.TelephonyManager)?.networkCountryIso
                ?.takeIf{it.isNotBlank()}?:java.util.Locale.getDefault().country
        }catch(_:Exception){java.util.Locale.getDefault().country}
        return try{android.telephony.PhoneNumberUtils.formatNumber(raw,country.uppercase())?:raw}catch(_:Exception){raw}
    }
    private fun phoneAccountKey(handle:android.telecom.PhoneAccountHandle)=
        "${handle.componentName.flattenToString()}|${handle.id}"

    private fun placeSimCall(){
        val accounts=availableSimAccounts()
        val prefs=getSharedPreferences("sim_calls",MODE_PRIVATE)
        val contactKey="contact_${number.filter(Char::isDigit)}"
        val preferred=prefs.getString(contactKey,null)
        val configured=prefs.getString("default_account","ask")
        val selectedId=preferred?:configured
        val selected=accounts.firstOrNull{phoneAccountKey(it.first)==selectedId}
        if(selected!=null){placeSimCallWithAccount(selected.first);return}
        if(selectedId!="ask"&&accounts.isNotEmpty()){
            prefs.edit().remove(contactKey).apply()
            toast("Preferred SIM is unavailable. Choose a SIM to continue.")
        }
        if(accounts.size>1){
            val labels=(accounts.map{it.second} + "Ask phone system").toTypedArray()
            android.app.AlertDialog.Builder(this).setTitle("Choose SIM")
                .setItems(labels){_,which->
                    if(which<accounts.size)placeSimCallWithAccount(accounts[which].first)
                    else placeSimCallWithAccount(null)
                }.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
            return
        }
        placeSimCallWithAccount(accounts.firstOrNull()?.first)
    }
    private fun availableSimAccounts():List<Pair<android.telecom.PhoneAccountHandle,String>>{
        return try{
            val telecom=getSystemService(android.telecom.TelecomManager::class.java)
            telecom.callCapablePhoneAccounts.mapNotNull{handle->
                val account=telecom.getPhoneAccount(handle)?:return@mapNotNull null
                if(!account.supportedUriSchemes.contains(android.telecom.PhoneAccount.SCHEME_TEL))return@mapNotNull null
                handle to account.label.toString().ifBlank{"SIM ${handle.id}"}
            }.distinctBy{phoneAccountKey(it.first)}
        }catch(_:Exception){emptyList()}
    }
    private fun placeSimCallWithAccount(handle:android.telecom.PhoneAccountHandle?){
        try{
            callHaptic(accepted=true)
            val intent=Intent(Intent.ACTION_CALL,Uri.fromParts("tel",number,null))
            if(handle!=null)intent.putExtra(android.telecom.TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE,handle)
            startActivity(intent)
        }
        catch(e:Exception){toast("Direct call unavailable; opening phone dialer");openSystemDialer()}
    }
    private fun chooseContactSim(phone:String){
        val accounts=availableSimAccounts()
        if(accounts.isEmpty()){toast("No SIM calling accounts are available");return}
        val key="contact_${phone.filter(Char::isDigit)}"
        val choices=(accounts.map{it.second}+"Ask every time").toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("Preferred SIM")
            .setItems(choices){_,which->
                val prefs=getSharedPreferences("sim_calls",MODE_PRIVATE)
                if(which>=accounts.size)prefs.edit().remove(key).apply()
                else prefs.edit().putString(key,phoneAccountKey(accounts[which].first)).apply()
                toast(if(which>=accounts.size)"Will ask every time" else "Preferred SIM saved")
            }.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }
    private fun openSystemDialer(){try{startActivity(Intent(Intent.ACTION_DIAL,Uri.fromParts("tel",number,null)))}catch(e:Exception){toast("No phone dialer available: ${e.localizedMessage}")}}

    /** Parse a tel:/sip: link from Android's resolver or the in-app dialog.
     *  The scheme only decides how the number is extracted; the caller always
     *  gets the same two choices — SIM or SIP — from showCallChooser(). */
    private fun parseCallLink(value:String):String?{
        val text=value.trim()
        if(text.isBlank())return null
        val uri=try{Uri.parse(text)}catch(_:Exception){null}
        val scheme=uri?.scheme?.lowercase(java.util.Locale.getDefault())
        val raw=when(scheme){
            "tel"->uri?.schemeSpecificPart.orEmpty()
            "sip","sips"->uri?.schemeSpecificPart.orEmpty().substringBefore('@').substringBefore(';')
            else->text
        }
        val target=normalizeSipTarget(raw) ?: raw.filter(Char::isDigit).ifBlank{raw.trim()}
        return target.takeIf{it.isNotBlank()}
    }
    private fun handleCallLink(intent:Intent):Boolean{
        if(intent.action!=Intent.ACTION_DIAL&&intent.action!=Intent.ACTION_CALL&&intent.action!=Intent.ACTION_VIEW)return false
        val data=intent.data?:return false
        val target=parseCallLink(data.toString())?:return false
        hideDialKeyboard()
        welcomeOpen=false
        number=target
        getSharedPreferences("dialer",MODE_PRIVATE).edit().putString("last_dialed",target).apply()
        // No keypad step and no forced route: the user picks SIM or SIP once.
        showCallChooser()
        return true
    }
    private fun showOpenCallLinkDialog(){
        val input=EditText(this).apply{
            hint="tel:+8801XXXXXXXXX or sip:096XXXXXXXX"
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine=true
        }
        android.app.AlertDialog.Builder(this).setTitle("Open call link").setView(input)
            .setPositiveButton("Call"){_,_->
                val target=parseCallLink(input.text?.toString().orEmpty())
                if(target==null){toast("Enter a valid tel: or sip: link");return@setPositiveButton}
                hideDialKeyboard()
                welcomeOpen=false
                number=target
                getSharedPreferences("dialer",MODE_PRIVATE).edit().putString("last_dialed",target).apply()
                showCallChooser()
            }
            .setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }
    /** Samsung-style anchored popup menu instead of a full-width dialog. */
    private fun showAppMenuFull(anchorView: View? = null){
        val entries=arrayOf("Keypad","Call logs","Contacts","Recordings","SIP account","Settings","Favourites & speed dial","Appearance","Open call link","Check for updates","Welcome screen")
        val menu=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL
            background=rounded(surface,18)
            setPadding(dp(6),dp(6),dp(6),dp(6));elevation=dp(8).toFloat()
        }
        navigationToken++
        appMenuPopup?.dismiss()
        entries.forEachIndexed{index,title->
            menu.addView(label(title,15f,ink,false).apply{
                gravity=Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(26),0,dp(12),0)
                isClickable=true
                setOnClickListener{appMenuPopup?.dismiss();navigationToken++
                    if(inSipCallScreen) leaveSipCallScreen()
                    when(index){
                    0->{tab="Keypad";showMain()}
                    1->{stopRecordingPlayback();tab="Recents";recentsPage="Call Logs";recentsBodyCache=null;renderedScreenKey="";showMain()}
                    2->{tab="Contacts";showMain()}
                    3->{stopRecordingPlayback();tab="Recents";recentsPage="Call Recordings";recentsBodyCache=null;renderedScreenKey="";showMain()}
                    4->showSipSetup()
                    5->showSipSetup()
                    6->{tab="Favourites";showMain()}
                    7->showThemeChooser()
                    8->showOpenCallLinkDialog()
                    9->checkForUpdates()
                    10->showWelcome()
                }}
            },LinearLayout.LayoutParams(dp(226),dp(49)))
        }
        val popup=android.widget.PopupWindow(menu,dp(238),android.view.ViewGroup.LayoutParams.WRAP_CONTENT,false)
        popup.isOutsideTouchable=true
        popup.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        popup.setOnDismissListener{if(appMenuPopup===popup)appMenuPopup=null}
        appMenuPopup=popup
        val anchor=anchorView ?: overflowAnchor ?: window.decorView
        val loc=IntArray(2);anchor.getLocationOnScreen(loc)
        popup.showAtLocation(anchor,Gravity.TOP or Gravity.END,dp(11),loc[1]-dp(4))
    }

    private fun showAppMenu(){
        val entries=if(tab=="Recents")
            arrayOf("Keypad","Call logs","Contacts","Filter call log","Call recordings","SIP account","Favourites & speed dial","Check for updates","Theme","Open call link")
        else
            arrayOf("Keypad","Call logs","Contacts","SIP account","Settings","Favourites & speed dial","Check for updates","Theme","Open call link")
        android.app.AlertDialog.Builder(this).setTitle("ShTalk").setItems(entries){_,i->
            searchOpen=false;queryText=""
            if(tab=="Recents")when(i){
                0->{tab="Keypad";showMain()}
                1->{tab="Recents";recentsPage="Call Logs";recentsBodyCache=null;renderedScreenKey="";showMain()}
                2->{tab="Contacts";showMain()}
                3->{android.app.AlertDialog.Builder(this).setTitle("Call type").setItems(arrayOf("All","Missed","Rejected","Outgoing","Incoming")){_,j->callFilter=arrayOf("All","Missed","Rejected","Outgoing","Incoming")[j];showMain()}.show().also{styleHistoryDialog(it)}}
                4->{recentsPage="Call Recordings";recentsBodyCache=null;renderedScreenKey="";showMain()}
                5->showSipSetup()
                6->{tab="Favourites";showMain()}
                7->checkForUpdates()
                8->showThemeChooser()
                9->showOpenCallLinkDialog()
            }else when(i){
                0->{tab="Keypad";showMain()}
                1->{tab="Recents";recentsPage="Call Logs";showMain()}
                2->{tab="Contacts";showMain()}
                3->showSipSetup()
                4->openAppSettings()
                5->{tab="Favourites";showMain()}
                6->checkForUpdates()
                7->showThemeChooser()
                8->showOpenCallLinkDialog()
            }
        }.show().also{styleHistoryDialog(it)}
    }
    private fun showThemeChooser(){
        val values=listOf("system","light","dark")
        val titles=arrayOf("Same as device","Light","Dark")
        val prefs=getSharedPreferences("ui",MODE_PRIVATE)
        val current=values.indexOf(prefs.getString("theme","system")).coerceAtLeast(0)
        android.app.AlertDialog.Builder(this).setTitle("Theme").setSingleChoiceItems(titles,current){dialog,which->
            prefs.edit().putString("theme",values[which]).apply()
            // Cached list bodies keep their old text/background colors; drop
            // them so Recents/Contacts are rebuilt in the new theme.
            recentsBodyCache=null;contactsBodyCache=null;renderedScreenKey=""
            if(mainVisible)showMain()
            dialog.dismiss()
        }.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }
    private fun startSipCall(target:String,allowShortServiceCode:Boolean=false){
        val sipTarget=(normalizeSipTarget(target)
            ?: if(allowShortServiceCode)normalizeSipServiceCode(target) else normalizeSipServiceCode(target))
            ?: run { toast("Enter a valid phone or service number");return }
        number=sipTarget
        val p=getSharedPreferences("sip",MODE_PRIVATE)
        val user=p.getString("user","").orEmpty()
        val domain=p.getString("domain","").orEmpty()
        if(user.isNullOrBlank()||domain.isNullOrBlank()){toast("Set up your SIP account first");showSipSetup();return}
        val needed=mutableListOf<String>()
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)needed.add(Manifest.permission.RECORD_AUDIO)
        // Android 12+ needs BLUETOOTH_CONNECT for liblinphone to open the SCO
        // microphone path; without it a Bluetooth headset is one-way audio.
        if(Build.VERSION.SDK_INT>=31 && !btPermissionRequested && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED){needed.add(Manifest.permission.BLUETOOTH_CONNECT);btPermissionRequested=true}
        if(needed.isNotEmpty()){pendingSipTarget=sipTarget;requestPermissions(needed.toTypedArray(),13);return}
        if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){
            pendingNotificationSipTarget=sipTarget
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),16)
            return
        }
        startSipCallNow(sipTarget)
    }
    private fun normalizeSipServiceCode(raw:String):String?{
        val value=raw.trim().replace(" ","").replace("-","")
        return value.takeIf{it.length in 1..32&&it.matches(Regex("\\+?[0-9]+"))}
    }
    private fun startSipCallNow(sipTarget:String){
        val p=getSharedPreferences("sip",MODE_PRIVATE)
        val user=p.getString("user","").orEmpty()
        val domain=p.getString("domain","").orEmpty()
        // The foreground service owns the silent call pill for the whole dial,
        // including while the line is registering in the background.
        SipCallNotificationService.start(this,sipTarget,contactNameFor(sipTarget) ?: sipTarget)
        toast("Opening SIP line for this call…")
        LinphoneSipEngine.connectForCall(this,user,p.getString("auth","").orEmpty(),SipSecretStore.read(this),domain,p.getString("transport","AUTO").orEmpty()){ready,reason->
            runOnUiThread{
                if(ready&&LinphoneSipEngine.call(this,sipTarget,domain)){
                    callHaptic(accepted=true)
                    getSharedPreferences("dialer",MODE_PRIVATE).edit().putString("last_dialed",sipTarget).apply()
                    saveSipRecent(sipTarget)
                    callTarget=sipTarget
                    showSipCallControls(sipTarget)
                }else{
                    // No call was placed — unregister immediately so incoming
                    // calls keep forwarding to the mobile number.
                    LinphoneSipEngine.disconnectAfterCall()
                    SipCallNotificationService.stop(this)
                    toast(reason.ifBlank{LinphoneSipEngine.lastError.ifBlank{LinphoneSipEngine.status}})
                }
            }
        }
    }
    override fun onPause() {
        super.onPause()
        if(clipboardListenerAttached){
            (getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)
                ?.removePrimaryClipChangedListener(clipboardListener)
            clipboardListenerAttached=false
        }
        // The notification channel no longer changes with Activity visibility;
        // the foreground service keeps one silent call pill for the whole call.
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Home / Recents, not an in-app screen transition. The next launcher
        // re-entry starts from an empty keypad unless a call is still live.
        leftToBackground=true
    }
    override fun onResume() {
        super.onResume()
        if(!clipboardListenerAttached){
            (getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)
                ?.addPrimaryClipChangedListener(clipboardListener)
            clipboardListenerAttached=true
        }
        refreshPasteSuggestion()
        // Clear only a notification left by a killed/older service. Never
        // cancel a healthy FGS during the REGISTER window of a pending dial.
        SipCallNotificationService.dismissStale(this)
        // Re-entering from the launcher/Home must not reveal the last number.
        if(leftToBackground&&!inSipCallScreen&&!SipCallNotificationService.serviceActive){
            number=""
            queryText=""
            searchOpen=false
            if(mainVisible){renderedScreenKey="";showMain()}
        }
        leftToBackground=false
        // Activity recreation (rotation) must reattach the call-end listener
        // while the call itself is still alive in the engine.
        if(inSipCallScreen && LinphoneSipEngine.callStateListener==null) bindCallStateListener()
        // The system dialer writes its call-log row after the call returns.
        // Drop our cached Recents list on every return to the foreground.
        if(tab=="Recents"){
            recentsBodyCache=null
            renderedScreenKey=""
            if(mainVisible) showMain()
        }
    }
    private fun saveSipRecent(target:String){
        val prefs=getSharedPreferences("sip_recents",MODE_PRIVATE)
        val existing=prefs.getStringSet("calls",emptySet())?.toMutableSet()?:mutableSetOf()
        activeSipRecentTimestamp=System.currentTimeMillis()
        existing.add("$target|$activeSipRecentTimestamp|0")
        prefs.edit().putStringSet("calls",existing).apply()
    }
    private fun finishSipRecent(target:String,durationSeconds:Int){
        val timestamp=activeSipRecentTimestamp
        if(timestamp<=0L)return
        val prefs=getSharedPreferences("sip_recents",MODE_PRIVATE)
        val entries=prefs.getStringSet("calls",emptySet())?.toMutableSet()?:mutableSetOf()
        val matching=entries.firstOrNull{
            val p=it.split('|')
            p.getOrNull(1)?.toLongOrNull()==timestamp && normalizeSipTarget(p.firstOrNull().orEmpty())==normalizeSipTarget(target)
        }
        if(matching!=null){
            entries.remove(matching)
            entries.add("${matching.substringBeforeLast('|')}|${durationSeconds.coerceAtLeast(0)}")
            prefs.edit().putStringSet("calls",entries).apply()
        }
        indexSipCall(target,durationSeconds)
        indexLatestSipRecording(target,durationSeconds)
        activeSipRecentTimestamp=0L
    }
    private fun styleHistoryDialog(dialog:android.app.AlertDialog){
        dialog.window?.setBackgroundDrawable(rounded(surface,28))
        fun tint(v:View){
            if(v is TextView)v.setTextColor(ink)
            if(v is android.view.ViewGroup)for(i in 0 until v.childCount)tint(v.getChildAt(i))
        }
        dialog.window?.decorView?.post{dialog.window?.decorView?.let{tint(it)}}
    }
    private fun showSipHistory(target:String){
        showCombinedHistory(target)
        return
        val recordingFolders=listOf(getExternalFilesDir(null),filesDir).map{java.io.File(it,"CallRecordings")}
        val recordings=recordingFolders.flatMap{it.listFiles()?.filter{f->f.isFile&&f.name.contains(target.filter{c->c.isDigit()}.takeLast(11))}.orEmpty()}.sortedByDescending{it.lastModified()}
        val rows=getSharedPreferences("sip_recents",MODE_PRIVATE).getStringSet("calls",emptySet()).orEmpty().filter{normalizeSipTarget(it.substringBefore('|'))==normalizeSipTarget(target)}.sortedByDescending{it.split('|').getOrNull(1)?.toLongOrNull()?:0L}.mapIndexed{index,it->
            val parts=it.split('|')
            val stamp=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.SHORT).format(java.util.Date(parts.getOrNull(1)?.toLongOrNull()?:0L))
            val recording=recordings.getOrNull(index)
            val duration=parts.getOrNull(2)?.toIntOrNull() ?: if(recording!=null)try{val m=MediaMetadataRetriever();m.setDataSource(recording.absolutePath);(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.div(1000)?.toInt()?:0).also{m.release()}}catch(_:Exception){0}else 0
            "$stamp  ·  SIP  ·  ${formatDuration(duration)}  ·  ${if(recording!=null)"Recording available" else "No recording"}"
        }.toTypedArray()
        val dialog=android.app.AlertDialog.Builder(this).setTitle(contactNameFor(target)?:target).setItems(rows){_,_->}
            .setPositiveButton("Call"){_,_->number=target;showCallChooser()}
            .setNegativeButton("Close",null)
        if(recordings.isNotEmpty())dialog.setNeutralButton("Open recordings"){_,_->recentsPage="Call Recordings";recentsBodyCache=null;renderedScreenKey="";showMain()}
        dialog.show().also{styleHistoryDialog(it)}
    }
    private fun hasRecordingFor(target:String):Boolean{
        val key=(normalizeSipTarget(target)?:target).filter(Char::isDigit).takeLast(11)
        if(key.isBlank())return false
        val roots=listOf(getExternalFilesDir(null),filesDir).map{java.io.File(it,"CallRecordings")}
        return roots.any{root->root.listFiles()?.any{f->f.isFile&&f.name.filter(Char::isDigit).contains(key)}==true}
    }
    private fun showContactDetailBeforeHistory(target:String){
        hideDialKeyboard();mainVisible=false;contactDetailOpen=false
        val normalized=normalizeSipTarget(target)?:target
        val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(page);setPadding(dp(16),statusInsetPx()+dp(12),dp(16),navigationInsetPx()+dp(10))}
        val photo=contactPhotoFor(normalized);val avatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(accent,90));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND;loadContactPhoto(this,photo)}
        val header=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        header.addView(ImageButton(this).apply{setImageResource(R.drawable.contacts_tw_ic_ab_back_mtrl_stroke);imageTintList=ColorStateList.valueOf(ink);background=ColorDrawable(Color.TRANSPARENT);contentDescription="Back";setPadding(dp(10),dp(10),dp(10),dp(10));setOnClickListener{onBackPressed()}},LinearLayout.LayoutParams(dp(48),dp(64)))
        header.addView(if(avatar.drawable!=null)avatar else label(contactNameFor(normalized)?.firstOrNull()?.uppercase()?:"?",22f,Color.WHITE,true).apply{gravity=Gravity.CENTER;background=rounded(accent,90)},LinearLayout.LayoutParams(dp(74),dp(74)))
        val who=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(14),0,0,0)};who.addView(label(contactNameFor(normalized)?:normalized,24f,ink,true).apply{gravity=Gravity.START});who.addView(label(normalized,16f,mutedInk,false).apply{gravity=Gravity.START});header.addView(who,LinearLayout.LayoutParams(0,dp(80),1f));header.addView(vectorButton(R.drawable.phone_logs_detail_action_bar_info_detail,"Contact details",{openContactInfo(normalized)}),LinearLayout.LayoutParams(dp(48),dp(64)));root.addView(header)
        root.addView(Space(this),LinearLayout.LayoutParams(1,0,1f))
        fun actionButton(icon:Int,title:String,bg:Int,action:()->Unit)=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(dp(8),0,dp(8),0);background=rounded(bg,28);isClickable=true;setOnClickListener{action()};addView(ImageView(this@MainActivity).apply{setImageResource(icon);imageTintList=ColorStateList.valueOf(if(bg==accent)Color.WHITE else ink);setPadding(dp(6),dp(6),dp(6),dp(6))},LinearLayout.LayoutParams(dp(44),dp(52)));addView(label(title,15f,if(bg==accent)Color.WHITE else ink,true).apply{maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END;gravity=Gravity.CENTER})}
        root.addView(actionButton(R.drawable.phone_keypad_ic_call,"Call",accent){number=normalized;showCallChooser()},LinearLayout.LayoutParams(-1,dp(58)).apply{setMargins(0,0,0,dp(10))})
        root.addView(actionButton(R.drawable.call_history_add_tag,"Call history",if(darkMode)0xff242426.toInt() else Color.WHITE){showSamsungCallHistoryDetail(normalized)},LinearLayout.LayoutParams(-1,dp(58)))
        val quick=samsungQuickActions(listOf(
            Triple(R.drawable.phone_favorites_star_off,"Favorites",ink),
            Triple(R.drawable.phone_logs_detail_bottom_bar_share,"Share",0xff31a5f3.toInt()),
            Triple(R.drawable.phone_logs_detail_bottom_bar_block,"Block",mutedInk),
            Triple(R.drawable.phone_logs_detail_bottom_bar_delete,"Delete",missedInk)
        )){action->runDetailQuickAction(action,normalized)}
        root.addView(quick,LinearLayout.LayoutParams(-1,dp(86)).apply{topMargin=dp(12)})
        setContentView(root)
    }

    /** Samsung call-history timeline screen shown after tapping Call history. */
    private fun showSamsungCallHistoryDetail(target:String){
        hideDialKeyboard();mainVisible=false;contactDetailOpen=false
        val normalized=normalizeSipTarget(target)?:target
        data class Entry(val time:Long,val kind:String,val duration:Int,val sip:Boolean)
        val entries=mutableListOf<Entry>()
        try{contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.TYPE,CallLog.Calls.DATE,CallLog.Calls.DURATION,CallLog.Calls.NUMBER),null,null,CallLog.Calls.DATE+" DESC")?.use{c->while(c.moveToNext()){
            val n=normalizeSipTarget(c.getString(3))?:c.getString(3).orEmpty();if(n==normalized)entries.add(Entry(c.getLong(1),when(c.getInt(0)){CallLog.Calls.MISSED_TYPE->"Missed call";CallLog.Calls.INCOMING_TYPE->"Incoming call";CallLog.Calls.REJECTED_TYPE->"Rejected call";else->"Outgoing call"},c.getInt(2),false))
        }}}catch(_:Exception){}
        getSharedPreferences("sip_recents",MODE_PRIVATE).getStringSet("calls",emptySet()).orEmpty().forEach{e->val p=e.split('|');val n=normalizeSipTarget(p.firstOrNull().orEmpty())?:p.firstOrNull().orEmpty();if(n==normalized)entries.add(Entry(p.getOrNull(1)?.toLongOrNull()?:0L,"Outgoing call",p.getOrNull(2)?.toIntOrNull()?:0,true))}
        val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(page);setPadding(dp(16),statusInsetPx()+dp(8),dp(16),navigationInsetPx()+dp(8))}
        val top=LinearLayout(this).apply{gravity=Gravity.CENTER_VERTICAL}
        top.addView(button("‹",Color.TRANSPARENT,ink){onBackPressed()}.apply{contentDescription="Back"},LinearLayout.LayoutParams(dp(54),dp(54)))
        val photo=contactPhotoFor(normalized);val avatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(accent,90));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND;loadContactPhoto(this,photo)}
        top.addView(if(avatar.drawable!=null)avatar else label(contactNameFor(normalized)?.firstOrNull()?.uppercase()?:"?",22f,Color.WHITE,true).apply{gravity=Gravity.CENTER;background=rounded(accent,90)},LinearLayout.LayoutParams(dp(78),dp(78)))
        val who=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(14),0,0,0)};who.addView(label(contactNameFor(normalized)?:normalized,25f,ink,true).apply{gravity=Gravity.START});who.addView(label(normalized,16f,mutedInk,false).apply{gravity=Gravity.START});top.addView(who,LinearLayout.LayoutParams(0,dp(88),1f));top.addView(vectorButton(R.drawable.phone_logs_detail_action_bar_info_detail,"Contact details",{openContactInfo(normalized)}),LinearLayout.LayoutParams(dp(54),dp(54)));root.addView(top)
        val scroll=ScrollView(this);val content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(0,dp(8),0,dp(110))};val dayFmt=java.text.SimpleDateFormat("yyyyMMdd",java.util.Locale.getDefault());val groups=entries.sortedByDescending{it.time}.groupBy{dayFmt.format(java.util.Date(it.time))};
         groups.forEach{(_,list)->val d=java.util.Date(list.first().time);val cal=java.util.Calendar.getInstance();val today=cal.clone() as java.util.Calendar;today.set(java.util.Calendar.HOUR_OF_DAY,0);today.set(java.util.Calendar.MINUTE,0);today.set(java.util.Calendar.SECOND,0);today.set(java.util.Calendar.MILLISECOND,0);val yesterday=today.clone() as java.util.Calendar;yesterday.add(java.util.Calendar.DAY_OF_YEAR,-1);val heading=when{d.time>=today.timeInMillis->"Today";d.time>=yesterday.timeInMillis->"Yesterday";else->java.text.DateFormat.getDateInstance(java.text.DateFormat.FULL).format(d)};content.addView(label(heading,13f,mutedInk,true).apply{gravity=Gravity.START;setPadding(dp(18),dp(14),dp(18),dp(5))},LinearLayout.LayoutParams(-1,dp(42)));val card=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(14),dp(6),dp(14),dp(6));background=rounded(if(darkMode)0xff18181b.toInt() else Color.WHITE,28)};list.forEachIndexed{idx,e->val row=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(8),dp(8),0,dp(8))};row.addView(label(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(e.time)),20f,ink,false).apply{gravity=Gravity.START});val line=LinearLayout(this).apply{gravity=Gravity.CENTER_VERTICAL};val directionIcon=when{e.kind.contains("Missed")->R.drawable.phone_recents_ic_calltype_missed;e.kind.contains("Rejected")->R.drawable.phone_recents_ic_calltype_declined;e.kind.contains("Incoming")->R.drawable.phone_recents_ic_calltype_received;else->R.drawable.phone_recents_ic_calltype_sent};line.addView(ImageView(this).apply{setImageResource(directionIcon);scaleType=ImageView.ScaleType.CENTER;contentDescription=e.kind},LinearLayout.LayoutParams(dp(20),dp(20)).apply{rightMargin=dp(12);gravity=Gravity.CENTER_VERTICAL});line.addView(label(e.kind+(if(e.sip)" · SIP" else "")+" · ${formatDuration(e.duration)}",16f,if(e.kind.contains("Missed"))missedInk else mutedInk,false).apply{gravity=Gravity.CENTER_VERTICAL;includeFontPadding=false});row.addView(line);card.addView(row,LinearLayout.LayoutParams(-1,dp(78)));if(idx<list.size-1)card.addView(View(this).apply{setBackgroundColor(divider)},LinearLayout.LayoutParams(-1,dp(1)))};content.addView(card,LinearLayout.LayoutParams(-1,dp(84*list.size+12)).apply{setMargins(dp(4),0,dp(4),dp(10))})}
        scroll.addView(content);root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f));val actions=samsungQuickActions(listOf(
            Triple(R.drawable.phone_favorites_star_off,"Favorites",ink),
            Triple(R.drawable.phone_logs_detail_bottom_bar_share,"Share",0xff31a5f3.toInt()),
            Triple(R.drawable.phone_logs_detail_bottom_bar_block,"Block",mutedInk),
            Triple(R.drawable.phone_logs_detail_bottom_bar_delete,"Delete",missedInk)
        )){action->runDetailQuickAction(action,normalized)};root.addView(actions,LinearLayout.LayoutParams(-1,dp(86)).apply{topMargin=dp(6)});setContentView(root)
    }

    private fun showCombinedHistory(target:String){
        data class History(val time:Long,val text:String)
        val normalized=normalizeSipTarget(target) ?: target
        val rows=mutableListOf<History>()
        // NUMBER must be in the projection: getColumnIndexOrThrow() on a column
        // that was not queried threw and silently dropped EVERY SIM call-log row.
        try{contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.TYPE,CallLog.Calls.DATE,CallLog.Calls.DURATION,CallLog.Calls.NUMBER),null,null,CallLog.Calls.DATE+" DESC")?.use{c->while(c.moveToNext()){
            val rawNumber=c.getString(3).orEmpty()
            val number=normalizeSipTarget(rawNumber) ?: rawNumber
            if(number!=normalized)continue
            val kind=when(c.getInt(0)){CallLog.Calls.MISSED_TYPE->"Missed";CallLog.Calls.INCOMING_TYPE->"Incoming";CallLog.Calls.REJECTED_TYPE->"Rejected";else->"Outgoing"}
            rows.add(History(c.getLong(1),"$kind  ·  SIM  ·  ${formatDuration(c.getLong(2).toInt())}${if(hasRecordingFor(number))"  ·  Recording available" else ""}"))
        }}}catch(_:Exception){}
         getSharedPreferences("sip_recents",MODE_PRIVATE).getStringSet("calls",emptySet()).orEmpty().forEach{entry->
             val p=entry.split('|');val number=normalizeSipTarget(p.firstOrNull().orEmpty()) ?: p.firstOrNull().orEmpty();val time=p.getOrNull(1)?.toLongOrNull()?:0L
             if(number==normalized)rows.add(History(time,"Outgoing  ·  SIP  ·  ${formatDuration(p.getOrNull(2)?.toIntOrNull()?:0)}${if(hasRecordingFor(number))"  ·  Recording available" else ""}"))
        }
        val items=rows.sortedByDescending{it.time}.map{h->java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.SHORT).format(java.util.Date(h.time))+"  ·  "+h.text}.ifEmpty{listOf("No call history found")}
        val builder=android.app.AlertDialog.Builder(this).setTitle(contactNameFor(normalized)?:normalized).setItems(items.toTypedArray()){_,_->}.setPositiveButton("Call"){_,_->tab="Keypad";number=normalized;showCallChooser()}.setNegativeButton("Close",null)
        if(hasRecordingFor(normalized))builder.setNeutralButton("Recordings"){_,_->recentsPage="Call Recordings";recentsBodyCache=null;renderedScreenKey="";showMain()}
        builder.show().also{styleHistoryDialog(it)}
    }
    private fun showCallHistory(target:String){
        showCombinedHistory(target)
        return
        val rows=mutableListOf<String>()
        try{contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.TYPE,CallLog.Calls.DATE,CallLog.Calls.DURATION),"${CallLog.Calls.NUMBER}=?",arrayOf(target),CallLog.Calls.DATE+" DESC")?.use{c->while(c.moveToNext()){val kind=when(c.getInt(0)){CallLog.Calls.MISSED_TYPE->"Missed";CallLog.Calls.INCOMING_TYPE->"Incoming";CallLog.Calls.REJECTED_TYPE->"Rejected";else->"Outgoing"};val whenText=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.SHORT).format(java.util.Date(c.getLong(1)));rows.add("$kind  ·  ${formatDuration(c.getLong(2).toInt())}  ·  $whenText")}}}catch(_:Exception){}
        if(rows.isEmpty())rows.add("No call history found")
        android.app.AlertDialog.Builder(this).setTitle(contactNameFor(target)?:target).setItems(rows.toTypedArray()){_,_->}.setPositiveButton("Call"){_,_->tab="Keypad";number=target;showCallChooser()}.setNegativeButton("Close",null).show().also{styleHistoryDialog(it)}
    }
    private fun normalizeSipTarget(raw:String):String? {
        val value=raw.trim()
        if(value.isBlank())return null
        normalizeBdNumber(value)?.let{return it}
        val body=if(value.startsWith("sip:",true)||value.startsWith("sips:",true))
            value.substringAfter(':').substringBefore('@').substringBefore(';').trim()
        else value
        val digits=body.filter(Char::isDigit)
        if(digits.length in 7..15) return if(body.startsWith("+")) "+$digits" else digits
        return null
    }
    /**
     * Samsung One UI in-call screen for SIP calls. SIM calls keep using the
     * system dialer (ACTION_CALL) and are deliberately untouched here.
     * Layout mirrors Samsung's InCallUI source: status/timer above the caller,
     * 40sp name above the circular photo, two rows of three 65dp controls with
     * 30dp icons, and a 56dp red hangup circle. Active controls are tinted.
     */
    private fun showSipCallControls(target:String){
        mainVisible=false;callTarget=target;inSipCallScreen=true
        addContactReturnTab=null;contactDetailOpen=false
        // Full-bleed contact-card photo exactly like the Samsung InCallUI: the
        // photo fills the whole screen under a soft top/bottom scrim, while the
        // name and controls float above it. Without a photo the solid page and
        // the large circular avatar are used instead.
        val callerPhoto=contactPhotoFor(target)
        val hasPhoto=callerPhoto!=null
        callScreenPhotoBackdrop=hasPhoto
        val fg=if(hasPhoto)Color.WHITE else ink
        val fgMuted=if(hasPhoto)0xFFD3D3D8.toInt() else mutedInk
        // Over a photo the system bars must use light icons; the normal theme
        // colours are restored by showMain() when the call screen closes.
        window.statusBarColor=if(hasPhoto)Color.BLACK else page
        window.navigationBarColor=if(hasPhoto)Color.BLACK else page
        window.decorView.systemUiVisibility=if(hasPhoto||darkMode)0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val root=FrameLayout(this).apply{setBackgroundColor(if(hasPhoto)Color.BLACK else page)}
        if(hasPhoto){
            // Decode once and share the bitmap between the two layers. The
            // rear layer may crop because it is only a fill, but the caller
            // photo itself is FIT_CENTER so no part of the contact card is
            // ever zoomed or cut off.
            val callerBitmap=decodeContactPhotoScaled(callerPhoto,resources.displayMetrics.widthPixels)
            if(callerBitmap!=null){
                val backdrop=ImageView(this).apply{
                    scaleType=ImageView.ScaleType.CENTER_CROP
                    alpha=.72f
                    setImageBitmap(callerBitmap)
                    if(Build.VERSION.SDK_INT>=31){
                        setRenderEffect(android.graphics.RenderEffect.createBlurEffect(
                            dp(30).toFloat(),dp(30).toFloat(),
                            android.graphics.Shader.TileMode.CLAMP
                        ))
                    }
                    contentDescription="Caller photo background"
                }
                root.addView(backdrop,FrameLayout.LayoutParams(-1,-1))
                root.addView(View(this).apply{
                    setBackgroundColor(0x99000000.toInt())
                },FrameLayout.LayoutParams(-1,-1))
                val foreground=ImageView(this).apply{
                    scaleType=ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds=true
                    setImageBitmap(callerBitmap)
                    contentDescription="Caller photo"
                }
                root.addView(foreground,FrameLayout.LayoutParams(-1,-1))
            }
            // Darken the status-bar area and the bottom control shelf so white
            // text and discs stay legible over any photo.
            root.addView(View(this).apply{
                background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(0xB3000000.toInt(),0x00000000))
            },FrameLayout.LayoutParams(-1,dp(280),Gravity.TOP))
            root.addView(View(this).apply{
                background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(0x00000000,0xF0000000.toInt()))
            },FrameLayout.LayoutParams(-1,dp(660),Gravity.BOTTOM))
        }
        val content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL}
        root.addView(content,FrameLayout.LayoutParams(-1,-1))
        // Compact top bar (matches the app's Samsung header).
        val top=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(8),statusInsetPx()+dp(4),dp(10),dp(2))}
        top.addView(ImageButton(this).apply{
            setImageResource(R.drawable.contacts_tw_ic_ab_back_mtrl_stroke)
            imageTintList=ColorStateList.valueOf(fg)
            background=ColorDrawable(Color.TRANSPARENT)
            contentDescription="Minimize call"
            setPadding(dp(12),dp(12),dp(12),dp(12))
            setOnClickListener{onBackPressed()}
        },LinearLayout.LayoutParams(dp(52),dp(52)))
        top.addView(Space(this),LinearLayout.LayoutParams(0,dp(52),1f))
        var callMore: TextView? = null
        callMore=button("⋮",Color.TRANSPARENT,fg){showAppMenuFull(callMore)}.apply{contentDescription="More options";textSize=sp(26f);setPadding(0,0,0,0)}
        top.addView(callMore,LinearLayout.LayoutParams(dp(44),dp(52)))
        content.addView(top,LinearLayout.LayoutParams(-1,-2))
        // Samsung InCallUI places the call state in a soft pill, the running
        // timer above the caller name, and the large circular photo below it.
        val statusPill=LinearLayout(this).apply{
            gravity=Gravity.CENTER_VERTICAL;setPadding(dp(12),dp(5),dp(12),dp(5))
            background=rounded(if(hasPhoto)0x33FFFFFF else if(darkMode)0xff1c1c1f.toInt() else 0xffe8e8ec.toInt(),20)
        }
        statusPill.addView(View(this).apply{background=rounded(accent,4)},LinearLayout.LayoutParams(dp(7),dp(7)).apply{rightMargin=dp(8)})
        callStatusView=label("Calling…",13f,fgMuted,true).apply{gravity=Gravity.START}
        statusPill.addView(callStatusView,LinearLayout.LayoutParams(-2,dp(20)))
        content.addView(statusPill,LinearLayout.LayoutParams(-2,dp(32)).apply{topMargin=dp(4)})
        callTimerView=label("",17f,fg,true).apply{gravity=Gravity.CENTER;typeface=brandTypeface}
        content.addView(callTimerView,LinearLayout.LayoutParams(-1,dp(26)).apply{topMargin=dp(6)})
        val caller=contactNameFor(target)
        content.addView(label(caller?:target,34f,fg,true).apply{
            typeface=brandTypeface;gravity=Gravity.CENTER;includeFontPadding=false
            setPadding(dp(20),dp(2),dp(20),0);maxLines=1
            ellipsize=android.text.TextUtils.TruncateAt.END
        },LinearLayout.LayoutParams(-1,dp(48)).apply{topMargin=dp(2)})
        val identity=LinearLayout(this).apply{gravity=Gravity.CENTER}
        identity.addView(label("SIP",10f,accent,true).apply{
            background=rounded(if(hasPhoto)0x4011A85F else if(darkMode)0xff143324.toInt() else 0xffdff3e6.toInt(),10)
            setPadding(dp(8),dp(3),dp(8),dp(3))
        },LinearLayout.LayoutParams(-2,dp(20)).apply{rightMargin=dp(8)})
        if(caller!=null)identity.addView(label(target,14f,fgMuted).apply{
            gravity=Gravity.CENTER;includeFontPadding=false;maxLines=1;maxWidth=dp(280)
            ellipsize=android.text.TextUtils.TruncateAt.END
        },LinearLayout.LayoutParams(-2,dp(20)))
        content.addView(identity,LinearLayout.LayoutParams(-1,dp(26)))
        val callQualityView=label("Network: waiting",11f,fgMuted,true).apply{
            gravity=Gravity.CENTER
            contentDescription="SIP call quality"
        }
        content.addView(callQualityView,LinearLayout.LayoutParams(-1,dp(24)).apply{topMargin=dp(2)})
        inCallBalanceView=label(formatCallBalance(cachedSipBalanceAmount),11f,if(cachedSipBalanceAmount!=null)accent else fgMuted,true).apply{
            gravity=Gravity.CENTER;maxLines=2
            contentDescription="SIP balance and estimated remaining minutes"
            background=rounded(if(hasPhoto)0x33FFFFFF else softSurface,10);setPadding(dp(10),dp(3),dp(10),dp(3))
        }
        content.addView(inCallBalanceView,LinearLayout.LayoutParams(-2,dp(36)).apply{topMargin=dp(2)})
        val callAccount=getSharedPreferences("sip",MODE_PRIVATE).getString("user","").orEmpty().trim()
        if(callAccount.isNotBlank() && SmsApi.routeFor(callAccount)==SmsApi.Route.ANBERNET)refreshInCallBalance(callAccount)
        if(!hasPhoto){
            val photoFrame=FrameLayout(this).apply{
                background=rounded(if(darkMode)0xff242428.toInt() else 0xffe3e3e7.toInt(),60)
                elevation=dp(3).toFloat()
            }
            val callerImage=ImageView(this).apply{
                scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(accent,56))
                clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND
                loadContactPhoto(this,contactPhotoFor(target))
            }
            photoFrame.addView(callerImage,FrameLayout.LayoutParams(dp(104),dp(104),Gravity.CENTER).apply{setMargins(dp(4),dp(4),dp(4),dp(4))})
            content.addView(photoFrame,LinearLayout.LayoutParams(dp(112),dp(112)).apply{topMargin=dp(10)})
        }
        content.addView(Space(this),LinearLayout.LayoutParams(1,0,1f))
        // Samsung in_call_button: 65dp circular icon + 12sp label, 3 per row.
        val controlRefreshes=mutableListOf<()->Unit>()
        lateinit var refresh:()->Unit
        fun control(icon:Int,activeIcon:Int,title:String,active:()->Boolean,action:()->Unit,activeTint:Int=callActive):LinearLayout{
            val group=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER}
            val iv=ImageView(this).apply{
                scaleType=ImageView.ScaleType.CENTER_INSIDE
                val idleDisc=if(hasPhoto)0x33FFFFFF else callDisc
                setImageResource(icon);imageTintList=ColorStateList.valueOf(fg)
                setPadding(dp(3),dp(3),dp(3),dp(3));background=rounded(idleDisc,40)
                contentDescription=title;isClickable=true;isFocusable=true
                setOnClickListener{performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);press(this){action();refresh()}}
            }
            val lab=label(title,12f,fgMuted).apply{
                gravity=Gravity.CENTER;includeFontPadding=false;maxLines=1
            }
            group.addView(iv,LinearLayout.LayoutParams(dp(65),dp(65)))
            group.addView(lab,LinearLayout.LayoutParams(-1,dp(18)).apply{topMargin=dp(3)})
            controlRefreshes+={
                val on=active()
                val idleDisc=if(hasPhoto)0x33FFFFFF else callDisc
                iv.setImageResource(if(on)activeIcon else icon)
                iv.imageTintList=ColorStateList.valueOf(if(on)activeTint else fg)
                iv.background=rounded(if(on)callActiveBg else idleDisc,40)
                lab.setTextColor(if(on)activeTint else fgMuted)
            }
            return group
        }
        refresh={controlRefreshes.forEach{it()}}
        val qualityRefresh={callQualityView.text=LinphoneSipEngine.callQualitySummary()}
        controlRefreshes+=qualityRefresh
        sipControlRefresh=refresh
        LinphoneSipEngine.controlRefreshListener=refresh
        // Samsung groups the in-call controls on a lifted rounded card.
        val card=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL
            setPadding(dp(6),dp(10),dp(6),dp(10))
            // Over a photo the shelf is a translucent dark card; otherwise the
            // normal lifted surface colour is kept.
            background=rounded(if(hasPhoto)0x73000000 else if(darkMode)0xff141416.toInt() else Color.WHITE,28)
            elevation=dp(2).toFloat()
        }
        // Source layout uses two rows of three (during_call_six_button...).
        fun row(vararg views:LinearLayout)=LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;weightSum=3f
            views.forEach{addView(it,LinearLayout.LayoutParams(0,dp(88),1f))}
        }
        card.addView(row(
            control(R.drawable.ic_call_mute,R.drawable.ic_call_mute_on,"Mute",{LinphoneSipEngine.isMuted},{
                toast(if(LinphoneSipEngine.toggleMute())"Microphone muted" else "Microphone on")
            }),
            control(R.drawable.ic_call_keypad,R.drawable.ic_call_keypad,"Keypad",{false},{showDtmfInput()}),
            control(R.drawable.ic_call_speaker,R.drawable.ic_call_speaker_on,"Speaker",{LinphoneSipEngine.isSpeaker},{
                toast(if(LinphoneSipEngine.toggleSpeaker())"Speaker on" else if(LinphoneSipEngine.isBluetooth)"Bluetooth audio on" else "Earpiece on")
            })
        ),LinearLayout.LayoutParams(-1,dp(88)))
        card.addView(Space(this),LinearLayout.LayoutParams(1,dp(9)))
        card.addView(row(
            control(R.drawable.ic_call_hold,R.drawable.ic_call_unhold,"Hold",{LinphoneSipEngine.isHeld},{
                toast(if(LinphoneSipEngine.toggleHold())"Call on hold" else "Call resumed")
            }),
            control(R.drawable.ic_call_bluetooth,R.drawable.ic_call_bluetooth,"Bluetooth",{LinphoneSipEngine.isBluetooth},{
                toast(if(LinphoneSipEngine.toggleBluetoothRoute())"Bluetooth audio on" else "Bluetooth audio device unavailable")
            }),
            control(R.drawable.ic_call_record,R.drawable.ic_call_record_on,"Record",{LinphoneSipEngine.recordingActive},{
                 val on=LinphoneSipEngine.toggleRecording();sipControlRefresh?.invoke()
                toast(if(on)"Recording started" else if(LinphoneSipEngine.recordingError.isNotBlank())"Recording failed: ${LinphoneSipEngine.recordingError}" else "Recording stopped")
            },missedInk)
        ),LinearLayout.LayoutParams(-1,dp(88)))
        // 88 + 9 + 88 rows + 10dp top/bottom padding = 205dp of content.
        content.addView(card,LinearLayout.LayoutParams(-1,dp(206)).apply{leftMargin=dp(12);rightMargin=dp(12)})
        content.addView(Space(this),LinearLayout.LayoutParams(1,dp(14)))
        // A single prominent red hangup circle, as in Samsung's InCallUI.
        content.addView(ImageButton(this).apply{
            setImageResource(R.drawable.ic_call_end)
            imageTintList=ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(6),dp(6),dp(6),dp(6))
            contentDescription="End call"
            background=rounded(callEnd,40)
            elevation=dp(3).toFloat()
            setOnClickListener{callHaptic(it,false);navigationToken++;LinphoneSipEngine.hangup();renderedScreenKey="";leaveSipCallScreen();showMain()}
        },LinearLayout.LayoutParams(dp(64),dp(64)))
        content.addView(label("End call",11f,fgMuted).apply{gravity=Gravity.CENTER},LinearLayout.LayoutParams(-1,dp(20)).apply{topMargin=dp(2)})
        content.addView(Space(this),LinearLayout.LayoutParams(1,dp(navigationInsetPx()+dp(8))))
        setContentView(root);enter(root);refresh()
        proximityManager=getSystemService(SENSOR_SERVICE) as? SensorManager
        // The wake-up variant keeps delivering near/far transitions after the
        // screen turns off from the proximity wake lock.
        proximitySensor=proximityManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY,true)
            ?: proximityManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        proximityWakeLock=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,"Shtalk:Proximity")
        proximitySensor?.let{proximityManager?.registerListener(proximityListener,it,SensorManager.SENSOR_DELAY_NORMAL)}
        // A rotation / minimized-call return may arrive with the hand already
        // near the ear; apply the engine's last reading immediately.
        LinphoneSipEngine.reapplyProximityIfNeeded()
        bindCallStateListener()
        updateSipCallState(LinphoneSipEngine.callState,"Calling…")
        if(SmsApi.routeFor(callAccount)!=SmsApi.Route.ANBERNET) refreshBalanceForCall()
    }
    private fun refreshBalanceForCall(){
        val p=getSharedPreferences("sip",MODE_PRIVATE)
        val username=p.getString("user","").orEmpty()
        val password=SipSecretStore.read(this)
        if(username.isBlank()||password.isBlank())return
        fetchSipBalance(username,password)
    }
    private fun bindCallStateListener(){
        LinphoneSipEngine.callStateListener={state,message->runOnUiThread{updateSipCallState(state,message)}}
    }
    private fun updateSipCallState(state:Call.State,message:String){
        if(state!=lastHapticCallState){
            when(state){
                Call.State.OutgoingRinging,Call.State.OutgoingProgress ->
                    window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                Call.State.Connected,Call.State.StreamsRunning ->
                    window.decorView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                else -> Unit
            }
            lastHapticCallState=state
        }
        if(state==Call.State.End||state==Call.State.Error||state==Call.State.Released){
            callUiHandler.removeCallbacksAndMessages(null)
            SipCallNotificationService.stop(this)
            finishSipRecent(callTarget,LinphoneSipEngine.lastCallDurationSeconds)
            callStatusView?.text=if(state==Call.State.Error)"Call failed" else "Call ended"
            sipControlRefresh?.invoke()
            LinphoneSipEngine.callStateListener=null
            lastHapticCallState=null
            leaveSipCallScreen()
            // A finished call must not repopulate the dialpad on the next open.
            number=""
            recentsBodyCache=null;renderedScreenKey="";mainVisible=true
            val endToken=navigationToken
            Handler(Looper.getMainLooper()).postDelayed({
                // If the user navigated away in the meantime, do not yank them
                // back to Main 900 ms after the call ended.
                if(!isFinishing&&!isDestroyed&&endToken==navigationToken&&mainVisible){
                    showMain()
                    // Telephony can commit a call-log row slightly after the
                    // SIP state callback; retry once so it appears immediately.
                    if(tab=="Recents") Handler(Looper.getMainLooper()).postDelayed({
                        if(!isFinishing&&!isDestroyed&&mainVisible&&tab=="Recents"){
                            recentsBodyCache=null;renderedScreenKey="";showMain()
                        }
                    },1_200L)
                }
            },900L)
            return
        }
        val text=when(state){
            Call.State.OutgoingInit,Call.State.OutgoingProgress->"Calling…"
            Call.State.OutgoingRinging->"Ringing…"
            Call.State.Connected,Call.State.StreamsRunning->"Connected"
            Call.State.Paused,Call.State.PausedByRemote->"On hold"
            else->message.replace("Early Media","Ringing…",ignoreCase=true).ifBlank{"Connecting…"}
        }
        callStatusView?.text=text
        callStatusView?.setTextColor(if(state==Call.State.Connected||state==Call.State.StreamsRunning)accent else if(callScreenPhotoBackdrop)0xFFD3D3D8.toInt() else mutedInk)
        val startedAt=LinphoneSipEngine.callStartedAt
        sipControlRefresh?.invoke()
        if(startedAt>0){val seconds=(System.currentTimeMillis()-startedAt)/1000;callTimerView?.text=String.format(java.util.Locale.getDefault(),"%02d:%02d",seconds/60,seconds%60);callUiHandler.removeCallbacksAndMessages(null);callUiHandler.postDelayed({updateSipCallState(state,message)},1000)}
    }
    private fun showDtmfInput(){val field=EditText(this).apply{hint="DTMF digits";inputType=android.text.InputType.TYPE_CLASS_PHONE};android.app.AlertDialog.Builder(this).setTitle("Send keypad tones").setView(field).setPositiveButton("Send"){_,_->field.text.toString().forEach{LinphoneSipEngine.sendDtmf(it)}}.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}}
    override fun onSaveInstanceState(outState: Bundle) {
        // Do not persist the dialled digits: restoring them on task re-entry
        // made the previous number appear in the keypad automatically.
        outState.putString("state_tab", tab)
        outState.putString("state_query", queryText)
        outState.putBoolean("state_search_open", searchOpen)
        outState.putString("state_filter", callFilter)
        outState.putString("state_recents_page", recentsPage)
        outState.putBoolean("state_in_call", inSipCallScreen)
        outState.putString("state_call_target", callTarget)
        outState.putLong("state_sip_recent_ts", activeSipRecentTimestamp)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy(){
        balancePortalGeneration++
        balanceFetchGeneration++
        try{balancePortalWebView?.stopLoading();balancePortalWebView?.destroy()}catch(_:Exception){}
        balancePortalWebView=null
        try{balanceFetchWebView?.stopLoading();balanceFetchWebView?.destroy()}catch(_:Exception){}
        balanceFetchWebView=null
        if(clipboardListenerAttached){
            (getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)
                ?.removePrimaryClipChangedListener(clipboardListener)
            clipboardListenerAttached=false
        }
        try{toneGenerator?.release()}catch(_:Exception){}
        toneGenerator=null
        stopRecordingPlayback()
        recordingUndoTask?.let(recordingUndoHandler::removeCallbacks)
        recordingUndoTask=null
        pendingSearchRefresh?.let(searchHandler::removeCallbacks)
        pendingSearchRefresh=null
        appMenuPopup?.dismiss();appMenuPopup=null
        releaseProximity()
        // Keep the process-wide call-state listener for a minimized live call,
        // but never leave the UI-only refresh callback pointing at dead views.
        if(LinphoneSipEngine.controlRefreshListener===sipControlRefresh)
            LinphoneSipEngine.controlRefreshListener=null
        sipControlRefresh=null
        updateHandler.removeCallbacksAndMessages(null)
        dismissUpdateProgress()
        super.onDestroy()
    }
    // GitHub Releases is the primary update source. The published website
    // manifest stays as a fallback only when GitHub cannot be reached.
    private fun scheduleAutomaticUpdateCheck(delayMs:Long=2500L){
        updateHandler.postDelayed({
            if(isFinishing||isDestroyed)return@postDelayed
            if(welcomeOpen||inSipCallScreen||smsComposerOpen||balancePortalWebView!=null)return@postDelayed
            val prefs=getSharedPreferences("updates",MODE_PRIVATE)
            val now=System.currentTimeMillis()
            if(now-prefs.getLong("last_auto_check",0L)<6*60*60*1000L)return@postDelayed
            prefs.edit().putLong("last_auto_check",now).apply()
            checkForUpdates(true)
        },delayMs)
    }
    private fun checkForUpdates(automatic:Boolean=false){
        if(updateCheckInProgress)return
        updateCheckInProgress=true
        if(!automatic)toast("Checking GitHub for updates…")
        Thread{
            var found:ReleaseUpdate?=null
            var error:String?=null
            try{
                found=fetchLatestGitHubRelease()
            }catch(e:Exception){
                error=e.message?:"GitHub unreachable"
                try{found=fetchWebsiteRelease()}catch(e2:Exception){error="$error · fallback: ${e2.message?:"unavailable"}"}
            }
            val update=found
            runOnUiThread{
                updateCheckInProgress=false
                if(update==null){
                    if(!automatic)toast("Update check failed: $error")
                    return@runOnUiThread
                }
                if(isNewerThanInstalled(update))showUpdateDialog(update)
                else if(!automatic)toast("Up to date · v${update.versionName}")
            }
        }.start()
    }
    private fun fetchLatestGitHubRelease():ReleaseUpdate{
        val conn=URL(githubReleaseApi).openConnection() as HttpURLConnection
        conn.requestMethod="GET";conn.connectTimeout=15000;conn.readTimeout=20000
        conn.setRequestProperty("Accept","application/vnd.github+json")
        conn.setRequestProperty("User-Agent","ShTalk/${installedVersionName()}")
        val code=conn.responseCode
        val stream=if(code in 200..299)conn.inputStream else conn.errorStream
        val text=stream?.bufferedReader()?.use{it.readText()}.orEmpty()
        if(code !in 200..299)throw Exception("GitHub HTTP $code")
        val json=JSONObject(text)
        val tag=json.optString("tag_name").ifBlank{json.optString("name")}
        val body=json.optString("body")
        var apkUrl=""
        var sha256:String?=null
        val assets=json.optJSONArray("assets")
        if(assets!=null){
            var i=0
            while(i<assets.length()&&apkUrl.isBlank()){
                val asset=assets.optJSONObject(i)
                if(asset!=null){
                    val name=asset.optString("name")
                    if((name.startsWith("ShTalk",true)||name.equals("app-release.apk",true))&&name.endsWith(".apk",true)){
                        apkUrl=trustedApkUrl(asset.optString("browser_download_url"),true)
                        sha256=asset.optString("digest").removePrefix("sha256:").takeIf{it.length==64}
                    }
                }
                i++
            }
        }
        if(apkUrl.isBlank())throw Exception("No signed APK on GitHub release")
        val fromAsset=apkUrl.substringAfterLast('/').removePrefix("ShTalk-v").removeSuffix(".apk")
        val versionName=tag.removePrefix("v").ifBlank{fromAsset}
        val codeLine=body.lineSequence().firstOrNull{it.contains("Version code:",true)}
        val versionCode=codeLine?.substringAfter(":")?.filter(Char::isDigit)?.toIntOrNull()
        return ReleaseUpdate(versionName,versionCode,apkUrl,sha256,body,"GitHub")
    }
    private fun fetchWebsiteRelease():ReleaseUpdate{
        val conn=URL(defaultUpdateManifest).openConnection() as HttpURLConnection
        conn.requestMethod="GET";conn.connectTimeout=15000;conn.readTimeout=20000
        val code=conn.responseCode
        val stream=if(code in 200..299)conn.inputStream else conn.errorStream
        val text=stream?.bufferedReader()?.use{it.readText()}.orEmpty()
        if(code !in 200..299)throw Exception("Manifest HTTP $code")
        val json=JSONObject(text)
        val versionCode=json.optInt("versionCode",0).takeIf{it>0}
        return ReleaseUpdate(
            json.optString("versionName"),
            versionCode,
            trustedApkUrl(json.optString("apkUrl"),false),
            json.optString("sha256").takeIf{it.length==64},
            json.optString("releaseNotes"),
            "website"
        )
    }
    private fun trustedApkUrl(raw:String,github:Boolean):String{
        val uri=Uri.parse(raw)
        require(uri.scheme=="https"){"APK URL must be HTTPS"}
        val host=uri.host.orEmpty()
        val path=uri.path.orEmpty()
        val allowed=if(github)
            (host=="github.com"&&path.startsWith("/Sh-Abir/shtalk/releases/download/"))||
                host=="objects.githubusercontent.com"||host=="githubusercontent.com"||host=="release-assets.githubusercontent.com"
        else host=="amader-net.com"&&path.startsWith("/static/downloads/shtalk/")
        require(allowed){"APK host is not allowed"}
        return raw
    }
    private fun installedVersionCode():Int=try{
        val info=packageManager.getPackageInfo(packageName,0)
        if(Build.VERSION.SDK_INT>=28)info.longVersionCode.toInt() else info.versionCode
    }catch(_:Exception){57}
    private fun installedVersionName():String=try{
        packageManager.getPackageInfo(packageName,0).versionName?:"1.6.2"
    }catch(_:Exception){"1.6.2"}
    private fun versionTriplet(value:String):IntArray?{
        val parts=value.trim().removePrefix("v").split(".").mapNotNull{it.filter(Char::isDigit).toIntOrNull()}
        return if(parts.size>=3)intArrayOf(parts[0],parts[1],parts[2]) else null
    }
    private fun isNewerThanInstalled(update:ReleaseUpdate):Boolean{
        update.versionCode?.let{if(it>installedVersionCode())return true}
        val remote=versionTriplet(update.versionName)?:return false
        val local=versionTriplet(installedVersionName())?:return false
        return remote[0]>local[0]||
            (remote[0]==local[0]&&(remote[1]>local[1]||
                (remote[1]==local[1]&&remote[2]>local[2])))
    }
    private fun showUpdateDialog(update:ReleaseUpdate){
        val codeLine=update.versionCode?.let{" (code $it)"}.orEmpty()
        val notes=update.notes.lineSequence()
            .filter{it.isNotBlank()&&!it.startsWith("Upload ")}
            .take(7).joinToString("\n").take(420)
        android.app.AlertDialog.Builder(this)
            .setTitle("Update available · v${update.versionName}")
            .setMessage("ShTalk ${update.versionName}$codeLine is ready on ${update.source}.\n\n${
                notes.ifBlank{"New improvements are available."}
            }")
            .setPositiveButton("Download & install"){_,_->downloadAndInstallUpdate(update)}
            .setNeutralButton("Release page"){_,_->openReleasePage()}
            .setNegativeButton("Later",null)
            .show().also{styleHistoryDialog(it)}
    }
    private fun openReleasePage(){
        val intent=Intent(Intent.ACTION_VIEW,Uri.parse(githubReleasePage))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try{startActivity(intent)}catch(_:Exception){toast("Could not open browser")}
    }
    private fun dismissUpdateProgress(){
        try{updateProgressDialog?.dismiss()}catch(_:Exception){}
        updateProgressDialog=null
    }
    private fun downloadAndInstallUpdate(update:ReleaseUpdate){
        if(updateDownloadInProgress)return
        updateDownloadInProgress=true
        runOnUiThread{
            dismissUpdateProgress()
            updateProgressDialog=android.app.ProgressDialog(this).apply{
                setTitle("Updating ShTalk")
                setMessage("Downloading v${update.versionName}…")
                setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
                max=100;setCancelable(false);show()
            }
        }
        Thread{
            var installed=false
            try{
                val apk=File(cacheDir,"ShTalk-update-${update.versionName}.apk")
                if(apk.exists())apk.delete()
                val conn=URL(update.apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout=15000;conn.readTimeout=30000;conn.instanceFollowRedirects=false
                var currentConn=conn
                var redirects=0
                var code=currentConn.responseCode
                while(code in 300..399 && redirects<5){
                    val loc=currentConn.getHeaderField("Location")?:break
                    currentConn.disconnect()
                    val nextUrl=trustedApkUrl(loc,update.source=="GitHub")
                    currentConn=URL(nextUrl).openConnection() as HttpURLConnection
                    currentConn.connectTimeout=15000;currentConn.readTimeout=30000;currentConn.instanceFollowRedirects=false
                    code=currentConn.responseCode
                    redirects++
                }
                if(code !in 200..299)throw Exception("Download HTTP $code")
                val total=currentConn.contentLengthLong
                runOnUiThread{updateProgressDialog?.isIndeterminate=total<=0}
                val digest=MessageDigest.getInstance("SHA-256")
                var downloaded=0L
                var lastPercent=-5
                currentConn.inputStream.use{input->
                    FileOutputStream(apk).use{out->
                        val buffer=ByteArray(64*1024)
                        while(true){
                            val read=input.read(buffer)
                            if(read<0)break
                            out.write(buffer,0,read)
                            digest.update(buffer,0,read)
                            downloaded+=read
                            if(total>0){
                                val percent=(downloaded*100/total).toInt()
                                if(percent>=lastPercent+5){
                                    lastPercent=percent
                                    val safe=percent.coerceAtMost(100)
                                    runOnUiThread{updateProgressDialog?.progress=safe}
                                }
                            }
                        }
                    }
                }
                val actual=digest.digest().joinToString(""){b->"%02x".format(b)}
                if(update.sha256!=null&&!actual.equals(update.sha256,true)){
                    apk.delete()
                    throw Exception("APK checksum mismatch")
                }
                installed=true
                runOnUiThread{
                    dismissUpdateProgress()
                    updateDownloadInProgress=false
                    installApk(apk)
                }
            }catch(e:Exception){
                runOnUiThread{
                    dismissUpdateProgress()
                    updateDownloadInProgress=false
                    if(!installed)toast("Update failed: ${e.message?:"unknown error"}")
                }
            }
        }.start()
    }
    private fun installApk(apk:File){
        try{
            val uri=FileProvider.getUriForFile(this,"$packageName.fileprovider",apk)
            val intent=Intent(Intent.ACTION_INSTALL_PACKAGE).apply{
                data=uri
                flags=Intent.FLAG_GRANT_READ_URI_PERMISSION
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE,true)
                putExtra(Intent.EXTRA_RETURN_RESULT,true)
            }
            if(intent.resolveActivity(packageManager)!=null)startActivity(intent)
            else{
                val viewer=Intent(Intent.ACTION_VIEW).apply{
                    data=uri
                    type="application/vnd.android.package-archive"
                    flags=Intent.FLAG_GRANT_READ_URI_PERMISSION
                }
                startActivity(viewer)
            }
        }catch(e:Exception){toast("Could not open installer: ${e.message?:"unknown error"}")}
    }
    private fun showSipSetup() {
        navigationToken++
        balanceFetchGeneration++
        if(inSipCallScreen) leaveSipCallScreen()
        mainVisible=false;contactDetailOpen=false
        hideDialKeyboard()
        val p=getSharedPreferences("sip",MODE_PRIVATE)
        val draft=settingsDraft

        fun tint(color:Int,alpha:Int)=Color.argb(alpha,Color.red(color),Color.green(color),Color.blue(color))

        fun settingField(hintText:String,value:String,input:Int=android.text.InputType.TYPE_CLASS_TEXT)=EditText(this@MainActivity).apply{
            hint=hintText;setText(value);inputType=input;setTextColor(ink);setHintTextColor(mutedInk)
            setSingleLine(true);setPadding(dp(16),0,dp(16),0);minimumHeight=dp(52)
            val bg=rounded(if(ultimateTheme)tint(surface,18) else surface,16);bg.setStroke(dp(1),if(ultimateTheme)tint(accent,70) else divider);background=bg
        }
        fun maskedField(hintText:String,value:String)=settingField(hintText,value,
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD).apply{
            transformationMethod=android.text.method.PasswordTransformationMethod.getInstance()
            setSelection(text?.length?:0);contentDescription=hintText
        }
        fun fieldLabel(text:String)=label(text,12f,mutedInk,true).apply{
            gravity=Gravity.START;setPadding(dp(2),0,0,dp(6))
        }
        fun settingsSpinner(items:List<String>,selected:Int,onSelected:(Int)->Unit):Spinner {
            var ready=false
            return Spinner(this@MainActivity).apply {
                adapter=object:ArrayAdapter<String>(this@MainActivity,android.R.layout.simple_list_item_1,items){
                    override fun getView(position:Int,convertView:View?,parent:android.view.ViewGroup):View =
                        (convertView as? TextView ?: TextView(context).apply{textSize=sp(14f);setPadding(dp(12),dp(8),dp(12),dp(8))}).apply{
                            text=items[position];setTextColor(ink)
                        }
                    override fun getDropDownView(position:Int,convertView:View?,parent:android.view.ViewGroup):View =
                        (convertView as? TextView ?: TextView(context).apply{textSize=sp(14f);setPadding(dp(12),dp(9),dp(12),dp(9))}).apply{
                            text=items[position];setTextColor(ink);setBackgroundColor(surface)
                        }
                }
                background=rounded(surface,14)
                setSelection(selected.coerceAtLeast(0).coerceAtMost(items.lastIndex))
                onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
                    override fun onNothingSelected(parent:AdapterView<*>?){}
                    override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long){
                        if(!ready){ready=true;return}
                        onSelected(position)
                    }
                }
                post{ready=true}
            }
        }
        fun buttonRow(vararg buttons:TextView)=LinearLayout(this@MainActivity).apply{
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            buttons.forEachIndexed{index,btn->
                addView(btn,LinearLayout.LayoutParams(0,dp(50),1f).apply{if(index>0)leftMargin=dp(8)})
            }
        }
        fun labelledSpinner(title:String,spinner:Spinner)=LinearLayout(this@MainActivity).apply{
            orientation=LinearLayout.VERTICAL
            addView(fieldLabel(title))
            addView(spinner,LinearLayout.LayoutParams(-1,dp(48)))
        }
        fun settingsCard(title:String,subtitle:String,badge:String?=null,content:LinearLayout.()->Unit):LinearLayout {
            val card=LinearLayout(this@MainActivity).apply{
                orientation=LinearLayout.VERTICAL
                val bg=rounded(if(ultimateTheme)tint(surface,10) else surface,22);bg.setStroke(dp(1),if(ultimateTheme)tint(accent,45) else divider);background=bg
                elevation=dp(if(ultimateTheme)4 else 2).toFloat();setPadding(dp(18),dp(16),dp(18),dp(16))
            }
            val head=LinearLayout(this@MainActivity).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
            head.addView(View(this@MainActivity).apply{background=rounded(accent,4)},LinearLayout.LayoutParams(dp(5),dp(32)))
            val heading=LinearLayout(this@MainActivity).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.START}
            heading.addView(label(title,17f,ink,true).apply{gravity=Gravity.START})
            heading.addView(label(subtitle,12f,mutedInk).apply{gravity=Gravity.START;setPadding(0,dp(3),0,0)})
            head.addView(heading,LinearLayout.LayoutParams(0,-2,1f).apply{leftMargin=dp(12)})
            if(!badge.isNullOrBlank())head.addView(label(badge,10f,accent,true).apply{
                background=rounded(tint(accent,26),10);setPadding(dp(9),dp(4),dp(9),dp(4))
            },LinearLayout.LayoutParams(-2,-2).apply{leftMargin=dp(8)})
            card.addView(head,LinearLayout.LayoutParams(-1,-2))
            val body=LinearLayout(this@MainActivity).apply{orientation=LinearLayout.VERTICAL;setPadding(0,dp(14),0,0)}
            body.content()
            card.addView(body,LinearLayout.LayoutParams(-1,-2))
            return card
        }

        val root=LinearLayout(this@MainActivity).apply{
            orientation=LinearLayout.VERTICAL
             setPadding(dp(14),statusInsetPx()+dp(12),dp(14),navigationInsetPx()+dp(18))
             setBackgroundColor(if(ultimateTheme)tint(page,10) else page)
        }
         fun addCard(card:LinearLayout){root.addView(card,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(12)})}
        fun leaveSettings(){
            hideDialKeyboard();mainVisible=true;renderedScreenKey="";recentsBodyCache=null;settingsDraft=null
            if(tab!="Recents")tab="Keypad"
            showMain()
        }

        // Hero: a soft tinted surface keeps the design lively without fighting
        // the theme, and the back control is always reachable at the top.
        val hero=LinearLayout(this@MainActivity).apply{
            orientation=LinearLayout.VERTICAL
             background=roundedGradient(if(ultimateTheme)intArrayOf(tint(accent,42),tint(blue,28)) else intArrayOf(tint(blue,30),tint(accent,20)),26)
             elevation=dp(if(ultimateTheme)5 else 3).toFloat();setPadding(dp(20),dp(18),dp(16),dp(18))
        }
        val heroTop=LinearLayout(this@MainActivity).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        heroTop.addView(label("Settings",23f,ink,true).apply{
            gravity=Gravity.START;typeface=brandTypeface
        },LinearLayout.LayoutParams(0,-2,1f))
        heroTop.addView(button("‹",Color.TRANSPARENT,ink){leaveSettings()},LinearLayout.LayoutParams(dp(44),dp(44)))
        hero.addView(heroTop,LinearLayout.LayoutParams(-1,-2))
         hero.addView(label("Calls  ·  messages  ·  appearance",12f,mutedInk).apply{
            gravity=Gravity.START;setPadding(dp(2),dp(2),0,dp(12))
        })
        sipStatusView=label(
            "${LinphoneSipEngine.status}${if(LinphoneSipEngine.lastError.isNotBlank())" · ${LinphoneSipEngine.lastError}" else ""}",
            12f,accent,true).apply{
            gravity=Gravity.START;background=rounded(tint(accent,22),12)
            setPadding(dp(11),dp(7),dp(11),dp(7));contentDescription="SIP status"
        }
        hero.addView(sipStatusView,LinearLayout.LayoutParams(-2,-2))
        root.addView(hero,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(14)})
        bindSipStatus()

        val user=settingField("Username",draft?.first?:p.getString("user","").orEmpty())
        val domain=settingField("SIP server / domain",draft?.second?:p.getString("domain","").orEmpty())
        val pass=maskedField("Password",draft?.third?:SipSecretStore.read(this@MainActivity)).apply{contentDescription="SIP password"}
        val smsApiKey=maskedField("09644 API key",SipSecretStore.readSmsApiKey(this@MainActivity))
        val smsSecretKey=maskedField("09644 secret key",SipSecretStore.readSmsSecret(this@MainActivity))
        val transports=listOf("AUTO","UDP","TCP","TLS")
        val transport=settingsSpinner(transports,p.getString("transport","UDP").let{transports.indexOf(it).coerceAtLeast(0)}) {}

        addCard(settingsCard("SIP account","Provider login used for every SIP call","CALLS"){
            addView(fieldLabel("Username"))
            addView(user,LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(10)})
            addView(fieldLabel("SIP server / domain"))
            addView(domain,LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(10)})
            addView(fieldLabel("Password"))
            addView(pass,LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(10)})
            addView(fieldLabel("Transport"))
            addView(transport,LinearLayout.LayoutParams(-1,dp(48)).apply{bottomMargin=dp(14)})
             addView(button("Save account",blue){
                p.edit().putString("user",user.text.toString()).putString("domain",domain.text.toString())
                    .putString("transport",transport.selectedItem.toString()).apply()
                val passwordSaved=SipSecretStore.write(this@MainActivity,pass.text.toString())
                val smsSaved=SipSecretStore.writeSmsCredentials(this@MainActivity,
                    smsApiKey.text.toString().trim(),smsSecretKey.text.toString().trim())
                settingsDraft=null
                // Reached from the in-call menu: never unregister a live call.
                if(!LinphoneSipEngine.hasLiveCall()) {
                    LinphoneSipEngine.disconnectAfterCall()
                    sipStatusView?.text="Idle / not registered"
                }
                if(!passwordSaved||!smsSaved)
                    toast("SIP details saved, but secure storage failed. Re-open Settings and save again.")
                else
                    toast("SIP account saved. ShTalk connects only during a SIP call — incoming calls can be forwarded.")
             },LinearLayout.LayoutParams(-1,dp(52)))
             addView(button("Test SIP server latency",softSurface,ink){
                 testSipServerLatency(domain.text.toString())
             },LinearLayout.LayoutParams(-1,dp(50)))
         })

        addCard(settingsCard("Provider balance","Read from your SIP provider panel","LIVE"){
            sipBalanceStatusView=label("Checking provider balance…",17f,accent,true).apply{
                gravity=Gravity.START;background=rounded(tint(accent,18),16)
                setPadding(dp(13),dp(11),dp(13),dp(11));contentDescription="SIP account balance"
            }
            addView(sipBalanceStatusView,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
            addView(label("Uses the saved SIP login. SMS balance is shown in the message composer.",12f,mutedInk).apply{
                gravity=Gravity.START;setPadding(dp(2),0,0,dp(10))
            })
            addView(button("Refresh balance",softSurface,ink){
                fetchSipBalance(user.text.toString(),pass.text.toString())
            },LinearLayout.LayoutParams(-1,dp(50)))
        })

        addCard(settingsCard("SMS gateways","Keys for the 09644 text API","SMS"){
            addView(fieldLabel("09644 API key"))
            addView(smsApiKey,LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(10)})
            addView(fieldLabel("09644 secret key"))
            addView(smsSecretKey,LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(8)})
            addView(label("Saved only on this device and hidden afterwards. The 09639 gateway uses your SIP login.",12f,mutedInk).apply{
                gravity=Gravity.START;setPadding(dp(2),0,0,dp(10))
            })
            addView(button("Save SMS keys",softSurface,ink){
                val ok=SipSecretStore.writeSmsCredentials(this@MainActivity,
                    smsApiKey.text.toString().trim(),smsSecretKey.text.toString().trim())
                toast(if(ok)"SMS keys saved" else "Could not save SMS keys")
            },LinearLayout.LayoutParams(-1,dp(48)))
        })

        val themeValues=listOf("one_system","one_light","one_dark","ultimate_system","ultimate_light","ultimate_dark")
        val themeTitles=listOf("One UI · System","One UI · Light","One UI · Dark","Ultimate · System","Ultimate · Light","Ultimate · Dark")
        val themePrefs=getSharedPreferences("ui",MODE_PRIVATE)
        val themeSpinner=settingsSpinner(themeTitles,themeValues.indexOf(themePrefs.getString("theme","system"))){position->
            if(themePrefs.getString("theme","system")!=themeValues[position]){
                settingsDraft=Triple(user.text.toString(),domain.text.toString(),pass.text.toString())
                themePrefs.edit().putString("theme",themeValues[position]).apply()
                recentsBodyCache=null;contactsBodyCache=null;renderedScreenKey=""
                showSipSetup()
            }
        }
        val feedbackPrefs=getSharedPreferences("dialer_feedback",MODE_PRIVATE)
        fun systemSettingEnabled(name:String)=try{android.provider.Settings.System.getInt(contentResolver,name,1)!=0}catch(_:Exception){true}
        fun addFeedbackToggle(target:LinearLayout,title:String,prefKey:String,systemKey:String){
            val row=LinearLayout(this@MainActivity).apply{
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                val bg=rounded(surface,14);bg.setStroke(dp(1),divider);background=bg
                setPadding(dp(12),0,dp(10),0)
            }
            row.addView(label(title,13f,ink).apply{gravity=Gravity.START},LinearLayout.LayoutParams(0,dp(50),1f))
            row.addView(Switch(this@MainActivity).apply{
                contentDescription=title
                isChecked=feedbackPrefs.getBoolean(prefKey,systemSettingEnabled(systemKey))
                setOnCheckedChangeListener{_,checked->feedbackPrefs.edit().putBoolean(prefKey,checked).apply()}
            },LinearLayout.LayoutParams(-2,dp(46)))
            target.addView(row,LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(8)})
        }

        addCard(settingsCard("Appearance","Theme and keypad feel","UI"){
            addView(fieldLabel("Theme"))
            addView(themeSpinner,LinearLayout.LayoutParams(-1,dp(48)).apply{bottomMargin=dp(12)})
            addView(label("Keypad feedback",13f,ink,true).apply{gravity=Gravity.START;setPadding(dp(2),0,0,dp(6))})
            addFeedbackToggle(this,"Keypad tone","keypad_tone",android.provider.Settings.System.DTMF_TONE_WHEN_DIALING)
            addFeedbackToggle(this,"Haptic feedback","keypad_haptic",android.provider.Settings.System.HAPTIC_FEEDBACK_ENABLED)
            addFeedbackToggle(this,"One-hand mode","one_hand",android.provider.Settings.System.HAPTIC_FEEDBACK_ENABLED)
        })

        addCard(settingsCard("Contacts","Choose which account supplies Contacts","CONTACTS"){
            val row=LinearLayout(this@MainActivity).apply{
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                background=rounded(surface,14);setPadding(dp(12),0,dp(10),0)
            }
            row.addView(LinearLayout(this@MainActivity).apply{
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL
                addView(label("Google account contacts",13f,ink).apply{gravity=Gravity.START})
                addView(label("Show contacts synced from Google only",11f,mutedInk).apply{gravity=Gravity.START})
            },LinearLayout.LayoutParams(0,dp(58),1f))
            row.addView(Switch(this@MainActivity).apply{
                contentDescription="Google account contacts"
                isChecked=googleContactsOnly()
                setOnCheckedChangeListener{_,checked->
                    getSharedPreferences("contact_filters",MODE_PRIVATE).edit().putBoolean("google_only",checked).apply()
                    contactsSnapshot=null;contactsDirectoryLoaded=false;contactNameCache.clear()
                    contactsBodyCache=null;renderedScreenKey=""
                }
            },LinearLayout.LayoutParams(-2,dp(52)))
            addView(row,LinearLayout.LayoutParams(-1,dp(58)))
        })

        val gesturePrefs=getSharedPreferences("dialer_gestures",MODE_PRIVATE)
        val swipeLabels=listOf("SIP call","SIM call","No action")
        val swipeCodes=listOf("SIP","SIM","NONE")
        val rightSwipe=settingsSpinner(swipeLabels,swipeCodes.indexOf(gesturePrefs.getString("right_action","SIP"))){
            gesturePrefs.edit().putString("right_action",swipeCodes[it]).apply()
        }
        val leftSwipe=settingsSpinner(swipeLabels,swipeCodes.indexOf(gesturePrefs.getString("left_action","SIM"))){
            gesturePrefs.edit().putString("left_action",swipeCodes[it]).apply()
        }
        val swipeRow=LinearLayout(this@MainActivity).apply{orientation=LinearLayout.HORIZONTAL}
        swipeRow.addView(labelledSpinner("Right swipe",rightSwipe),LinearLayout.LayoutParams(0,-2,1f).apply{rightMargin=dp(5)})
        swipeRow.addView(labelledSpinner("Left swipe",leftSwipe),LinearLayout.LayoutParams(0,-2,1f).apply{leftMargin=dp(5)})
        addCard(settingsCard("Swipe actions","Choose what each edge gesture does","GESTURES"){
            addView(swipeRow)
        })

        val simAccounts=availableSimAccounts()
        val simChoices=listOf("Ask every time" to "ask")+simAccounts.map{it.second to phoneAccountKey(it.first)}
        val selectedSim=getSharedPreferences("sim_calls",MODE_PRIVATE).getString("default_account","ask")
        val simSpinner=settingsSpinner(simChoices.map{it.first},simChoices.indexOfFirst{it.second==selectedSim}){position->
            getSharedPreferences("sim_calls",MODE_PRIVATE).edit().putString("default_account",simChoices[position].second).apply()
        }
        addCard(settingsCard("SIM calls","Default line for SIM calls","SIM"){
            val askRow=LinearLayout(this@MainActivity).apply{
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                val bg=rounded(surface,14);bg.setStroke(dp(1),divider);background=bg
                setPadding(dp(12),0,dp(10),0)
            }
            val askText=LinearLayout(this@MainActivity).apply{
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL
            }
            askText.addView(label("Ask before calling",13f,ink).apply{gravity=Gravity.START},LinearLayout.LayoutParams(-2,-2))
            askText.addView(label("Off: every Call button dials directly over SIP",11f,mutedInk).apply{gravity=Gravity.START},LinearLayout.LayoutParams(-2,-2))
            askRow.addView(askText,LinearLayout.LayoutParams(0,dp(50),1f))
            askRow.addView(Switch(this@MainActivity).apply{
                contentDescription="Ask before calling"
                isChecked=getSharedPreferences("sim_calls",MODE_PRIVATE).getBoolean("ask_before_call",true)
                setOnCheckedChangeListener{_,checked->
                    getSharedPreferences("sim_calls",MODE_PRIVATE).edit().putBoolean("ask_before_call",checked).apply()
                }
            },LinearLayout.LayoutParams(-2,dp(46)))
            addView(askRow,LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(12)})
            addView(fieldLabel("Default SIM"))
            addView(simSpinner,LinearLayout.LayoutParams(-1,dp(48)))
            if(simAccounts.isEmpty())addView(label("No SIM accounts detected. Android will choose the line.",12f,mutedInk).apply{
                gravity=Gravity.START;setPadding(dp(2),dp(8),0,0)
            })
        })

        val longPressZeroInput=settingField("Service number (any length)",
            getSharedPreferences("dialer",MODE_PRIVATE).getString("long_press_zero","").orEmpty(),
            android.text.InputType.TYPE_CLASS_PHONE)
        addCard(settingsCard("Quick controls","Shortcuts, storage and maintenance","MORE"){
            addView(fieldLabel("Hold 0 to call this SIP number"))
            val speedRow=LinearLayout(this@MainActivity).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
            speedRow.addView(longPressZeroInput,LinearLayout.LayoutParams(0,dp(50),1f))
            speedRow.addView(button("Save",blue){
                val target=longPressZeroInput.text.toString().trim()
                getSharedPreferences("dialer",MODE_PRIVATE).edit().putString("long_press_zero",target).apply()
                toast(if(target.isBlank())"Long-press 0 speed dial cleared" else "Long-press 0 SIP number saved")
            },LinearLayout.LayoutParams(dp(86),dp(50)).apply{leftMargin=dp(8)})
            addView(speedRow,LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(14)})

            addView(label("Recording storage",13f,ink,true).apply{gravity=Gravity.START;setPadding(dp(2),0,0,dp(5))})
            addView(label(recordingFolderDescription(),12f,mutedInk).apply{
                gravity=Gravity.START;setPadding(dp(2),0,0,dp(9));contentDescription="Recording save folder"
            })
            addView(buttonRow(
                button("Choose folder",softSurface,ink){
                    settingsDraft=Triple(user.text.toString(),domain.text.toString(),pass.text.toString())
                    chooseRecordingFolder()
                },
                button("App storage",softSurface,ink){
                    settingsDraft=Triple(user.text.toString(),domain.text.toString(),pass.text.toString())
                    getSharedPreferences("recording_settings",MODE_PRIVATE).edit().remove("tree_uri").apply()
                    showSipSetup()
                }
            ),LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(14)})

            addView(label("Maintenance",13f,ink,true).apply{gravity=Gravity.START;setPadding(dp(2),0,0,dp(6))})
            addView(buttonRow(
                button("Retry exports",softSurface,ink){retryRecordingExports()},
                button("Permissions",softSurface,ink){openAppSettings()}
            ),LinearLayout.LayoutParams(-1,dp(50)).apply{bottomMargin=dp(8)})
            addView(button("Open recordings",softSurface,ink){
                try{startActivity(Intent(Intent.ACTION_VIEW,MediaStore.Audio.Media.EXTERNAL_CONTENT_URI).setType("audio/*"))}
                catch(_:Exception){toast("No audio player available")}
            },LinearLayout.LayoutParams(-1,dp(50)))
            addView(button("Check default dialer compatibility",softSurface,ink){
                val roleManager=if(Build.VERSION.SDK_INT>=29)getSystemService(android.app.role.RoleManager::class.java) else null
                val isDefault=roleManager?.isRoleHeld(android.app.role.RoleManager.ROLE_DIALER)==true
                val handler=packageManager.resolveActivity(Intent(Intent.ACTION_DIAL),PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName.orEmpty()
                val current=if(handler.isBlank())"No dialer handler found" else "Current dialer: $handler"
                val state=if(isDefault)"ShTalk is default dialer" else "ShTalk is not default dialer"
                android.app.AlertDialog.Builder(this@MainActivity).setTitle("Dialer compatibility")
                    .setMessage("$state\n$current\n\nCall links and ACTION_DIAL compatibility are available.")
                    .setPositiveButton("Open default apps"){_,_->
                        try{startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))}catch(_:Exception){openAppSettings()}
                    }.setNegativeButton("Close",null).show().also{styleHistoryDialog(it)}
            },LinearLayout.LayoutParams(-1,dp(50)))
            addView(button("Export settings backup",softSurface,ink){
                exportSettingsBackup()
            },LinearLayout.LayoutParams(-1,dp(50)))
            addView(button("View crash log",softSurface,ink){
                val report=CrashLogStore.read(this@MainActivity)
                val view=TextView(this@MainActivity).apply{setTextColor(ink);setPadding(dp(16),dp(12),dp(16),dp(12));text=report}
                android.app.AlertDialog.Builder(this@MainActivity).setTitle("Crash log").setView(ScrollView(this@MainActivity).apply{addView(view)})
                    .setNeutralButton("Share"){_,_->CrashLogStore.share(this@MainActivity)}
                    .setNegativeButton("Close",null).show().also{styleHistoryDialog(it)}
            },LinearLayout.LayoutParams(-1,dp(50)))
        })

        root.addView(label("Made with Care By Sh Abir Banik",12f,mutedInk,true).apply{
            gravity=Gravity.CENTER;setPadding(0,dp(6),0,dp(4));typeface=brandTypeface
        })
        root.addView(button("Back to dialer",Color.TRANSPARENT,ink){leaveSettings()},LinearLayout.LayoutParams(-1,dp(48)))

        val settingsScroll=ScrollView(this@MainActivity).apply{isFillViewport=true;setBackgroundColor(page);addView(root,android.view.ViewGroup.LayoutParams(-1,-2))}
        setContentView(settingsScroll);enter(settingsScroll,-1f)
        // Avoid hidden WebView/network login on every settings open; it can
        // hang indefinitely when the device is offline.
        settingsScroll.post{setSipBalanceText("Balance lookup available when online")}
    }
    private fun testSipServerLatency(rawDomain:String){
        val host=rawDomain.trim().removePrefix("sip:").removePrefix("sips:").substringBefore(';').substringBefore(':')
        if(host.isBlank()){toast("Enter SIP server first");return}
        toast("Testing SIP server…")
        Thread{
            val started=System.nanoTime()
            val result=try{
                java.net.Socket().use{socket->socket.connect(java.net.InetSocketAddress(host,5060),3000)}
                "${(System.nanoTime()-started)/1_000_000} ms (UDP/TCP SIP port reachable)"
            }catch(_:Exception){
                try{
                    java.net.Socket().use{socket->socket.connect(java.net.InetSocketAddress(host,5061),3000)}
                    "${(System.nanoTime()-started)/1_000_000} ms (TLS SIP port reachable)"
                }catch(_:Exception){"Server unreachable"}
            }
            runOnUiThread{android.app.AlertDialog.Builder(this).setTitle("SIP server latency").setMessage("$host\n$result").setPositiveButton("Close",null).show().also{styleHistoryDialog(it)}}
        }.start()
    }
    private fun setSipBalanceText(text:String,amount:String?=null){
        // Cache a clean number; the provider panel sometimes returns "BDT 12.50".
        val clean=amount?.let{amountValue(it)?.let{money(it)}}
        if(clean!=null)cachedSipBalanceAmount=clean
        sipBalanceStatusView?.text=clean?.let{"Balance: $it ৳"}?:text
        inCallBalanceView?.text=clean?.let{formatCallBalance(it)}?:formatCallBalance(cachedSipBalanceAmount)
    }

    /** The call screen needs the call wallet amount even when Settings was
     *  never opened. Reuse the provider balance API and show call-only text;
     *  no SMS estimate or SMS chip is rendered here. */
    private fun refreshInCallBalance(account:String){
        val route=SmsApi.routeFor(account) ?: return
        val password=SipSecretStore.read(this)
        if(route==SmsApi.Route.ANBERNET&&password.isBlank())return
        val view=inCallBalanceView ?: return
        val token=++inCallBalanceRequestToken
        val p=getSharedPreferences("sip",MODE_PRIVATE)
        val opts=mapOf(
            "sms_token" to p.getString("sms_token","").orEmpty(),
            "sms_senderid" to p.getString("sms_senderid","").orEmpty(),
            "sms_api_key" to SipSecretStore.readSmsApiKey(this),
            "sms_secret" to SipSecretStore.readSmsSecret(this)
        )
        Thread{
            val result=try{SmsApi.fetchBalance(account,password,opts)}
                catch(t:Throwable){SmsApi.Result(false,t.localizedMessage?.take(200)?:"Network error")}
            runOnUiThread{
                if(token!=inCallBalanceRequestToken||!inSipCallScreen||inCallBalanceView!==view)return@runOnUiThread
                if(!result.ok)return@runOnUiThread
                val amount=amountValue(result.message) ?: return@runOnUiThread
                val clean=money(amount)
                cachedSipBalanceAmount=clean
                view.text=formatCallBalance(clean)
                view.setTextColor(accent)
            }
        }.start()
    }

    private fun balancePortalUrlFor(username:String):String?=when{
        username.trim().startsWith("09644")->"https://sip.italk.com.bd:2020/OTTSSO/"
        username.trim().startsWith("09639")->"https://icctalk.com:2020/OTTSSO/"
        else->null
    }
    private fun fetchSipBalance(username:String,password:String){
        if(username.isBlank()||password.isBlank()){
            setSipBalanceText("Save SIP username and password first")
            return
        }
        val panelUrl=balancePortalUrlFor(username)
        if(panelUrl==null){
            setSipBalanceText("Balance panel supports SIP usernames starting with 09639 or 09644")
            return
        }
        val panelHost=runCatching{Uri.parse(panelUrl).host.orEmpty()}.getOrDefault("")
        val generation=++balanceFetchGeneration
        val content=findViewById<android.view.ViewGroup>(android.R.id.content)
        try{
            balanceFetchWebView?.let{old->(old.parent as? android.view.ViewGroup)?.removeView(old);old.stopLoading();old.destroy()}
        }catch(_:Exception){}
        setSipBalanceText("Signing in to provider panel…")
        var submittedCredentials=false
        val web=android.webkit.WebView(this).apply{
            alpha=0f;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable=false;isFocusableInTouchMode=false
            settings.apply{
                javaScriptEnabled=true;domStorageEnabled=true
                allowFileAccess=false;allowContentAccess=false
                mixedContentMode=android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSavePassword(false)
                if(android.os.Build.VERSION.SDK_INT>=26)setSafeBrowsingEnabled(true)
            }
        }
        balanceFetchWebView=web
        content.addView(web,android.view.ViewGroup.LayoutParams(1,1))
        android.webkit.CookieManager.getInstance().setAcceptCookie(true)
        val inspectScript="""
            (function(){
              var form=document.getElementById('protectedForm');
              var user=document.getElementById('username'),pass=document.getElementById('password');
              if(form&&user&&pass)return 'LOGIN_FORM';
              if(/one.time password|verification code|\botp\b|captcha/i.test(document.body.innerText||''))return 'CHALLENGE';
              var exact=(document.body.innerText||'').match(/your\s+balance\s+is\s*:?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*BDT/i);
              if(exact)return 'BALANCE:'+exact[1];
              var els=Array.from(document.querySelectorAll('body *')).filter(function(e){
                return e.children.length===0 && /balance|available credit|credit balance/i.test((e.innerText||e.textContent||'').trim());
              });
              var re=/(?:BDT|Tk\.?|Taka|৳)?\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?/i;
              for(var i=0;i<els.length;i++){
                var e=els[i], nodes=[e,e.parentElement,e.parentElement&&e.parentElement.parentElement,e.parentElement&&e.parentElement.nextElementSibling];
                for(var j=0;j<nodes.length;j++){
                  var n=nodes[j];if(!n)continue;
                  var t=(n.innerText||n.textContent||'').replace(/\s+/g,' ').trim();
                  if(t.length>180||!/balance|available credit|credit balance/i.test(t))continue;
                  var m=t.match(re);if(m)return 'BALANCE:'+m[0].trim();
                }
              }
              return 'NOT_FOUND';
            })()
        """.trimIndent()
        val fillScript="""
            (function(){
              var f=document.getElementById('protectedForm');
              var u=document.getElementById('username'),p=document.getElementById('password');
              if(!f||!u||!p)return false;
              u.value=${org.json.JSONObject.quote(username)};
              p.value=${org.json.JSONObject.quote(password)};
              var r=document.getElementById('rememberMe');if(r)r.checked=false;
              f.submit();return true;
            })()
        """.trimIndent()
        fun finish(){
            if(generation!=balanceFetchGeneration||balanceFetchWebView!==web)return
            try{(web.parent as? android.view.ViewGroup)?.removeView(web);web.stopLoading();web.destroy()}catch(_:Exception){}
            balanceFetchWebView=null
        }
        web.webViewClient=object:android.webkit.WebViewClient(){
            private fun trusted(uri:Uri)=uri.scheme.equals("https",true)&&uri.host.equals(panelHost,true)
            override fun shouldOverrideUrlLoading(view:android.webkit.WebView?,request:android.webkit.WebResourceRequest?):Boolean{
                if(generation!=balanceFetchGeneration||balanceFetchWebView!==web)return true
                val uri=request?.url?:return true
                return !trusted(uri)
            }
            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view:android.webkit.WebView?,url:String?):Boolean{
                if(generation!=balanceFetchGeneration||balanceFetchWebView!==web)return true
                val uri=runCatching{Uri.parse(url)}.getOrNull()?:return true
                return !trusted(uri)
            }
            override fun onPageFinished(view:android.webkit.WebView?,url:String?){
                super.onPageFinished(view,url)
                if(generation!=balanceFetchGeneration||balanceFetchWebView!==web||view!==web)return
                val uri=runCatching{Uri.parse(url)}.getOrNull()
                if(uri==null||!trusted(uri)){
                    setSipBalanceText("Provider panel redirected to an unsupported page")
                    finish();return
                }
                view?.evaluateJavascript(inspectScript){raw->
                    if(generation!=balanceFetchGeneration||balanceFetchWebView!==web)
                        return@evaluateJavascript
                    val result=try{org.json.JSONTokener(raw).nextValue() as? String?}catch(_:Exception){null}.orEmpty()
                    when{
                        result=="LOGIN_FORM"&&!submittedCredentials->{
                            submittedCredentials=true
                            setSipBalanceText("Signing in…")
                            view?.evaluateJavascript(fillScript){submitted->
                                if(generation==balanceFetchGeneration&&balanceFetchWebView===web&&submitted!="true")
                                    setSipBalanceText("Could not submit SIP login")
                            }
                        }
                        result=="LOGIN_FORM"->{
                            setSipBalanceText("Panel needs OTP/CAPTCHA or rejected the saved SIP login")
                            finish()
                        }
                        result=="CHALLENGE"->{
                            setSipBalanceText("Provider requires OTP/CAPTCHA; balance cannot be read automatically yet")
                            finish()
                        }
                        result.startsWith("BALANCE:")->{
                            val amount=result.removePrefix("BALANCE:").take(48)
                            setSipBalanceText("Balance: $amount",amount)
                            finish()
                        }
                        else->{
                            setSipBalanceText("Logged in, but balance was not found on the panel")
                            finish()
                        }
                    }
                }
            }
            override fun onReceivedSslError(view:android.webkit.WebView?,handler:android.webkit.SslErrorHandler?,error:android.net.http.SslError?){
                handler?.cancel()
                if(generation!=balanceFetchGeneration||balanceFetchWebView!==web)return
                setSipBalanceText("Provider panel SSL check failed")
                finish()
            }
            override fun onReceivedError(view:android.webkit.WebView?,request:android.webkit.WebResourceRequest?,error:android.webkit.WebResourceError?){
                if(request?.isForMainFrame==true&&generation==balanceFetchGeneration&&balanceFetchWebView===web){
                    setSipBalanceText("Could not load provider balance panel")
                    finish()
                }
            }
        }
        web.loadUrl(panelUrl)
    }

    private fun openSipBalancePortal(username:String,password:String){
        if(username.isBlank()||password.isBlank()){
            toast("Save the SIP username and password in Settings first");return
        }
        val panelUrl=balancePortalUrlFor(username)
        if(panelUrl==null){
            toast("Provider panel supports SIP usernames starting with 09639 or 09644");return
        }
        val panelHost=runCatching{Uri.parse(panelUrl).host.orEmpty()}.getOrDefault("")
        balanceLoginAttempted=false
        mainVisible=false;contactDetailOpen=false
        val portalGeneration=++balancePortalGeneration
        val root=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL;setBackgroundColor(page)
            setPadding(dp(14),statusInsetPx()+dp(8),dp(14),navigationInsetPx())
        }
        val header=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        header.addView(button("‹",Color.TRANSPARENT,ink){closeBalancePortal()}.apply{
            contentDescription="Back to Settings";textSize=sp(30f)
        },LinearLayout.LayoutParams(dp(48),dp(48)))
        header.addView(label("SIP balance panel",19f,ink,true),LinearLayout.LayoutParams(0,-2,1f))
        root.addView(header,LinearLayout.LayoutParams(-1,dp(52)))
        root.addView(label("Saved SIP credentials are sent only to $panelHost over HTTPS. Enter any OTP/CAPTCHA on the panel.",12f,mutedInk)
            .apply{setPadding(dp(8),dp(4),dp(8),dp(8))})

        val web=android.webkit.WebView(this)
        balancePortalWebView=web
        web.settings.apply{
            javaScriptEnabled=true
            domStorageEnabled=true
            allowFileAccess=false
            allowContentAccess=false
            mixedContentMode=android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSavePassword(false)
            if(android.os.Build.VERSION.SDK_INT>=26)setSafeBrowsingEnabled(true)
        }
        android.webkit.CookieManager.getInstance().setAcceptCookie(true)
        web.webViewClient=object:android.webkit.WebViewClient(){
            private fun trusted(uri:Uri)=uri.scheme.equals("https",true)&&uri.host.equals(panelHost,true)
            override fun shouldOverrideUrlLoading(view:android.webkit.WebView?,request:android.webkit.WebResourceRequest?):Boolean{
                val uri=request?.url?:return true
                if(trusted(uri))return false
                if(uri.scheme.equals("https",true))try{startActivity(Intent(Intent.ACTION_VIEW,uri))}catch(_:Exception){}
                return true
            }
            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view:android.webkit.WebView?,url:String?):Boolean{
                val uri=runCatching{Uri.parse(url)}.getOrNull()?:return true
                if(trusted(uri))return false
                if(uri.scheme.equals("https",true))try{startActivity(Intent(Intent.ACTION_VIEW,uri))}catch(_:Exception){}
                return true
            }
            override fun onPageFinished(view:android.webkit.WebView?,url:String?){
                super.onPageFinished(view,url)
                if(portalGeneration!=balancePortalGeneration||balancePortalWebView!==web||view!==web)return
                val uri=runCatching{Uri.parse(url)}.getOrNull()?:return
                if(!trusted(uri)||balanceLoginAttempted)return
                val userJson=org.json.JSONObject.quote(username)
                val passJson=org.json.JSONObject.quote(password)
                val script="""(function(){var f=document.getElementById('protectedForm'),u=document.getElementById('username'),p=document.getElementById('password');if(!f||!u||!p)return false;u.value=$userJson;p.value=$passJson;var r=document.getElementById('rememberMe');if(r)r.checked=false;f.submit();return true;})()"""
                view?.evaluateJavascript(script){result->
                    if(portalGeneration==balancePortalGeneration&&balancePortalWebView===web&&result=="true")
                        balanceLoginAttempted=true
                }
            }
            override fun onReceivedSslError(view:android.webkit.WebView?,handler:android.webkit.SslErrorHandler?,error:android.net.http.SslError?){
                handler?.cancel()
                if(portalGeneration!=balancePortalGeneration||balancePortalWebView!==web)return
                toast("Provider panel SSL certificate check failed")
            }
        }
        web.loadUrl(panelUrl)
        root.addView(web,LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root);enter(root,1f)
    }

    private var balanceLoginAttempted=false
    private fun closeBalancePortal(){
        balancePortalGeneration++
        val web=balancePortalWebView
        balancePortalWebView=null
        try{web?.stopLoading();web?.loadUrl("about:blank");web?.destroy()}catch(_:Exception){}
        showSipSetup()
    }
    private fun showRecents(){ renderedScreenKey="";tab="Recents"; showMain() }
    private fun bindSipStatus(){
        LinphoneSipEngine.statusListener={state,error->runOnUiThread{
            sipStatusView?.text="$state${if(error.isNotBlank())" · $error" else ""}"
            mainSipStatusView?.text="●  SIP  $state${if(error.isNotBlank())" · $error" else ""}"
            val color=if(state=="Registered / Online")accent else if(state=="Failed")missedInk else mutedInk
            sipStatusView?.setTextColor(color);mainSipStatusView?.setTextColor(color)
        }}
    }
    /** Non-blocking name lookup for list rows. The bulk directory is filled on
     *  a background thread, so building Recents never touches the provider on
     *  the UI thread. */
    private fun quickContactName(phone:String):String?{
        if(phone.isBlank())return null
        contactNameCache[phone]?.let{return it}
        val key=digitsOnly(phone).takeLast(10)
        if(key.length<6)return null
        contactsDirectory[key]?.let{contactNameCache[phone]=it;return it}
        return null
    }
    private fun ensureContactsDirectory(){
        if(contactsDirectoryLoaded||contactsDirectoryLoading)return
        if(checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED)return
        contactsDirectoryLoading=true
        Thread{
            val map=HashMap<String,String>()
            try{
                contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,ContactsContract.CommonDataKinds.Phone.NUMBER),
                    null,null,null)?.use{c->
                    while(c.moveToNext()){
                        val name=c.getString(0)?.takeIf{it.isNotBlank()} ?: continue
                        val key=digitsOnly(c.getString(1).orEmpty()).takeLast(10)
                        if(key.length>=7&&!map.containsKey(key))map[key]=name
                    }
                }
            }catch(_:Exception){}
            runOnUiThread{contactsDirectory=map;contactsDirectoryLoaded=true;contactsDirectoryLoading=false}
        }.start()
    }
    private fun contactNameFor(phone:String):String?{
        if(phone.isBlank())return null
        if(contactNameCache.containsKey(phone))return contactNameCache[phone]
        quickContactName(phone)?.let{return it}
        if(checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED)return null
        val name=try{val uri=ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon().appendPath(Uri.encode(phone)).build();contentResolver.query(uri,arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),null,null,null)?.use{if(it.moveToFirst())it.getString(0)else null}}catch(_:Exception){null}
        contactNameCache[phone]=name
        return name
    }
    private fun contactPhotoFor(phone:String):Uri?{
        if(phone.isBlank()||checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED)return null
        if(contactPhotoCache.containsKey(phone))return contactPhotoCache[phone]
        val photo=try{val uri=ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon().appendPath(Uri.encode(phone)).build();contentResolver.query(uri,arrayOf(ContactsContract.PhoneLookup.PHOTO_URI,ContactsContract.Contacts.PHOTO_THUMBNAIL_URI),null,null,null)?.use{if(it.moveToFirst()){val raw=it.getString(0)?.takeIf{v->v.isNotBlank()}?:it.getString(1);raw?.let(Uri::parse)}else null}}catch(_:Exception){null}
        contactPhotoCache[phone]=photo
        return photo
    }
    /** Decodes contact photos with the EXIF orientation applied. setImageURI()
     * ignores rotation metadata, which made Samsung contact photos appear
     * sideways. */
    private fun loadContactPhoto(view:ImageView,uri:Uri?){
        if(uri==null)return
        if(Build.VERSION.SDK_INT>=28){
            try{
                val source=android.graphics.ImageDecoder.createSource(contentResolver,uri)
                view.setImageBitmap(android.graphics.ImageDecoder.decodeBitmap(source))
                return
            }catch(_:Exception){}
        }
        try{view.setImageURI(uri)}catch(_:Exception){}
    }
    /** Full-bleed caller photo without decoding a multi-megapixel bitmap: the
     *  source is downsampled to the screen width before it is drawn. */
    private fun loadContactPhotoScaled(view:ImageView,uri:Uri?,targetWidth:Int){
        decodeContactPhotoScaled(uri,targetWidth)?.let{view.setImageBitmap(it);return}
        try{view.setImageURI(uri)}catch(_:Exception){}
    }
    /** Shared, bounded decode used by the caller-photo foreground and blur
     *  layers. Keeping one bitmap avoids a second decode during call setup. */
    private fun decodeContactPhotoScaled(uri:Uri?,targetWidth:Int):android.graphics.Bitmap?{
        if(uri==null)return null
        val width=targetWidth.coerceAtLeast(dp(360))
        if(Build.VERSION.SDK_INT>=28){
            try{
                val source=android.graphics.ImageDecoder.createSource(contentResolver,uri)
                return android.graphics.ImageDecoder.decodeBitmap(source){decoder,info,_->
                    val size=info.size
                    if(size.width>width&&size.width>0){
                        val height=(size.height.toLong()*width/size.width).toInt().coerceAtLeast(1)
                        decoder.setTargetSize(width,height)
                    }
                    decoder.allocator=android.graphics.ImageDecoder.ALLOCATOR_HARDWARE
                }
            }catch(_:Exception){}
        }
        return try{
            contentResolver.openInputStream(uri)?.use{android.graphics.BitmapFactory.decodeStream(it)}
        }catch(_:Exception){null}
    }
    private fun clearContactCaches(){contactNameCache.clear();contactPhotoCache.clear();contactsSnapshot=null}
    private fun formatDuration(seconds:Int):String=String.format(java.util.Locale.getDefault(),"%02d:%02d",seconds/60,seconds%60)
    /** Samsung voice-mail style play/pause glyphs instead of text symbols. */
    private fun setRecordingIcon(button:TextView,playing:Boolean){
        button.setCompoundDrawablesWithIntrinsicBounds(
            if(playing)R.drawable.phone_logs_expand_ic_vvm_pause else R.drawable.phone_logs_expand_ic_vvm_play,0,0,0)
        button.compoundDrawableTintList=ColorStateList.valueOf(accent)
        button.text=""
        button.contentDescription=if(playing)"Pause recording" else "Play recording"
    }
    /** Stop playback before leaving the recordings page so audio never keeps
     *  playing behind the call log. Safe to call when nothing is playing. */
    private fun stopRecordingPlayback(){
        recordingProgressTask?.let{recordingProgressHandler.removeCallbacks(it)}
        recordingProgressTask=null
        recordingPlayButton?.let{setRecordingIcon(it,false)}
        recordingSeekBar?.progress=0
        try{recordingPlayer?.release()}catch(_:Exception){}
        recordingPlayer=null;playingRecording=null;recordingPlayButton=null;recordingSeekBar=null;recordingSeeking=false
    }
    private fun toggleRecording(file:java.io.File,button:TextView,timeline:SeekBar){
        try{
            if(playingRecording==file&&recordingPlayer!=null){
                if(recordingPlayer?.isPlaying==true){
                    recordingPlayer?.pause();setRecordingIcon(button,false)
                    recordingProgressTask?.let{recordingProgressHandler.removeCallbacks(it)}
                    recordingProgressTask=null
                }else{
                    recordingPlayer?.start();setRecordingIcon(button,true);scheduleRecordingProgress()
                }
                return
            }
            recordingPlayer?.release();recordingPlayer=null;recordingPlayButton?.let{setRecordingIcon(it,false)}
            recordingProgressTask?.let{recordingProgressHandler.removeCallbacks(it)}
            recordingSeekBar?.progress=0
            val player=MediaPlayer()
            player.setDataSource(file.absolutePath)
            player.setOnCompletionListener{
                recordingSeeking=false
                recordingPlayButton?.let{setRecordingIcon(it,false)};recordingSeekBar?.progress=0
                playingRecording=null;recordingPlayer=null;recordingSeekBar=null;recordingProgressTask=null;it.release()
            }
            player.prepare();player.start()
            recordingPlayer=player;playingRecording=file;recordingPlayButton=button;recordingSeekBar=timeline
            timeline.max=player.duration.coerceAtLeast(1);timeline.progress=player.currentPosition.coerceAtLeast(0)
            setRecordingIcon(button,true);scheduleRecordingProgress()
        }catch(e:Exception){recordingPlayer?.release();recordingPlayer=null;playingRecording=null;toast("Could not play recording: ${e.localizedMessage}")}
    }
    private fun scheduleRecordingProgress(){
        recordingProgressTask?.let{recordingProgressHandler.removeCallbacks(it)}
        val task=object:Runnable{
            override fun run(){
                val player=recordingPlayer ?: return
                val timeline=recordingSeekBar ?: return
                if(playingRecording==null)return
                try{
                    timeline.max=player.duration.coerceAtLeast(1)
                    // Never overwrite the thumb while the user is dragging it.
                    if(!recordingSeeking)timeline.progress=player.currentPosition.coerceIn(0,timeline.max)
                    if(player.isPlaying)recordingProgressHandler.postDelayed(this,250L)
                }catch(_:Exception){}
            }
        }
        recordingProgressTask=task
        recordingProgressHandler.post(task)
    }
    /**
     * Samsung's call-log selection bottom bar: the same floated pill as the tab
     * bar, but holding two icon+label actions — "Copy phone number" and a red
     * "Delete" — instead of the Keypad/Recents/Contacts tabs.
     */
    private fun buildCallLogBottomBar():LinearLayout{
        val bar=LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER
            setPadding(dp(8),dp(4),dp(8),dp(4))
            background=if(darkMode)roundedGradient(intArrayOf(0xff212626.toInt(),0xff252527.toInt(),0xff252527.toInt(),0xff232325.toInt()),26) else roundedGradient(intArrayOf(0xfff7f7f9.toInt(),0xfff6f6f8.toInt(),0xfff6f6f8.toInt(),0xfff5f5f7.toInt()),26)
            elevation=dp(2).toFloat()
        }
        val hasSelection=selectedCallLogs.isNotEmpty()
        fun action(icon:Int,tint:Int,text:String,click:()->Unit):LinearLayout{
            val item=LinearLayout(this).apply{
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER
                isClickable=hasSelection;isFocusable=hasSelection
                contentDescription=text;alpha=if(hasSelection)1f else 0.4f
                setOnClickListener{if(hasSelection)press(this){click()}}
            }
            item.addView(ImageView(this).apply{
                setImageResource(icon);imageTintList=ColorStateList.valueOf(tint)
                scaleType=ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },LinearLayout.LayoutParams(dp(24),dp(24)))
            item.addView(label(text,11f,tint).apply{
                includeFontPadding=false;gravity=Gravity.CENTER;maxLines=1
                ellipsize=android.text.TextUtils.TruncateAt.END
            },LinearLayout.LayoutParams(-2,dp(16)))
            return item
        }
        bar.addView(action(R.drawable.phone_logs_detail_bottom_bar_copy,ink,"Copy phone number"){copySelectedCallNumbers()},LinearLayout.LayoutParams(0,dp(48),1f))
        bar.addView(action(R.drawable.phone_logs_detail_bottom_bar_delete,0xffd93e36.toInt(),"Delete"){confirmDeleteSelectedCallLogs()},LinearLayout.LayoutParams(0,dp(48),1f))
        return bar
    }
    /** Copies the numbers of all selected call-log rows, like Samsung's action. */
    private fun copySelectedCallNumbers(){
        val numbers=selectedCallLogs.values.map{it.first}.filter{it.isNotBlank()}.distinct()
        if(numbers.isEmpty())return
        val clipboard=getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Phone number",numbers.joinToString("\n")))
        toast(if(numbers.size==1)"Phone number copied" else "${numbers.size} phone numbers copied")
    }
    private fun exitCallLogSelectMode(){
        callLogSelectMode=false;selectedCallLogs.clear();callLogVisibleEntries.clear()
        expandedRecentKey=null;recentsBodyCache=null;renderedScreenKey="";showMain()
    }
    private fun confirmDeleteSelectedCallLogs(){
        if(selectedCallLogs.isEmpty())return
        // Samsung grants READ_CALL_LOG by default but WRITE_CALL_LOG only after
        // an explicit request. Without it the provider silently rejects every
        // delete, so ask for it before showing the confirmation dialog.
        if(checkSelfPermission(Manifest.permission.WRITE_CALL_LOG)!=PackageManager.PERMISSION_GRANTED){
            pendingDeleteConfirm=true
            requestPermissions(arrayOf(Manifest.permission.WRITE_CALL_LOG),17)
            return
        }
        pendingDeleteConfirm=false
        val n=selectedCallLogs.size
        android.app.AlertDialog.Builder(this)
            .setTitle("Delete $n items?")
            .setMessage("Delete $n items from your call history?")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Delete"){_,_->deleteSelectedCallLogs()}
            .show().also{styleHistoryDialog(it)}
    }
    private fun deleteSelectedCallLogs(){
        val targets=selectedCallLogs.values.toList()
        var simDeleted=0
        var sipDeleted=0
        // A displayed row collapses every SIM and SIP call from a number on
        // one day, so delete all matching SIM and SIP rows for that day.
        try{
            targets.forEach{(number,date,_)->
                val cal=java.util.Calendar.getInstance().apply{timeInMillis=date;set(java.util.Calendar.HOUR_OF_DAY,0);set(java.util.Calendar.MINUTE,0);set(java.util.Calendar.SECOND,0);set(java.util.Calendar.MILLISECOND,0)}
                val start=cal.timeInMillis
                cal.add(java.util.Calendar.DAY_OF_YEAR,1);val end=cal.timeInMillis
                val ids=mutableListOf<String>()
                contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls._ID,CallLog.Calls.NUMBER,CallLog.Calls.DATE),"${CallLog.Calls.DATE}>=? AND ${CallLog.Calls.DATE}<?",arrayOf(start.toString(),end.toString()),null)?.use{c->
                    while(c.moveToNext()){
                        val raw=c.getString(1).orEmpty()
                        if((normalizeSipTarget(raw)?:raw)==number)ids.add(c.getString(0))
                    }
                }
                ids.forEach{id->simDeleted+=contentResolver.delete(CallLog.Calls.CONTENT_URI,"${CallLog.Calls._ID}=?",arrayOf(id))}
            }
        }catch(_:Exception){toast("Could not delete some call history entries")}
        val prefs=getSharedPreferences("sip_recents",MODE_PRIVATE)
        val calls=prefs.getStringSet("calls",emptySet())?.toMutableSet()?:mutableSetOf()
        val dayFmt=java.text.SimpleDateFormat("yyyyMMdd",java.util.Locale.getDefault())
        val targetDays=targets.map{it.first to dayFmt.format(java.util.Date(it.second))}.toSet()
        val removed=calls.filter{r->val p=r.split('|');val num=normalizeSipTarget(p.firstOrNull().orEmpty())?:p.firstOrNull().orEmpty();val t=p.getOrNull(1)?.toLongOrNull()?:0L;targetDays.contains(num to dayFmt.format(java.util.Date(t)))}
        if(removed.isNotEmpty()){
            removed.forEach{calls.remove(it)}
            sipDeleted=removed.size
            prefs.edit().putStringSet("calls",calls).apply()
        }
        exitCallLogSelectMode()
        toast("Deleted ${simDeleted+sipDeleted} ${if(simDeleted+sipDeleted==1)"item" else "items"}")
    }

    private fun showRecentsContent(){
        // The selection header and bottom action bar are drawn by showMain so
        // they sit exactly where Samsung puts them; the body is just the list.
        if(recentsPage=="Call Logs"&&callLogSelectMode){
            renderSamsungCallLogs(body)
            return
        }
        val sectionTabs=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        sectionTabs.setOnTouchListener { view,event ->
            if(event.action==android.view.MotionEvent.ACTION_UP){
                val next=if(event.x>=view.width/2f) "Call Recordings" else "Call Logs"
                if(recentsPage!=next){if(next=="Call Logs")stopRecordingPlayback();recentsPage=next;recentsBodyCache=null;renderedScreenKey="";showMain()}
            }
            true
        }
        listOf("Call Logs","Call Recordings").forEach { name ->
            val selected=name==recentsPage
            sectionTabs.addView(label(name,12f,if(selected)blue else mutedInk,selected).apply{
                gravity=Gravity.CENTER;isClickable=true;background=if(selected)rounded(sourceBlue,2) else rounded(if(darkMode)0xff18181b.toInt() else Color.WHITE,2)
                setOnClickListener{if(recentsPage!=name){if(name=="Call Logs")stopRecordingPlayback();recentsPage=name;recentsBodyCache=null;renderedScreenKey="";showMain()}}
            },LinearLayout.LayoutParams(0,dp(48),1f))
        }
        // Samsung's recordings sub-page is reached from the overflow menu and
        // returns through its own toolbar back arrow, so no second tab strip
        // dilutes the call-log geometry.
        // repairHistoryRows() patched the old flat-row layout. Samsung cards
        // now contain per-entry wrappers, so that patch would squeeze the last
        // wrapper to 72dp; the renderer already sets the correct geometry.
        if(recentsPage=="Call Logs"){renderSamsungCallLogs(body);return}
        if(recentsPage=="Call Recordings"){
            startRecordingImportIfNeeded()
            val folders=listOf(java.io.File(getExternalFilesDir(null),"CallRecordings"),java.io.File(filesDir,"CallRecordings")).distinctBy{it.absolutePath}
            val importedFolder=java.io.File(cacheDir,"recording-folder-imports")
            val imported=importedFolder.listFiles()?.filter{it.isFile&&it.extension.lowercase() in listOf("wav","m4a","mp3","3gp")}.orEmpty()
            val recordings=(imported+folders.flatMap{it.listFiles()?.filter{f->f.isFile&&f.extension.lowercase() in listOf("wav","m4a","mp3","3gp")}.orEmpty()})
                .distinctBy{"${it.name}_${it.length()}"}.sortedByDescending{it.lastModified()}
            val totalBytes=recordings.sumOf{it.length()}
            val sizeText=when{
                totalBytes>=1024L*1024L->String.format(java.util.Locale.getDefault(),"%.1f MB",totalBytes/(1024f*1024f))
                totalBytes>=1024L->"${totalBytes/1024L} KB"
                else->"$totalBytes B"
            }
            val summary=LinearLayout(this).apply{
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                setPadding(dp(16),dp(12),dp(16),dp(12))
                background=rounded(if(darkMode)0xff1d1d20.toInt() else Color.WHITE,22)
                elevation=dp(1).toFloat()
            }
            summary.addView(ImageView(this).apply{
                setImageResource(R.drawable.ic_call_record)
                setColorFilter(accent);scaleType=ImageView.ScaleType.CENTER_INSIDE
                background=rounded(if(darkMode)0xff263b31.toInt() else 0xffe6f5ec.toInt(),40)
                setPadding(dp(12),dp(12),dp(12),dp(12))
            },LinearLayout.LayoutParams(dp(48),dp(48)).apply{rightMargin=dp(12)})
            val summaryText=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL}
            summaryText.addView(label("Call recordings",17f,ink,true).apply{gravity=Gravity.START})
            summaryText.addView(label("${recordings.size} saved  ·  $sizeText",12f,mutedInk).apply{gravity=Gravity.START})
            summary.addView(summaryText,LinearLayout.LayoutParams(0,-2,1f))
            val countBadge=label(recordings.size.toString(),13f,Color.WHITE,true).apply{
                gravity=Gravity.CENTER;background=rounded(accent,30);minWidth=dp(32);minHeight=dp(32)
            }
            summary.addView(countBadge)
            body.addView(summary,LinearLayout.LayoutParams(-1,-2).apply{setMargins(dp(10),dp(12),dp(10),dp(6))})
            val recordingCards=ArrayList<View>()
            val recordingSearch=EditText(this).apply{
                hint="Search recordings";isSingleLine=true;setText(recordingSearchQuery)
                setTextColor(ink);setHintTextColor(mutedInk);textSize=sp(14f)
                setPadding(dp(14),0,dp(14),0);background=rounded(surface,16)
                addTextChangedListener(object:android.text.TextWatcher{
                    override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
                    override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){
                        recordingSearchQuery=s?.toString().orEmpty()
                        recordingCards.forEach{card->
                            val haystack=card.tag?.toString().orEmpty()
                            card.visibility=if(haystack.contains(recordingSearchQuery,true))View.VISIBLE else View.GONE
                        }
                    }
                    override fun afterTextChanged(s:android.text.Editable?){}
                })
            }
            body.addView(recordingSearch,LinearLayout.LayoutParams(-1,dp(48)).apply{setMargins(dp(10),dp(6),dp(10),dp(8))})
            if(recordings.isEmpty()){
                val empty=LinearLayout(this).apply{
                    orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER
                    setPadding(dp(24),dp(30),dp(24),dp(30))
                    background=rounded(if(darkMode)0xff1d1d20.toInt() else Color.WHITE,24)
                }
                empty.addView(ImageView(this).apply{
                    setImageResource(R.drawable.ic_call_record);setColorFilter(mutedInk)
                    scaleType=ImageView.ScaleType.CENTER_INSIDE
                },LinearLayout.LayoutParams(dp(52),dp(52)))
                empty.addView(label("No recordings yet",17f,ink,true).apply{gravity=Gravity.CENTER;setPadding(0,dp(12),0,dp(4))})
                empty.addView(label("Your saved call recordings will appear here.",13f,mutedInk).apply{gravity=Gravity.CENTER})
                body.addView(empty,LinearLayout.LayoutParams(-1,-2).apply{setMargins(dp(10),dp(18),dp(10),dp(12))})
            }
            var recordingGroup=""
            recordings.forEach{file->
                val recorded=java.util.Date(file.lastModified())
                val midnight=java.util.Calendar.getInstance().apply{set(java.util.Calendar.HOUR_OF_DAY,0);set(java.util.Calendar.MINUTE,0);set(java.util.Calendar.SECOND,0);set(java.util.Calendar.MILLISECOND,0)}
                val yesterday=java.util.Calendar.getInstance().apply{add(java.util.Calendar.DAY_OF_YEAR,-1);set(java.util.Calendar.HOUR_OF_DAY,0);set(java.util.Calendar.MINUTE,0);set(java.util.Calendar.SECOND,0);set(java.util.Calendar.MILLISECOND,0)}
                val dateGroup=when{recorded.time>=midnight.timeInMillis->"Today";recorded.time>=yesterday.timeInMillis->"Yesterday";else->java.text.DateFormat.getDateInstance(java.text.DateFormat.LONG).format(recorded)}
                if(dateGroup!=recordingGroup){recordingGroup=dateGroup;body.addView(label(dateGroup,13f,ink,true).apply{gravity=Gravity.START;setPadding(dp(28),dp(13),0,dp(5))},LinearLayout.LayoutParams(-1,dp(37)))}
                val targetPart=file.nameWithoutExtension.removePrefix("SIP_").substringBeforeLast("_").takeIf{it!=file.nameWithoutExtension.removePrefix("SIP_")}.orEmpty()
                val numberPart=normalizeSipTarget(targetPart)?:targetPart
                val callerName=contactNameFor(numberPart)?:numberPart.ifBlank{"SIP call"}
                val duration=try{val metadata=MediaMetadataRetriever();metadata.setDataSource(file.absolutePath);(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.div(1000)?.toInt()?:0).also{metadata.release()}}catch(_:Exception){0}
                val sizeText=when{file.length()>=1024L*1024L->String.format(java.util.Locale.getDefault(),"%.1f MB",file.length()/(1024f*1024f));file.length()>=1024L->"${file.length()/1024L} KB";else->"${file.length()} B"}
                 val item=LinearLayout(this).apply{
                     orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                     setPadding(dp(18),dp(10),dp(18),dp(10))
                     background=rounded(if(darkMode)0xff1d1d20.toInt() else Color.WHITE,22)
                     elevation=dp(1).toFloat()
                     tag="$callerName $numberPart ${file.name}"
                 }
                val recordingPhoto=contactPhotoFor(numberPart)
                val recordingAvatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(softSurface,40));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND;loadContactPhoto(this,recordingPhoto)}
                if(recordingAvatar.drawable==null)item.addView(label(callerName.trim().firstOrNull()?.uppercase() ?: "?",14f,accent,true).apply{background=rounded(softSurface,40)},LinearLayout.LayoutParams(dp(36),dp(36))) else item.addView(recordingAvatar,LinearLayout.LayoutParams(dp(36),dp(36)))
                val info=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(14),0,dp(4),0)}
                info.addView(label(callerName,17f,ink,false).apply{gravity=Gravity.START;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
                info.addView(label("$numberPart  ·  ${formatDuration(duration)}  ·  $sizeText",13f,mutedInk).apply{gravity=Gravity.START})
                val timeline=SeekBar(this).apply{
                    max=(duration*1000).coerceAtLeast(1);progress=0;isClickable=true;isFocusable=true
                    minimumHeight=dp(24);setPadding(dp(5),0,dp(5),0)
                    // A real background/progress layer and visible thumb keep
                    // the timeline readable and make its seek target touchable.
                    progressDrawable=android.graphics.drawable.LayerDrawable(arrayOf(
                        rounded(if(darkMode)0xff50535a.toInt() else 0xffc7c9ce.toInt(),3),
                        android.graphics.drawable.ClipDrawable(
                            rounded(accent,3),Gravity.START,android.graphics.drawable.ClipDrawable.HORIZONTAL
                        )
                    )).apply{
                        setId(0,android.R.id.background)
                        setId(1,android.R.id.progress)
                        setLayerInset(1,0,0,0,0)
                    }
                    thumb=GradientDrawable().apply{shape=GradientDrawable.OVAL;setColor(accent);setSize(dp(12),dp(12))}
                    contentDescription="Recording timeline for $callerName"
                    setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
                        override fun onProgressChanged(seekBar:SeekBar?,progress:Int,fromUser:Boolean){
                            // The thumb itself already shows the drag target.
                            // Committing the seek on every move stuttered and
                            // fought the 250ms playback-position updater.
                        }
                        override fun onStartTrackingTouch(seekBar:SeekBar?){
                            recordingSeeking=true
                            recordingProgressTask?.let{recordingProgressHandler.removeCallbacks(it)}
                        }
                        override fun onStopTrackingTouch(seekBar:SeekBar?){
                            recordingSeeking=false
                            if(seekBar!=null && playingRecording==file)try{recordingPlayer?.seekTo(seekBar.progress)}catch(_:Exception){}
                            if(recordingPlayer?.isPlaying==true)scheduleRecordingProgress()
                        }
                    })
                }
                info.addView(timeline,LinearLayout.LayoutParams(-1,dp(26)))
                item.addView(info,LinearLayout.LayoutParams(0,dp(78),1f))
                val right=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;minimumWidth=dp(56)}
                right.addView(label(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(recorded),13f,mutedInk))
                lateinit var playButton:TextView
                playButton=button("",Color.TRANSPARENT,accent){toggleRecording(file,playButton,timeline)}.apply{contentDescription="Play recording for $callerName";setRecordingIcon(this,false)}
                right.addView(playButton,LinearLayout.LayoutParams(dp(42),dp(42)))
                 right.addView(ImageButton(this).apply{
                    setImageResource(R.drawable.phone_logs_detail_bottom_bar_share)
                    imageTintList=ColorStateList.valueOf(ink)
                    background=RippleDrawable(ColorStateList.valueOf(0x22000000),null,null)
                    scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(dp(8),dp(6),dp(8),dp(6))
                    contentDescription="Share recording for $callerName"
                     setOnClickListener{callHaptic(it,false);shareRecording(file)}
                 },LinearLayout.LayoutParams(dp(42),dp(38)))
                 right.addView(button("×",Color.TRANSPARENT,mutedInk){confirmDeleteRecording(file)}.apply{
                     contentDescription="Delete recording";textSize=sp(22f)
                 },LinearLayout.LayoutParams(dp(42),dp(36)))
                 item.addView(right)
                 recordingCards.add(item)
                 if(recordingSearchQuery.isNotBlank()&&!item.tag.toString().contains(recordingSearchQuery,true))item.visibility=View.GONE
                 body.addView(item,LinearLayout.LayoutParams(-1,dp(112)).apply{setMargins(dp(10),dp(4),dp(10),dp(4))})
            }
            return
        }
        val sipCalls=getSharedPreferences("sip_recents",MODE_PRIVATE).getStringSet("calls",emptySet()).orEmpty().sortedByDescending{it.split('|').getOrNull(1)?.toLongOrNull()?:0L}
        if(sipCalls.isNotEmpty()){
            // SIP entries are shown in the same recent list; the small subtitle identifies them.
            val sipGrouped=sipCalls.groupBy{val p=it.split('|');java.text.SimpleDateFormat("yyyyMMdd",java.util.Locale.getDefault()).format(java.util.Date(p.getOrNull(1)?.toLongOrNull()?:0L))+"|"+p.firstOrNull().orEmpty()}
            sipGrouped.values.forEach{group->val entry=group.maxByOrNull{it.split('|').getOrNull(1)?.toLongOrNull()?:0L}.orEmpty();val repeatCount=group.size;val parts=entry.split('|');val target=parts.firstOrNull().orEmpty();val date=java.util.Date(parts.getOrNull(1)?.toLongOrNull()?:0L);val item=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(4),dp(4),dp(4),dp(4))};val sipPhoto=contactPhotoFor(target);val avatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(softSurface,40));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND;if(sipPhoto!=null)try{setImageURI(sipPhoto)}catch(_:Exception){}};if(avatar.drawable==null)item.addView(label((contactNameFor(target)?.firstOrNull()?.uppercase() ?: "?"),14f,accent,true).apply{background=rounded(softSurface,40)},LinearLayout.LayoutParams(dp(42),dp(42)))else item.addView(avatar,LinearLayout.LayoutParams(dp(42),dp(42)));val info=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(12),0,0,0)};info.addView(label((contactNameFor(target)?:target)+if(repeatCount>1)" ($repeatCount)" else "",14f,ink,true).apply{gravity=Gravity.START});info.addView(label("SIP call · ${formatDuration(parts.getOrNull(2)?.toIntOrNull()?:0)}",11f,mutedInk).apply{gravity=Gravity.START});item.addView(info,LinearLayout.LayoutParams(0,dp(52),1f));item.addView(label(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(date),11f,mutedInk));item.setOnClickListener{hideDialKeyboard();showContactDetailBeforeHistory(target)};body.addView(item,LinearLayout.LayoutParams(-1,dp(58)));body.addView(View(this).apply{setBackgroundColor(divider)},LinearLayout.LayoutParams(-1,dp(1)))}
        }
        if(checkSelfPermission(Manifest.permission.READ_CALL_LOG)!=PackageManager.PERMISSION_GRANTED){body.addView(button("Allow call history",blue){requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG,Manifest.permission.WRITE_CALL_LOG),12)});return}
        val (type,where)=when(callFilter){"Missed"->CallLog.Calls.MISSED_TYPE to "${CallLog.Calls.TYPE}=?";"Rejected"->CallLog.Calls.REJECTED_TYPE to "${CallLog.Calls.TYPE}=?";"Outgoing"->CallLog.Calls.OUTGOING_TYPE to "${CallLog.Calls.TYPE}=?";"Incoming"->CallLog.Calls.INCOMING_TYPE to "${CallLog.Calls.TYPE}=?";else->0 to null}
        try{
            val c=contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.CACHED_NAME,CallLog.Calls.NUMBER,CallLog.Calls.TYPE,CallLog.Calls.DATE,CallLog.Calls.CACHED_PHOTO_URI),where,if(where!=null)arrayOf(type.toString())else null,CallLog.Calls.DATE+" DESC")
        if(c==null||c.count==0){body.addView(label("No calls found",15f,mutedInk));c?.close();return}
            val duplicateCounts=HashMap<String,Int>()
            try{contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.NUMBER,CallLog.Calls.DATE),where,if(where!=null)arrayOf(type.toString())else null,null)?.use{countCursor->while(countCursor.moveToNext()){val phoneKey=countCursor.getString(0).orEmpty().filter(Char::isDigit);val dayKey=java.text.SimpleDateFormat("yyyyMMdd",java.util.Locale.getDefault()).format(java.util.Date(countCursor.getLong(1)));val key="$dayKey|$phoneKey";if(phoneKey.isNotBlank())duplicateCounts[key]=(duplicateCounts[key]?:0)+1}}}catch(_:Exception){}
            val renderedDuplicates=HashSet<String>()
            var group=""
            var visibleCalls=0
            while(c.moveToNext()){
                // Expansion reuses the same provider-backed renderer. Keep a
                // bounded viewport dataset so opening a card does not rebuild
                // dozens of off-screen rows and flash/lag on the device.
                if(visibleCalls>=25)break
                val phone=c.getString(1).orEmpty();val phoneDigits=phone.filter(Char::isDigit);val dayKey=java.text.SimpleDateFormat("yyyyMMdd",java.util.Locale.getDefault()).format(java.util.Date(c.getLong(3)));val duplicateKey="$dayKey|$phoneDigits";if(phoneDigits.isNotBlank()&&!renderedDuplicates.add(duplicateKey))continue;val name=c.getString(0)?.takeIf{it.isNotBlank()}?:phone.ifBlank{"Unknown"};val photoUri=c.getString(4);if(queryText.isNotBlank()&&!"$name $phone".contains(queryText,true))continue;val t=c.getInt(2)
                val callDate=java.util.Date(c.getLong(3))
                val today=java.util.Calendar.getInstance().apply{set(java.util.Calendar.HOUR_OF_DAY,0);set(java.util.Calendar.MINUTE,0);set(java.util.Calendar.SECOND,0);set(java.util.Calendar.MILLISECOND,0)}
                val yesterday=java.util.Calendar.getInstance().apply{add(java.util.Calendar.DAY_OF_YEAR,-1);set(java.util.Calendar.HOUR_OF_DAY,0);set(java.util.Calendar.MINUTE,0);set(java.util.Calendar.SECOND,0);set(java.util.Calendar.MILLISECOND,0)}
                val groupName=when{callDate.time>=today.timeInMillis->"Today";callDate.time>=yesterday.timeInMillis->"Yesterday";else->java.text.DateFormat.getDateInstance(java.text.DateFormat.LONG).format(callDate)}
                if(groupName!=group){group=groupName;body.addView(label(group,12f,ink,true).apply{gravity=Gravity.START;setPadding(dp(8),dp(10),0,dp(4))},LinearLayout.LayoutParams(-1,dp(32)))}
                val whenText=java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(callDate)
                val kind=when(t){CallLog.Calls.INCOMING_TYPE->"Incoming";CallLog.Calls.MISSED_TYPE->"Missed";CallLog.Calls.REJECTED_TYPE->"Rejected";else->"Outgoing"}
                val item=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(4),dp(2),dp(4),dp(2));setBackgroundColor(Color.TRANSPARENT)}
                // Use the same One UI tokens and Samsung direction drawables as
                // the main call-log renderer, so the detail sheet is consistent.
                val avatarColor=if(t==CallLog.Calls.MISSED_TYPE)missedInk else accent
                val callAvatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(softSurface,40));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND;if(!photoUri.isNullOrBlank())try{setImageURI(Uri.parse(photoUri))}catch(_:Exception){}};if(callAvatar.drawable==null) item.addView(label(name.trim().firstOrNull()?.uppercase()?:"?",14f,avatarColor,true).apply{background=rounded(softSurface,40)},LinearLayout.LayoutParams(dp(42),dp(42))) else item.addView(callAvatar,LinearLayout.LayoutParams(dp(42),dp(42)))
                val text=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(14),0,dp(6),0)}
                val countLabel=duplicateCounts[duplicateKey]?:1
                text.addView(label(if(countLabel>1)"$name ($countLabel)" else name,16f,if(t==CallLog.Calls.MISSED_TYPE)missedInk else ink,true).apply{gravity=Gravity.START;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
                val detailDir=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL or Gravity.START}
                val detailDirIcon=when(t){CallLog.Calls.INCOMING_TYPE->R.drawable.phone_recents_ic_calltype_received;CallLog.Calls.MISSED_TYPE->R.drawable.phone_recents_ic_calltype_missed;CallLog.Calls.REJECTED_TYPE->R.drawable.phone_recents_ic_calltype_declined;else->R.drawable.phone_recents_ic_calltype_sent}
                detailDir.addView(ImageView(this).apply{setImageResource(detailDirIcon);scaleType=ImageView.ScaleType.CENTER_INSIDE;contentDescription=kind},LinearLayout.LayoutParams(dp(16),dp(16)).apply{rightMargin=dp(6)})
                detailDir.addView(label(kind,12f,mutedInk).apply{gravity=Gravity.START;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
                 text.addView(detailDir)
                 item.addView(text,LinearLayout.LayoutParams(0,dp(56),1f))
                 val right=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;minimumWidth=dp(56)}
                right.addView(label(whenText,11f,mutedInk))
                right.addView(ImageButton(this).apply{
                    setImageResource(R.drawable.phone_keypad_ic_call)
                    imageTintList=ColorStateList.valueOf(accent)
                    background=RippleDrawable(ColorStateList.valueOf(0x22000000),null,null)
                    scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(dp(8),dp(8),dp(8),dp(8))
                    contentDescription="Dial $name"
                    setOnClickListener{callHaptic(it,false);hideDialKeyboard();number=phone;showCallChooser()}
                },LinearLayout.LayoutParams(dp(42),dp(42)))
                item.addView(right)
                var downX=0f
                var swiped=false
                item.setOnTouchListener{view,event->
                    when(event.actionMasked){
                        android.view.MotionEvent.ACTION_DOWN->{downX=event.x;swiped=false;false}
                        android.view.MotionEvent.ACTION_UP->{
                            val dx=event.x-downX
                            if(kotlin.math.abs(dx)>dp(72)){
                                swiped=true
                                android.app.AlertDialog.Builder(this).setTitle(name).setItems(arrayOf("Call back","Delete call")){_,which->
                                    if(which==0){number=phone;showCallChooser()}
                                    else try{contentResolver.delete(CallLog.Calls.CONTENT_URI,"${CallLog.Calls.NUMBER}=? AND ${CallLog.Calls.DATE}=?",arrayOf(phone,callDate.time.toString()));recentsBodyCache=null;renderedScreenKey="";showMain()}catch(_:Exception){toast("Could not delete call")}
                                }.show().also{styleHistoryDialog(it)}
                                true
                            } else { if(!swiped)view.performClick(); false }
                        }
                        else->false
                    }
                }
                item.setOnClickListener{hideDialKeyboard();showContactDetailBeforeHistory(phone)}
                item.setOnLongClickListener{
                    android.app.AlertDialog.Builder(this).setTitle(name).setItems(arrayOf("Call back","Delete call")){_,which->
                        if(which==0){number=phone;showCallChooser()}
                        else try{contentResolver.delete(CallLog.Calls.CONTENT_URI,"${CallLog.Calls.NUMBER}=? AND ${CallLog.Calls.DATE}=?",arrayOf(phone,callDate.time.toString()));recentsBodyCache=null;renderedScreenKey="";showMain()}catch(e:Exception){toast("Could not delete call")}
                    }.show().also{styleHistoryDialog(it)};true
                }
                body.addView(item,LinearLayout.LayoutParams(-1,dp(58)))
                body.addView(View(this).apply{setBackgroundColor(divider)},LinearLayout.LayoutParams(-1,dp(1)))
                visibleCalls++
            }
            if(visibleCalls==0)body.addView(label("No calls found",15f,mutedInk).apply{gravity=Gravity.CENTER;setPadding(0,dp(40),0,0)})
            c.close()
        }catch(_:Exception){body.addView(label("Call history unavailable",15f,mutedInk))}
    }
    /** Samsung/sh-dial style: one rounded card per day, with compact rows and
     * dividers inside the card instead of one oversized pill per call. */
    private fun renderSamsungCallLogs(body:LinearLayout){
        data class Entry(val number:String,val name:String,val date:Long,val kind:String,val sip:Boolean,val count:Int=1)
        val entries=mutableListOf<Entry>()
        callLogVisibleEntries.clear()
        // Populate the number->name directory off the UI thread. Rows below
        // only do map lookups, so opening Recents is instant even with a large
        // contact list.
        ensureContactsDirectory()
        val simHistoryAllowed=checkSelfPermission(Manifest.permission.READ_CALL_LOG)==PackageManager.PERMISSION_GRANTED
        if(!simHistoryAllowed&&!callLogPermissionAsked){
            callLogPermissionAsked=true
            // This is the only reachable prompt for SIM history: the query
            // used to throw silently and leave no way to grant the permission.
            body.addView(button("Allow call history",blue){
                requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG,Manifest.permission.WRITE_CALL_LOG),12)
            },LinearLayout.LayoutParams(-1,dp(44)))
        }
        val (type,where)=when(callFilter){"Missed"->CallLog.Calls.MISSED_TYPE to "${CallLog.Calls.TYPE}=?";"Rejected"->CallLog.Calls.REJECTED_TYPE to "${CallLog.Calls.TYPE}=?";"Outgoing"->CallLog.Calls.OUTGOING_TYPE to "${CallLog.Calls.TYPE}=?";"Incoming"->CallLog.Calls.INCOMING_TYPE to "${CallLog.Calls.TYPE}=?";else->0 to null}
        if(simHistoryAllowed)try{contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.CACHED_NAME,CallLog.Calls.NUMBER,CallLog.Calls.TYPE,CallLog.Calls.DATE),where,if(where!=null)arrayOf(type.toString())else null,CallLog.Calls.DATE+" DESC")?.use{c->while(c.moveToNext()){
            val raw=c.getString(1).orEmpty();val num=normalizeSipTarget(raw)?:raw;val name=c.getString(0)?.takeIf{it.isNotBlank()}?:quickContactName(num)?:num
            if(num.isNotBlank()&&(queryText.isBlank()||"$name $num".contains(queryText,true)||t9(name).contains(t9(queryText))))entries.add(Entry(num,name,c.getLong(3),when(c.getInt(2)){CallLog.Calls.INCOMING_TYPE->"Incoming";CallLog.Calls.MISSED_TYPE->"Missed";CallLog.Calls.REJECTED_TYPE->"Rejected";else->"Outgoing"},false))
        }}}catch(_:Exception){}
        if(callFilter=="All"||callFilter=="Outgoing")getSharedPreferences("sip_recents",MODE_PRIVATE).getStringSet("calls",emptySet()).orEmpty().forEach{rawEntry->val p=rawEntry.split('|');val raw=p.firstOrNull().orEmpty();val num=normalizeSipTarget(raw)?:raw;val time=p.getOrNull(1)?.toLongOrNull()?:0L;val name=quickContactName(num)?:num;if(num.isNotBlank()&&(queryText.isBlank()||"$name $num".contains(queryText,true)))entries.add(Entry(num,name,time,"Outgoing",true))}
        // Show the complete history. Older builds capped this at 100 rows and
        // hid the rest; Samsung's dialer virtualizes its list, but ShTalk's
        // scrollable list must not silently drop calls.
        entries.sortByDescending{it.date}
        if(entries.isEmpty()){body.addView(label("No recent calls",15f,mutedInk));return}
        val visibleEntries=entries.take(100)
        val dayFmt=java.text.SimpleDateFormat("yyyyMMdd",java.util.Locale.getDefault())
        // One row per normalized person/number per day. This keeps duplicate
        // calls compact while preserving the complete history on click.
        val compact=visibleEntries.groupBy{dayFmt.format(java.util.Date(it.date))+"|"+it.number.filter(Char::isDigit)}.values.map{g->val latest=g.maxBy{it.date};latest.copy(count=g.size,sip=g.any{it.sip})}.sortedByDescending{it.date}
        val grouped=compact.groupBy{dayFmt.format(java.util.Date(it.date))}
        compact.firstOrNull{it.kind=="Missed"}?.let{missed->
            val alertKey="${dayFmt.format(java.util.Date(missed.date))}|${missed.number.filter(Char::isDigit)}|${missed.count}"
            val alertPrefs=getSharedPreferences("missed_alerts",MODE_PRIVATE)
            if(alertPrefs.getBoolean(alertKey,false)) return@let
            val notice=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;setPadding(dp(18),dp(10),dp(18),dp(10));background=rounded(surface,28)}
            val close=label("X",15f,mutedInk,true).apply{gravity=Gravity.CENTER;background=rounded(if(darkMode)0xff2c2c2e.toInt() else 0xffececec.toInt(),30);setOnClickListener{alertPrefs.edit().putBoolean(alertKey,true).apply();notice.visibility=View.GONE}}
            notice.addView(close,LinearLayout.LayoutParams(dp(30),dp(30)).apply{gravity=Gravity.END});notice.addView(label("${missed.count} missed calls from ${missed.name}.",18f,ink,true));val callBack=button("Call back",Color.TRANSPARENT,accent){number=missed.number;showCallChooser()};callBack.background=android.graphics.drawable.GradientDrawable().apply{setColor(Color.TRANSPARENT);setStroke(dp(1),if(darkMode)0xff55555a.toInt() else 0xffd5d5d5.toInt());cornerRadius=dp(24).toFloat()};notice.addView(callBack,LinearLayout.LayoutParams(dp(150),dp(48)).apply{topMargin=dp(8)});body.addView(notice,LinearLayout.LayoutParams(-1,dp(150)).apply{setMargins(dp(70),dp(8),dp(70),dp(18))})
        }
        grouped.forEach{(_,dayEntries)->
            val date=java.util.Date(dayEntries.first().date);val cal=java.util.Calendar.getInstance();val today=cal.clone() as java.util.Calendar;today.set(java.util.Calendar.HOUR_OF_DAY,0);today.set(java.util.Calendar.MINUTE,0);today.set(java.util.Calendar.SECOND,0);today.set(java.util.Calendar.MILLISECOND,0);val yesterday=today.clone() as java.util.Calendar;yesterday.add(java.util.Calendar.DAY_OF_YEAR,-1)
            val heading=when{date.time>=today.timeInMillis->"Today";date.time>=yesterday.timeInMillis->"Yesterday";else->java.text.DateFormat.getDateInstance(java.text.DateFormat.FULL).format(date)}
            body.addView(label(heading,13f,mutedInk,true).apply{gravity=Gravity.START;setPadding(dp(18),dp(14),dp(18),dp(5))},LinearLayout.LayoutParams(-1,dp(38)).apply{topMargin=dp(6)})
            // Samsung's call-log card sits 10dp inside the recycler and uses
            // call_log_list_item_padding_horizontal = 18dp. With no extra row
            // padding the type icon lands at 28dp and the name at 60dp from
            // the screen edge, exactly like the stock dialer.
            val card=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(18),0,dp(18),0);background=rounded(if(darkMode)0xff17171a.toInt() else Color.WHITE,28)}
            dayEntries.forEachIndexed{index,e->
                val entryKey="${e.number}|${e.date}"
                // Track this row so the select-mode "All" checkbox and delete
                // can address both system and SIP call-log entries.
                callLogVisibleEntries[entryKey]=Triple(e.number,e.date,e.sip)
                // Expansion swaps only this one entry in place. Calling
                // showMain() here used to re-query the call log twice, inflate
                // every row and call setContentView — that was the visible lag.
                fun buildEntry(expandedNow:Boolean):LinearLayout{
                    val wrap=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(Color.TRANSPARENT)}
                    var touchDownX=0f
                    var touchDownY=0f
                    var selectionDragLatch=false
                    var hapticFired=false
                    // Samsung One UI swipe-to-call (y5/k2.java "SeslSwipeListAnimator"):
                    // a #11a85f band with a white 30dp call icon + "Call" label
                    // (17sp / #fafaff) is painted behind the foreground, which
                    // fades 1 -> 0 as it translates. Both directions here place a
                    // call, so both reveal the green call panel; only the glyph
                    // side flips. Call actions are deliberately NOT changed.
                    val revealBg=View(this).apply{background=rounded(0xff11a85f.toInt(),16);alpha=0f}
                    val revealIcon=ImageView(this).apply{
                        setImageResource(R.drawable.phone_logs_ic_expand_call)
                        imageTintList=ColorStateList.valueOf(Color.WHITE)
                        scaleType=ImageView.ScaleType.CENTER_INSIDE
                        setPadding(dp(3),dp(3),dp(3),dp(3));alpha=0f
                    }
                    val revealLabel=TextView(this).apply{
                        text="Call";textSize=sp(17f);setTextColor(0xfffafaff.toInt())
                        typeface=brandTypeface;alpha=0f
                    }
                    val swipeLayer=FrameLayout(this).apply{
                        addView(revealBg,FrameLayout.LayoutParams(-1,-1))
                        addView(revealIcon,FrameLayout.LayoutParams(dp(30),dp(30),Gravity.CENTER_VERTICAL or Gravity.START).apply{leftMargin=dp(17)})
                        addView(revealLabel,FrameLayout.LayoutParams(-2,dp(30),Gravity.CENTER_VERTICAL or Gravity.START).apply{leftMargin=dp(53)})
                    }
                    val row=LinearLayout(this).apply{
                        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                        isClickable=true;isFocusable=true;contentDescription="Expand call ${e.name}"
                        setPadding(0,0,0,0)
                        background=RippleDrawable(ColorStateList.valueOf(if(darkMode)0x29FFFFFF else 0x1A000000),ColorDrawable(if(darkMode)0xff17171a.toInt() else Color.WHITE),null)
                        setOnClickListener{
                        if(callLogSelectMode){
                            // Tap toggles this row's selection while selecting.
                            if(selectedCallLogs.containsKey(entryKey))selectedCallLogs.remove(entryKey) else selectedCallLogs[entryKey]=Triple(e.number,e.date,e.sip)
                            recentsBodyCache=null;renderedScreenKey="";showMain()
                            return@setOnClickListener
                        }
                        collapseExpandedRecentRow?.invoke()
                        expandedRecentKey=if(expandedRecentKey==entryKey)null else entryKey
                        val p=wrap.parent as? android.view.ViewGroup
                        val i=p?.indexOfChild(wrap) ?:-1
                        if(p!=null&&i>=0){
                            val lp=p.getChildAt(i).layoutParams
                            p.removeViewAt(i)
                            val fresh=buildEntry(expandedRecentKey==entryKey)
                            p.addView(fresh,i,lp)
                            animateCardReveal(fresh)
                        }
                        // The cached body already carries this in-place state;
                        // keep the render marker in sync so returning to the
                        // tab does not throw the cache away and rebuild.
                        renderedExpandedRecentKey=expandedRecentKey
                        renderedScreenKey=""
                    }}
                    // Long press selects the row, but only when the finger
                    // really stayed still. View's built-in long-press could not
                    // be cancelled here: the custom touch listener consumed
                    // MOVE/CANCEL, so its pending runnable survived a scroll or
                    // a swipe and selected a row accidentally. Own the timer and
                    // drop it the moment the gesture turns into movement.
                    var longPressFired=false
                    val longPressAction=Runnable{
                        if(!callLogSelectMode&&row.isAttachedToWindow){
                            longPressFired=true
                            callLogSelectMode=true
                            selectedCallLogs.clear()
                            selectedCallLogs[entryKey]=Triple(e.number,e.date,e.sip)
                            expandedRecentKey=null
                            recentsBodyCache=null;renderedScreenKey="";showMain()
                            row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        }
                    }
                    row.setOnTouchListener{view,event->
                        // While selecting, a tap toggles this row; swipe and
                        // long press stay disabled so a drag cannot place a call
                        // or re-enter selection.
                        if(callLogSelectMode){
                            if(event.action==android.view.MotionEvent.ACTION_DOWN){touchDownX=event.rawX;touchDownY=event.rawY;selectionDragLatch=false}
                            if(event.action==android.view.MotionEvent.ACTION_MOVE){
                                val dx=kotlin.math.abs(event.rawX-touchDownX);val dy=kotlin.math.abs(event.rawY-touchDownY)
                                // Latch once: dragging away and back must not
                                // toggle selection on the final UP position.
                                if(dx>dp(10)||dy>dp(10)) selectionDragLatch=true
                            }
                            if(event.action==android.view.MotionEvent.ACTION_UP){
                                val dx=kotlin.math.abs(event.rawX-touchDownX);val dy=kotlin.math.abs(event.rawY-touchDownY)
                                if(!selectionDragLatch&&dx<=dp(10)&&dy<=dp(10))view.performClick()
                            }
                            return@setOnTouchListener true
                        }
                        // A second finger (or pointer lift) cancels the pending
                        // selection; otherwise a two-finger scroll could select.
                        if(event.pointerCount>1||event.actionMasked==android.view.MotionEvent.ACTION_POINTER_DOWN||event.actionMasked==android.view.MotionEvent.ACTION_POINTER_UP){
                            view.removeCallbacks(longPressAction);longPressFired=false
                        }
                        when(event.action){
                        android.view.MotionEvent.ACTION_DOWN->{
                            touchDownX=event.rawX;touchDownY=event.rawY
                            longPressFired=false
                            rowSwipeGestureActive=true
                            view.postDelayed(longPressAction,android.view.ViewConfiguration.getLongPressTimeout().toLong())
                            
                            // Samsung 1:1 row tap scale animation
                            view.animate().cancel()
                            view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(50).setInterpolator(android.view.animation.AccelerateDecelerateInterpolator()).start()
                            true
                        }
                        android.view.MotionEvent.ACTION_MOVE->{
                            val dx=event.rawX-touchDownX;val dy=event.rawY-touchDownY
                            // ANY movement means the user is scrolling or
                            // dragging. Cancel immediately — waiting for the
                            // usual touch slop let slow drags fire a long press
                            // before the slop was ever crossed.
                            if(dx!=0f||dy!=0f)view.removeCallbacks(longPressAction)
                            
                            // Reset scale when scrolling or swiping
                            if(kotlin.math.abs(dx)>dp(8)||kotlin.math.abs(dy)>dp(8)){
                                view.animate().cancel()
                                view.animate().scaleX(1f).scaleY(1f).setDuration(250).setInterpolator(samsungSwipeInterpolator).start()
                            }
                            // before the slop was ever crossed.
                            if(dx!=0f||dy!=0f)view.removeCallbacks(longPressAction)
                            if(kotlin.math.abs(dx)>dp(8)&&kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.2f){
                                view.parent.requestDisallowInterceptTouchEvent(true)
                                val clamped=dx.coerceIn(-dp(120).toFloat(),dp(120).toFloat())
                                // Samsung fades the foreground 1 -> 0 while the colour
                                // band ramps 0 -> full over the drag, with the glyph on
                                // the exposed edge (left on right-swipe, right on left).
                                val progress=(kotlin.math.abs(clamped)/dp(120).toFloat()).coerceIn(0f,1f)
                                // Samsung fires a haptic tick at the full-reveal point.
                                if(progress>=1f&&!hapticFired){view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);hapticFired=true}
                                else if(progress<0.9f){hapticFired=false}
                                view.translationX=clamped
                                view.alpha=1f-progress
                                revealBg.alpha=progress
                                revealIcon.alpha=progress
                                revealLabel.alpha=progress
                                val ilp=revealIcon.layoutParams as FrameLayout.LayoutParams
                                val tlp=revealLabel.layoutParams as FrameLayout.LayoutParams
                                if(clamped>=0f){
                                    ilp.gravity=Gravity.CENTER_VERTICAL or Gravity.START;ilp.leftMargin=dp(17);ilp.rightMargin=0
                                    tlp.gravity=Gravity.CENTER_VERTICAL or Gravity.START;tlp.leftMargin=dp(53);tlp.rightMargin=0
                                }else{
                                    ilp.gravity=Gravity.CENTER_VERTICAL or Gravity.END;ilp.leftMargin=0;ilp.rightMargin=dp(17)
                                    tlp.gravity=Gravity.CENTER_VERTICAL or Gravity.END;tlp.leftMargin=0;tlp.rightMargin=dp(53)
                                }
                                revealIcon.layoutParams=ilp
                                revealLabel.layoutParams=tlp
                            };true
                        }
                        android.view.MotionEvent.ACTION_UP->{
                            view.removeCallbacks(longPressAction)
                            rowSwipeGestureActive=false
                            val dx=event.rawX-touchDownX;val dy=event.rawY-touchDownY
                            view.parent.requestDisallowInterceptTouchEvent(false)
                            // Samsung settle: 250 ms cancel / 100 ms success, same easing.
                            val settleDur=if(kotlin.math.abs(dx)>dp(60)&&kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.2f)100L else 250L
                            view.animate().translationX(0f).alpha(1f).setDuration(settleDur).setInterpolator(samsungSwipeInterpolator).start()
                            revealBg.animate().alpha(0f).setDuration(settleDur).setInterpolator(samsungSwipeInterpolator).start()
                            revealIcon.animate().alpha(0f).setDuration(settleDur).setInterpolator(samsungSwipeInterpolator).start()
                            revealLabel.animate().alpha(0f).setDuration(settleDur).setInterpolator(samsungSwipeInterpolator).start()
                             if(longPressFired){true}
                             else if(kotlin.math.abs(dx)>dp(60)&&kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.2f){performSwipeCall(e.number,dx>0);true}else{view.performClick();true}
                        }
                        android.view.MotionEvent.ACTION_CANCEL->{
                            // The list took over the gesture (vertical scroll):
                            // cancel the pending selection and reset the row.
                            view.removeCallbacks(longPressAction)
                            rowSwipeGestureActive=false
                            view.parent.requestDisallowInterceptTouchEvent(false)
                            view.animate().translationX(0f).alpha(1f).setDuration(150).setInterpolator(samsungSwipeInterpolator).start()
                            revealBg.animate().alpha(0f).setDuration(150).start()
                            revealIcon.animate().alpha(0f).setDuration(150).start()
                            revealLabel.animate().alpha(0f).setDuration(150).start()
                            true
                        }
                        else->true
                        }
                    }
                    // Samsung shows a checkbox at the start of every row in
                    // selection mode and shifts the direction icon right.
                    if(callLogSelectMode){
                        val chosen=selectedCallLogs.containsKey(entryKey)
                        row.addView(ImageView(this).apply{
                            setImageResource(if(chosen)R.drawable.calllog_ic_checked else R.drawable.calllog_ic_unchecked)
                            imageTintList=ColorStateList.valueOf(if(chosen)accent else mutedInk)
                            scaleType=ImageView.ScaleType.CENTER_INSIDE;contentDescription=if(chosen)"Selected" else "Not selected"
                        },LinearLayout.LayoutParams(dp(24),dp(24)).apply{leftMargin=dp(16);gravity=Gravity.CENTER_VERTICAL})
                    }
                    // Match Samsung's measured call-log metrics exactly: the
                    // direction icon sits 28dp from the screen edge (card margin
                    // 10 + card padding 14 + icon margin 4), is 17dp, then a
                    // 15dp gap, so the name starts at 60dp — same as the stock
                    // dialer (measured: icon x=79px, text x=169px @ dx450).
                    val directionIcon=when(e.kind){"Missed"->R.drawable.phone_recents_ic_calltype_missed;"Rejected"->R.drawable.phone_recents_ic_calltype_declined;"Incoming"->R.drawable.phone_recents_ic_calltype_received;else->R.drawable.phone_recents_ic_calltype_sent}
                    row.addView(ImageView(this).apply{setImageResource(directionIcon);scaleType=ImageView.ScaleType.CENTER_INSIDE;contentDescription=e.kind},LinearLayout.LayoutParams(dp(17),dp(17)).apply{leftMargin=if(callLogSelectMode)dp(16) else 0;gravity=Gravity.CENTER_VERTICAL})
                    val info=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(15),0,dp(8),0)}
                    info.addView(label(e.name+if(e.count>1)" (${e.count})" else "",if(expandedNow)21f else 17f,if(e.kind=="Missed")missedInk else ink,false).apply{gravity=Gravity.START or Gravity.CENTER_VERTICAL;includeFontPadding=false;typeface=uiRegular;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
                    if(expandedNow){
                        info.addView(label("Mobile ${e.number}",13f,ink,false).apply{gravity=Gravity.START;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
                        info.addView(Space(this),LinearLayout.LayoutParams(1,dp(12)))
                        info.addView(label(if(e.sip)"SIP call · ${e.kind}" else e.kind+" call",13f,if(e.kind=="Missed")missedInk else mutedInk,false).apply{gravity=Gravity.START;typeface=brandTypeface})
                    }
                    val rowHeight=if(expandedNow)dp(92) else dp(52)
                    if(expandedNow) info.addView(label(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(e.date)),13f,if(e.kind=="Missed")missedInk else mutedInk,false).apply{gravity=Gravity.START;typeface=uiRegular})
                    row.addView(info,LinearLayout.LayoutParams(0,rowHeight,1f))
                    val rightWrap = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    }
                    if(!expandedNow) rightWrap.addView(label(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(e.date)),13f,if(e.kind=="Missed")missedInk else mutedInk,false).apply{gravity=Gravity.END or Gravity.CENTER_VERTICAL;includeFontPadding=false;typeface=uiRegular})
                    row.addView(rightWrap,LinearLayout.LayoutParams(-2,-2).apply{rightMargin=0;gravity=Gravity.CENTER_VERTICAL})
                    if(expandedNow){
                        val photo=contactPhotoFor(e.number) ?: e.number.takeIf{it.startsWith("01")}
                            ?.let{contactPhotoFor("+88$it")}
                        val avatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(softSurface,40));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND;loadContactPhoto(this,photo)}
                        if(avatar.drawable==null)row.addView(label(e.name.trim().firstOrNull()?.uppercase()?:"?",14f,accent,true).apply{gravity=Gravity.CENTER;background=rounded(softSurface,40)},LinearLayout.LayoutParams(dp(44),dp(44)).apply{rightMargin=dp(3)}) else row.addView(avatar,LinearLayout.LayoutParams(dp(44),dp(44)).apply{rightMargin=dp(3)})
                    }
                    swipeLayer.addView(row,FrameLayout.LayoutParams(-1,-1))
                    wrap.addView(swipeLayer,LinearLayout.LayoutParams(-1,if(expandedNow)dp(100) else dp(52)))
                    // Samsung's expanded call row shows four labelled actions
                    // with the same icon colours as its Contacts quick actions.
                    val quick=samsungQuickActions(listOf(
                        Triple(R.drawable.b5_cover_phone_logs_ic_sent,"Call",0xff11a85f.toInt()),
                        Triple(R.drawable.ic_whatsapp,"WhatsApp",0xff25D366.toInt()),
                         Triple(R.drawable.b5_cover_phone_logs_ic_sent_msg,"Message",0xff31a5f3.toInt()),
                         Triple(R.drawable.b5_cover_phone_logs_ic_sent_vcall,"Video call",0xff11a85f.toInt()),
                         Triple(R.drawable.ic_call_record,"Recording",accent),
                         Triple(R.drawable.call_history_add_tag,"Call history",mutedInk)
                    )){action->when(action){
                        "Call history"->showSamsungCallHistoryDetail(e.number)
                        "WhatsApp"->openWhatsApp(e.number)
                         "Message"->openSms(e.number)
                         "Video call"->toast("Video calling is not available in ShTalk")
                         "Recording"->openHistoryRecordings(e.number)
                        else->{number=e.number;showCallChooser()}
                    }}
                    quick.visibility=if(expandedNow)View.VISIBLE else View.GONE
                    // Cancel the call-card padding so the action bar reaches the
                    // same full card edges Samsung uses.
                    wrap.addView(quick,LinearLayout.LayoutParams(-1,dp(86)).apply{leftMargin=-dp(18);rightMargin=-dp(18)})
                    // Samsung separates call-log rows with a subtle 1dp
                    // outline-low hairline (sesl_list_divider_color =
                    // basic_token_sys_outline_low = #3a3a3d / #e4e4e7).
                    // It stays 1dp even on an expanded row: a thicker 7dp
                    // expand_view_divider_height rendered as an obvious grey
                    // bar below the open card (and as a black bar when it was
                    // filled with `page` colour in dark mode).
                    if(index<dayEntries.size-1)wrap.addView(View(this).apply{setBackgroundColor(divider)},LinearLayout.LayoutParams(-1,dp(1)))
                    if(expandedNow)collapseExpandedRecentRow={
                        val p=wrap.parent as? android.view.ViewGroup
                        val i=p?.indexOfChild(wrap) ?:-1
                        if(p!=null&&i>=0){
                            if(expandedRecentKey==entryKey)expandedRecentKey=null
                            p.removeViewAt(i)
                            p.addView(buildEntry(false),i,LinearLayout.LayoutParams(-1,android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
                        }
                        collapseExpandedRecentRow=null
                        renderedExpandedRecentKey=expandedRecentKey
                        renderedScreenKey=""
                    }
                    return wrap
                }
                card.addView(buildEntry(expandedRecentKey==entryKey),LinearLayout.LayoutParams(-1,android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            body.addView(card,LinearLayout.LayoutParams(-1,android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply{setMargins(dp(10),0,dp(10),dp(12))})
        }
    }

    private fun renderUnifiedCallLogs(body:LinearLayout){
        data class Row(val number:String,val name:String,val date:Long,val kind:String,val photo:String?,val sip:Boolean,val count:Int=1)
        val rows=mutableListOf<Row>()
        // Normalize both SIM and SIP entries before date/person grouping so
        // +880/880/01 variants collapse into one history row.
        fun normalizeHistoryRows(){ rows.replaceAll{it.copy(number=normalizeSipTarget(it.number) ?: it.number)} }
        val (type,where)=when(callFilter){"Missed"->CallLog.Calls.MISSED_TYPE to "${CallLog.Calls.TYPE}=?";"Rejected"->CallLog.Calls.REJECTED_TYPE to "${CallLog.Calls.TYPE}=?";"Outgoing"->CallLog.Calls.OUTGOING_TYPE to "${CallLog.Calls.TYPE}=?";"Incoming"->CallLog.Calls.INCOMING_TYPE to "${CallLog.Calls.TYPE}=?";else->0 to null}
        try{contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls.CACHED_NAME,CallLog.Calls.NUMBER,CallLog.Calls.TYPE,CallLog.Calls.DATE,CallLog.Calls.CACHED_PHOTO_URI),where,if(where!=null)arrayOf(type.toString())else null,CallLog.Calls.DATE+" DESC")?.use{c->while(c.moveToNext()){val num=c.getString(1).orEmpty();val name=c.getString(0)?.takeIf{it.isNotBlank()}?:num;if(num.isNotBlank()&&(queryText.isBlank()||"$name $num".contains(queryText,true)||t9(name).contains(t9(queryText))))rows.add(Row(num,name,c.getLong(3),when(c.getInt(2)){CallLog.Calls.INCOMING_TYPE->"Incoming";CallLog.Calls.MISSED_TYPE->"Missed";CallLog.Calls.REJECTED_TYPE->"Rejected";else->"Outgoing"},c.getString(4),false))}}}catch(_:Exception){}
        if(callFilter=="All"||callFilter=="Outgoing") getSharedPreferences("sip_recents",MODE_PRIVATE).getStringSet("calls",emptySet()).orEmpty().forEach{entry->
            val p=entry.split('|')
            // Always collapse SIP targets to the same local 11-digit form before
            // merging with SIM history.  This prevents +880/880/01 variants from
            // becoming separate date-wise rows.
            val raw=p.firstOrNull().orEmpty()
            val num=normalizeSipTarget(raw) ?: raw
            val date=p.getOrNull(1)?.toLongOrNull()?:0L
            val name=contactNameFor(num)?:contactNameFor(raw)?:num
            if(num.isNotBlank()&&(queryText.isBlank()||"$name $num".contains(queryText,true)||t9(name).contains(t9(queryText))))rows.add(Row(num,name,date,"Outgoing",contactPhotoFor(num)?.toString(),true))
        }
        normalizeHistoryRows()
        // A contact can have multiple phone numbers; use one canonical number
        // per resolved contact name so same-person calls collapse into one row.
        val personNumbers=HashMap<String,String>()
        rows.replaceAll{row->val person=contactNameFor(row.number)?.trim()?.lowercase();if(person.isNullOrBlank())row else row.copy(number=personNumbers.getOrPut(person){row.number})}
        val grouped=rows.groupBy{java.text.SimpleDateFormat("yyyyMMdd",java.util.Locale.getDefault()).format(java.util.Date(it.date))+"|"+it.number.filter(Char::isDigit)}.values.map{g->
            // Keep SIP visible when a date/person group contains both SIM and SIP calls.
            val latest=g.maxBy{it.date}
            latest.copy(count=g.size, sip=g.any{it.sip})
        }.sortedByDescending{it.date}.take(40)
        if(grouped.isEmpty()){body.addView(label("No calls found",15f,mutedInk));return}
        var dayKey=""
        grouped.forEach{row->val d=java.util.Date(row.date);val today=java.util.Calendar.getInstance().apply{set(java.util.Calendar.HOUR_OF_DAY,0);set(java.util.Calendar.MINUTE,0);set(java.util.Calendar.SECOND,0);set(java.util.Calendar.MILLISECOND,0)};val yesterday=java.util.Calendar.getInstance().apply{add(java.util.Calendar.DAY_OF_YEAR,-1);set(java.util.Calendar.HOUR_OF_DAY,0);set(java.util.Calendar.MINUTE,0);set(java.util.Calendar.SECOND,0);set(java.util.Calendar.MILLISECOND,0)};val day=when{row.date>=today.timeInMillis->"Today";row.date>=yesterday.timeInMillis->"Yesterday";else->java.text.DateFormat.getDateInstance(java.text.DateFormat.LONG).format(d)};if(day!=dayKey){dayKey=day;body.addView(label(day,12f,ink,true).apply{gravity=Gravity.START;setPadding(dp(8),dp(10),0,dp(4))},LinearLayout.LayoutParams(-1,dp(32)))};val item=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(10),dp(2),dp(8),dp(2));background=rounded(surface,24)};val photo=contactPhotoFor(row.number);val avatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(softSurface,40));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND;loadContactPhoto(this,photo)};if(avatar.drawable==null)item.addView(label(row.name.trim().firstOrNull()?.uppercase()?:("?"),14f,accent,true).apply{gravity=Gravity.CENTER;background=rounded(softSurface,40)},LinearLayout.LayoutParams(dp(42),dp(42)))else item.addView(avatar,LinearLayout.LayoutParams(dp(42),dp(42)));val info=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(14),0,dp(6),0)};info.addView(label(row.name+if(row.count>1)" (${row.count})" else "",16f,if(row.kind=="Missed")missedInk else ink,true).apply{gravity=Gravity.START});info.addView(label((if(row.sip)"SIP call" else row.kind),12f,mutedInk).apply{gravity=Gravity.START});item.addView(info,LinearLayout.LayoutParams(0,dp(56),1f));val right=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;minimumWidth=dp(56)};right.addView(label(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(d),11f,mutedInk));val direction=when(row.kind){"Incoming"->"→";"Missed"->"→";"Rejected"->"→";else->"←"};val directionColor=if(row.kind=="Missed")missedInk else accent;right.addView(button(direction,Color.TRANSPARENT,directionColor){number=row.number;showCallChooser()},LinearLayout.LayoutParams(dp(42),dp(42)));item.addView(right);item.setOnClickListener{if(row.sip)showSipHistory(row.number)else showCallHistory(row.number)};body.addView(item,LinearLayout.LayoutParams(-1,dp(66)).apply{setMargins(dp(4),dp(2),dp(4),dp(2))})}
    }
    /** Prevent the trailing callback/direction control from being clipped by
     * the row's wrap-content measurement.  This was visible in UIAutomator as
     * a 3px-tall button, making the icon look broken and hard to tap. */
    private fun repairHistoryRows(){
        for(i in 0 until body.childCount){
            val row=body.getChildAt(i) as? LinearLayout ?: continue
            if(row.childCount<2)continue
            val right=row.getChildAt(row.childCount-1) as? LinearLayout ?: continue
            if(right.orientation!=LinearLayout.VERTICAL || right.childCount<2)continue
            right.layoutParams=LinearLayout.LayoutParams(dp(72),dp(62))
            right.gravity=Gravity.CENTER
            right.getChildAt(1).layoutParams=LinearLayout.LayoutParams(dp(48),dp(42))
        }
    }
    private fun showContacts(){ addContactReturnTab=null; contactDetailOpen=false; renderedScreenKey="";tab="Contacts"; showMain() }
    private fun showContactsContent() {
        if(checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED){
            if(!contactsPermissionAsked){contactsPermissionAsked=true;requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS),11)}
            body.addView(label("Allow contacts access to view your contacts",15f,mutedInk).apply{setPadding(0,dp(24),0,dp(8))})
            body.addView(button("Open app settings",softSurface,ink){openAppSettings()},LinearLayout.LayoutParams(dp(190),dp(48)))
            return
        }
        ensureContactsDirectory()
        val generation=++contactsLoadGeneration
        val filter=queryText
        // A cached snapshot makes every later search keystroke a pure
        // in-memory filter instead of another full contacts-provider scan.
        contactsSnapshot?.let{snap->
            renderContactsSnapshot(snap,filter)
            return
        }
        body.addView(label("Loading contacts…",14f,mutedInk).apply{setPadding(0,dp(30),0,0)})
        Thread{
            val items=mutableListOf<ContactEntry>()
            try {
                val googleIds=if(googleContactsOnly()){
                    val ids=HashSet<Long>()
                    contentResolver.query(
                        ContactsContract.RawContacts.CONTENT_URI,
                        arrayOf(ContactsContract.RawContacts.CONTACT_ID),
                        "${ContactsContract.RawContacts.ACCOUNT_TYPE}=?",
                        arrayOf("com.google"),null
                    )?.use{cur->while(cur.moveToNext())ids.add(cur.getLong(0))}
                    ids
                }else null
                contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.CONTACT_ID,ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,ContactsContract.CommonDataKinds.Phone.NUMBER,ContactsContract.Contacts.PHOTO_THUMBNAIL_URI),
                    null,null,ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME+" COLLATE NOCASE")?.use{cur->
                    val seen=HashSet<Long>()
                    while(cur.moveToNext()){
                        val id=cur.getLong(0)
                        if(googleIds!=null&&!googleIds.contains(id))continue
                        val name=cur.getString(1)?.takeIf{it.isNotBlank()}?:"Unknown"
                        val num=cur.getString(2).orEmpty()
                        val photo=cur.getString(3)
                        if(!seen.add(id))continue
                        items.add(ContactEntry(id,name,num,photo))
                    }
                }
            } catch(_:Exception){ }
            // Samsung lists lettered names first and numeric/symbol names under
            // a trailing "#" section, so the alphabet starts at "A".
            items.sortWith(compareBy(
                { it.name.trim().firstOrNull()?.isLetter() == false },
                { it.name.lowercase(java.util.Locale.getDefault()) }
            ))
            // Samsung's contacts tab opens with a carousel of starred people.
            val favouriteNames=LinkedHashMap<String,String>()
            val favouritePhotos=HashMap<String,String?>()
            try{
                contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.CONTACT_ID,ContactsContract.CommonDataKinds.Phone.NUMBER,ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,ContactsContract.Contacts.PHOTO_THUMBNAIL_URI),
                    "${ContactsContract.Contacts.STARRED}=1",null,ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME+" COLLATE NOCASE")?.use{cur->
                    val seenContacts=HashSet<Long>()
                    while(cur.moveToNext()){
                        val cid=cur.getLong(0)
                        val num=cur.getString(1).orEmpty()
                        if(!seenContacts.add(cid))continue
                        if(num.isBlank()||favouriteNames.keys.any{digitsOnly(it)==digitsOnly(num)})continue
                        favouriteNames[num]=cur.getString(2)?.takeIf{it.isNotBlank()}?:"Unknown"
                        favouritePhotos[num]=cur.getString(3)
                    }
                }
            }catch(_:Exception){}
            try{
                getSharedPreferences("dialer",MODE_PRIVATE).all.forEach{(key,value)->
                    if(key.startsWith("fav_")&&value==true){
                        val num=key.removePrefix("fav_")
                        if(favouriteNames.keys.none{digitsOnly(it)==digitsOnly(num)}){
                            val match=items.firstOrNull{digitsOnly(it.number)==digitsOnly(num)}
                            favouriteNames[num]=match?.name?:"Unknown"
                            favouritePhotos[num]=match?.photo
                        }
                    }
                }
            }catch(_:Exception){}
            var profileName="";var profilePhoto:String?=null
            try{
                contentResolver.query(ContactsContract.Profile.CONTENT_URI,arrayOf(ContactsContract.Profile.DISPLAY_NAME,ContactsContract.Profile.PHOTO_THUMBNAIL_URI),null,null,null)?.use{cur->
                    if(cur.moveToFirst()){profileName=cur.getString(0).orEmpty();profilePhoto=cur.getString(1)}
                }
            }catch(_:Exception){}
            val snapshot=ContactsSnapshot(
                items,
                favouriteNames.entries.map{it.key to it.value},
                favouritePhotos,
                profileName,
                profilePhoto
            )
            runOnUiThread{
                // Drop stale results from an earlier query/typing burst.
                if(generation!=contactsLoadGeneration||tab!="Contacts"||!mainVisible)return@runOnUiThread
                contactsSnapshot=snapshot
                renderContactsSnapshot(snapshot,filter)
            }
        }.start()
    }
    private fun renderContactsSnapshot(snapshot:ContactsSnapshot,filter:String){
        val items=filterContacts(snapshot.items,filter)
        contactEntries=items;contactRenderIndex=0;contactRenderLetter="";contactCard=null
        collapseExpandedContactRow=null
        body.removeAllViews()
        if(snapshot.favourites.isNotEmpty())addFavouritesCarousel(snapshot.favourites,snapshot.favouritePhotos)
        addProfileRow(snapshot.profileName,snapshot.profilePhoto)
        addGroupsRow()
        if(items.isEmpty()){
            body.addView(label("No contacts found",15f,mutedInk).apply{gravity=Gravity.CENTER;setPadding(0,dp(40),0,0)})
        }else{
            appendContactRows(60)
        }
    }
    private fun filterContacts(items:List<ContactEntry>,filter:String):List<ContactEntry>{
        if(filter.isBlank())return items
        val filterT9=t9(filter)
        return items.filter{entry->"${entry.name} ${entry.number}".contains(filter,true)||t9(entry.name).contains(filterT9)||t9(entry.number).contains(filterT9)}
    }
    private fun digitsOnly(s:String):String=s.filter{it.isDigit()}
    private fun contactsCardBg():GradientDrawable=rounded(if(darkMode)0xff17171a.toInt() else Color.WHITE,20)
    private fun addContactsLabel(text:String,top:Int,star:Boolean=false){
        val row=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(18),0,dp(18),0)}
        val col=mutedInk
        if(star)row.addView(label("★",13f,col,false),LinearLayout.LayoutParams(-2,dp(20)).apply{rightMargin=dp(6)})
        row.addView(label(text,14f,col,true),LinearLayout.LayoutParams(-2,dp(20)))
        body.addView(row,LinearLayout.LayoutParams(-1,dp(24)).apply{topMargin=dp(top)})
    }
    private fun addFavouritesCarousel(items:List<Pair<String,String>>,photos:Map<String,String?>){
        addContactsLabel("Favorites",7,true)
        val strip=android.widget.HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false;clipToPadding=false;setPadding(dp(10),0,dp(10),0)}
        val track=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
        items.take(12).forEach{(num,name)->
            val card=FrameLayout(this).apply{
                background=rounded(if(darkMode)0xff2a2a2c.toInt() else 0xffdcdcdc.toInt(),14)
                clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND
                isClickable=true;contentDescription=name
                setOnClickListener{number=num;hideDialKeyboard();showCallChooser()}
            }
            val photo=photos[num]
            if(!photo.isNullOrBlank()){
                card.addView(ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;loadContactPhoto(this,Uri.parse(photo))},FrameLayout.LayoutParams(-1,-1))
            }else card.addView(label(name.trim().firstOrNull()?.uppercase()?.toString()?:"?",30f,accent,true).apply{gravity=Gravity.CENTER},FrameLayout.LayoutParams(-1,-1))
            val cap=label(name,14f,Color.WHITE,false).apply{
                gravity=Gravity.BOTTOM or Gravity.START;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END
                setPadding(dp(10),0,dp(10),dp(9))
                background=GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,intArrayOf(0xD9000000.toInt(),0x00000000))
            }
            card.addView(cap,FrameLayout.LayoutParams(-1,dp(48),Gravity.BOTTOM))
            track.addView(card,LinearLayout.LayoutParams(dp(114),dp(135)).apply{rightMargin=dp(10)})
        }
        strip.addView(track,android.view.ViewGroup.LayoutParams(-2,dp(135)))
        body.addView(strip,LinearLayout.LayoutParams(-1,dp(135)).apply{topMargin=dp(6)})
    }
    private fun addProfileRow(name:String,photo:String?){
        addContactsLabel("My profile",20)
        val card=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;background=contactsCardBg();setPadding(dp(18),0,dp(18),0);isClickable=true;contentDescription="My profile";setOnClickListener{openMyProfile()}}
        val avatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(if(darkMode)0xff35353a.toInt() else 0xffe3e3e3.toInt(),40));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND}
        if(!photo.isNullOrBlank())loadContactPhoto(avatar,Uri.parse(photo))
        if(avatar.drawable==null)card.addView(label(name.trim().firstOrNull()?.uppercase()?.toString()?:"?",15f,accent,true).apply{gravity=Gravity.CENTER;background=rounded(if(darkMode)0xff35353a.toInt() else 0xffe3e3e3.toInt(),40)},LinearLayout.LayoutParams(dp(36),dp(36)))
        else card.addView(avatar,LinearLayout.LayoutParams(dp(36),dp(36)))
        card.addView(label(name.ifBlank{"My profile"},16f,ink,false).apply{setPadding(dp(14),0,0,0);gravity=Gravity.CENTER_VERTICAL;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END},LinearLayout.LayoutParams(0,dp(53),1f))
        body.addView(card,LinearLayout.LayoutParams(-1,dp(53)).apply{setMargins(dp(10),dp(2),dp(10),0)})
    }
    private fun addGroupsRow(){
        body.addView(Space(this),LinearLayout.LayoutParams(1,dp(20)))
        val card=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;background=contactsCardBg();setPadding(dp(18),0,dp(18),0);isClickable=true;contentDescription="Groups";setOnClickListener{openGroups()}}
        card.addView(ImageView(this).apply{setImageResource(R.drawable.ic_nav_contacts);setColorFilter(mutedInk);setPadding(dp(8),dp(8),dp(8),dp(8));background=rounded(softSurface,40)},LinearLayout.LayoutParams(dp(36),dp(36)))
        card.addView(label("Groups",16f,ink,false).apply{setPadding(dp(14),0,0,0);gravity=Gravity.CENTER_VERTICAL},LinearLayout.LayoutParams(0,dp(53),1f))
        body.addView(card,LinearLayout.LayoutParams(-1,dp(53)).apply{setMargins(dp(10),0,dp(10),0)})
    }
    private fun openMyProfile(){
        try{startActivity(Intent(Intent.ACTION_VIEW,ContactsContract.Profile.CONTENT_URI))}
        catch(_:Exception){toast("Profile is not set up on this device")}
    }
    private fun openGroups(){
        try{startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("content://com.android.contacts/groups")))}
        catch(_:Exception){toast("Groups are managed by the system contacts app")}
    }
    private fun appendContactRows(count:Int){
        if(appendingContacts||tab!="Contacts"||!mainVisible||contactRenderIndex>=contactEntries.size)return
        appendingContacts=true
        try{
            var added=0
            while(contactRenderIndex<contactEntries.size&&added<count){
                val c=contactEntries[contactRenderIndex++]
                val letter=c.name.trim().firstOrNull()?.uppercaseChar()?.takeIf{it.isLetter()}?.toString()?:"#"
                if(letter!=contactRenderLetter){
                    contactRenderLetter=letter
                    val col=mutedInk
                    // Samsung's contact list runs edge to edge; the section
                    // letter sits 18dp from the screen edge (not inside a card).
                    body.addView(label(letter,13f,col,true).apply{gravity=Gravity.START;setPadding(dp(18),dp(13),0,dp(5))},LinearLayout.LayoutParams(-1,dp(37)))
                    val card=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(Color.TRANSPARENT)}
                    body.addView(card,LinearLayout.LayoutParams(-1,-2))
                    contactCard=card
                }
                val card=contactCard
                if(card==null){added++;continue}
                // Samsung insets the row divider to the text column (68dp).
                if(card.childCount>0)card.addView(View(this).apply{setBackgroundColor(divider)},LinearLayout.LayoutParams(-1,dp(1)).apply{leftMargin=dp(68)})
                card.addView(contactRowView(c),LinearLayout.LayoutParams(-1,android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
                added++
            }
        }finally{appendingContacts=false}
    }
    private fun contactRowView(c:ContactEntry):LinearLayout{
        val key="contact|${c.id}|${c.number}"
        val expanded=expandedContactKey==key
        val wrapper=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(Color.TRANSPARENT)}
        val item=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(if(expanded)dp(20) else dp(18),0,dp(18),0);setBackgroundColor(Color.TRANSPARENT)}
        // Samsung's expanded contact replaces the avatar with a larger name and
        // number, so it reads like the system Contacts quick-view.
        if(!expanded){
            val avatar=ImageView(this).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(if(darkMode)0xff35353a.toInt() else 0xffe3e3e3.toInt(),40));clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND;loadContactPhoto(this,c.photo?.let{Uri.parse(it)})}
            if(avatar.drawable==null)item.addView(label(c.name.trim().firstOrNull()?.uppercase()?:"?",14f,accent,true).apply{gravity=Gravity.CENTER;background=rounded(if(darkMode)0xff35353a.toInt() else 0xffe3e3e3.toInt(),40)},LinearLayout.LayoutParams(dp(36),dp(36)))
            else item.addView(avatar,LinearLayout.LayoutParams(dp(36),dp(36)))
        }
        val detail=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(if(expanded)0 else dp(14),0,dp(4),0)}
        detail.addView(label(c.name,if(expanded)21f else 17f,ink,false).apply{gravity=Gravity.START;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END},LinearLayout.LayoutParams(-1,dp(26)))
        if(expanded)detail.addView(label("Mobile ${c.number}",12f,if(darkMode)0xffa8a8ac.toInt() else 0xff66666a.toInt(),false).apply{gravity=Gravity.START;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END},LinearLayout.LayoutParams(-1,dp(22)))
        item.addView(detail,LinearLayout.LayoutParams(0,if(expanded)dp(76) else dp(53),1f))
        val swipeLayer=FrameLayout(this)
        val revealBg=View(this).apply{background=rounded(0xff11a85f.toInt(),16);alpha=0f}
        val revealIcon=ImageView(this).apply{
            setImageResource(R.drawable.phone_logs_ic_expand_call)
            imageTintList=ColorStateList.valueOf(Color.WHITE);scaleType=ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(3),dp(3),dp(3),dp(3));alpha=0f
        }
        val revealLabel=TextView(this).apply{
            text="Call";textSize=sp(17f);setTextColor(0xfffafaff.toInt());typeface=brandTypeface;alpha=0f
        }
        swipeLayer.addView(revealBg,FrameLayout.LayoutParams(-1,-1))
        swipeLayer.addView(revealIcon,FrameLayout.LayoutParams(dp(30),dp(30),Gravity.CENTER_VERTICAL or Gravity.START).apply{leftMargin=dp(17)})
        swipeLayer.addView(revealLabel,FrameLayout.LayoutParams(-2,dp(30),Gravity.CENTER_VERTICAL or Gravity.START).apply{leftMargin=dp(53)})
        swipeLayer.addView(item,FrameLayout.LayoutParams(-1,-1))
        // Samsung expands a tapped contact inline instead of opening a new
        // screen. The persistent long-press menu keeps the extended workflow.
        item.setOnClickListener{
            if(expandedContactKey==key){
                // This row is already open: collapse it in place through the
                // installed callback so the contact list is never re-queried.
                if(collapseExpandedContactRow!=null)collapseExpandedContactRow!!.invoke() else { expandedContactKey=null;showMain() }
                renderedScreenKey=""
                return@setOnClickListener
            }
            // Close any other open row first (also without a rebuild).
            collapseExpandedContactRow?.invoke()
            expandedContactKey=key
            val parent=wrapper.parent as? android.view.ViewGroup
            val idx=parent?.indexOfChild(wrapper) ?: -1
            if(parent!=null&&idx>=0){
                val params=wrapper.layoutParams
                parent.removeViewAt(idx)
                val fresh=contactRowView(c)
                parent.addView(fresh,idx,params)
                animateCardReveal(fresh)
                // Keep the render marker in sync: the cached body now carries
                // this expanded row, so tab switches can reuse it as-is.
                renderedExpandedContactKey=expandedContactKey
                collapseExpandedContactRow={
                    val p=fresh.parent as? android.view.ViewGroup
                    val i=p?.indexOfChild(fresh) ?: -1
                    if(p!=null&&i>=0){
                        // Clear state BEFORE rebuilding the row, otherwise the
                        // replacement would render expanded again and never close.
                        if(expandedContactKey==key)expandedContactKey=null
                        p.removeViewAt(i)
                        val collapsed=contactRowView(c)
                        p.addView(collapsed,i,params)
                        animateCardReveal(collapsed)
                        renderedExpandedContactKey=expandedContactKey
                    }
                    collapseExpandedContactRow=null
                }
                renderedScreenKey=""
            }else showMain()
        }
        attachContactSwipe(item,swipeLayer,revealBg,revealIcon,revealLabel,c.number){contactActions(c.id,c.name,c.number)}
        wrapper.addView(swipeLayer,LinearLayout.LayoutParams(-1,if(expanded)dp(76) else dp(53)))
        val quick=samsungQuickActions(listOf(
            Triple(R.drawable.b5_cover_phone_logs_ic_sent,"Call",0xff11a85f.toInt()),
            Triple(R.drawable.b5_cover_phone_logs_ic_sent_msg,"Message",0xff31a5f3.toInt()),
            Triple(R.drawable.contacts_detail_ic_vcall,"Video call",0xff11a85f.toInt()),
            Triple(R.drawable.call_history_add_tag,"Details",mutedInk)
        )){action->when(action){
            "Message"->openSms(c.number)
            "Video call"->toast("Video calling is not available in ShTalk")
            "Details"->chooseContactNumber(c.id,c.name,c.number)
            else->{number=c.number;showCallChooser()}
        }}
        quick.visibility=if(expanded)View.VISIBLE else View.GONE
        wrapper.addView(quick,LinearLayout.LayoutParams(-1,dp(86)))
        return wrapper
    }
    private fun attachContactSwipe(
        row:View,layer:FrameLayout,revealBg:View,revealIcon:ImageView,revealLabel:TextView,phone:String,
        onLongPress:()->Unit
    ){
        var downX=0f
        var downY=0f
        var dragging=false
        var hapticFired=false
        val longPressHandler=Handler(Looper.getMainLooper())
        var longPressCancelled=false
        val longPressAction=Runnable{if(!longPressCancelled)onLongPress()}
        row.isLongClickable=false
        row.setOnTouchListener{view,event->
            // Any extra finger cancels the pending long press immediately.
            if(event.pointerCount>1||event.actionMasked==android.view.MotionEvent.ACTION_POINTER_DOWN||event.actionMasked==android.view.MotionEvent.ACTION_POINTER_UP){
                longPressCancelled=true;longPressHandler.removeCallbacks(longPressAction)
                rowSwipeGestureActive=false
            }
            when(event.action){
                android.view.MotionEvent.ACTION_DOWN->{
                    downX=event.rawX;downY=event.rawY;dragging=false;hapticFired=false
                    // Hard requirement: fire only if the finger never moves.
                    longPressCancelled=false
                    rowSwipeGestureActive=true
                    longPressHandler.postDelayed(longPressAction,android.view.ViewConfiguration.getLongPressTimeout().toLong())
                    
                    // Samsung 1:1 contact tap scale animation
                    view.animate().cancel()
                    view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(50).setInterpolator(android.view.animation.AccelerateDecelerateInterpolator()).start()
                    
                    false
                }
                android.view.MotionEvent.ACTION_MOVE->{
                    if(event.rawX!=downX||event.rawY!=downY){longPressCancelled=true;longPressHandler.removeCallbacks(longPressAction)}
                    val dx=event.rawX-downX
                    val dy=event.rawY-downY
                    
                    if(kotlin.math.abs(dx)>dp(8)||kotlin.math.abs(dy)>dp(8)){
                        view.animate().cancel()
                        view.animate().scaleX(1f).scaleY(1f).setDuration(250).setInterpolator(samsungSwipeInterpolator).start()
                    }
                    if(kotlin.math.abs(dx)>dp(8)&&kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.2f){
                        dragging=true
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        val clamped=dx.coerceIn(-dp(120).toFloat(),dp(120).toFloat())
                        val progress=(kotlin.math.abs(clamped)/dp(120).toFloat()).coerceIn(0f,1f)
                        if(progress>=1f&&!hapticFired){view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);hapticFired=true}
                        else if(progress<0.9f)hapticFired=false
                        view.translationX=clamped;view.alpha=1f-progress
                        revealBg.alpha=progress;revealIcon.alpha=progress;revealLabel.alpha=progress
                        val iconLp=revealIcon.layoutParams as FrameLayout.LayoutParams
                        val labelLp=revealLabel.layoutParams as FrameLayout.LayoutParams
                        if(clamped>=0f){
                            iconLp.gravity=Gravity.CENTER_VERTICAL or Gravity.START;iconLp.leftMargin=dp(17);iconLp.rightMargin=0
                            labelLp.gravity=Gravity.CENTER_VERTICAL or Gravity.START;labelLp.leftMargin=dp(53);labelLp.rightMargin=0
                        }else{
                            iconLp.gravity=Gravity.CENTER_VERTICAL or Gravity.END;iconLp.leftMargin=0;iconLp.rightMargin=dp(17)
                            labelLp.gravity=Gravity.CENTER_VERTICAL or Gravity.END;labelLp.leftMargin=0;labelLp.rightMargin=dp(53)
                        }
                        revealIcon.layoutParams=iconLp;revealLabel.layoutParams=labelLp
                        true
                    }else false
                }
                android.view.MotionEvent.ACTION_UP->{
                    view.animate().cancel()
                    view.animate().scaleX(1f).scaleY(1f).setDuration(250L).setInterpolator(samsungSwipeInterpolator).start()
                    
                    longPressCancelled=true;longPressHandler.removeCallbacks(longPressAction)
                    rowSwipeGestureActive=false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if(!dragging)return@setOnTouchListener false
                    val dx=event.rawX-downX;val dy=event.rawY-downY
                    val accepted=kotlin.math.abs(dx)>dp(60)&&kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.2f
                    val duration=if(accepted)100L else 250L
                    view.animate().translationX(0f).alpha(1f).setDuration(duration).setInterpolator(samsungSwipeInterpolator).start()
                    revealBg.animate().alpha(0f).setDuration(duration).setInterpolator(samsungSwipeInterpolator).start()
                    revealIcon.animate().alpha(0f).setDuration(duration).setInterpolator(samsungSwipeInterpolator).start()
                    revealLabel.animate().alpha(0f).setDuration(duration).setInterpolator(samsungSwipeInterpolator).start()
                    if(accepted){
                        number=phone
                        view.postDelayed({performSwipeCall(phone,dx>0)},100L)
                    }else view.performClick()
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL->{
                    view.animate().cancel()
                    view.animate().scaleX(1f).scaleY(1f).setDuration(250L).setInterpolator(samsungSwipeInterpolator).start()
                    
                    longPressCancelled=true;longPressHandler.removeCallbacks(longPressAction)
                    rowSwipeGestureActive=false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    view.animate().translationX(0f).alpha(1f).setDuration(250L).setInterpolator(samsungSwipeInterpolator).start()
                    revealBg.animate().alpha(0f).setDuration(250L).setInterpolator(samsungSwipeInterpolator).start()
                    revealIcon.animate().alpha(0f).setDuration(250L).setInterpolator(samsungSwipeInterpolator).start()
                    revealLabel.animate().alpha(0f).setDuration(250L).setInterpolator(samsungSwipeInterpolator).start()
                    dragging=false
                    true
                }
                else->dragging
            }
        }
    }
    private fun toast(s:String){ Toast.makeText(this,s,Toast.LENGTH_LONG).show() }
    private fun shareRecording(file:java.io.File){
        android.app.AlertDialog.Builder(this)
            .setTitle("Share call recording?")
            .setMessage("This audio may contain private conversation. Continue to choose an app to share it?")
            .setPositiveButton("Continue"){_,_->
                try{
                    val uri=FileProvider.getUriForFile(this,"${packageName}.fileprovider",file)
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply{type="audio/*";putExtra(Intent.EXTRA_STREAM,uri);addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)},"Share recording"))
                }catch(_:Exception){toast("Could not share recording")}
            }.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }
    private fun exportSettingsBackup(){
        try{
            val names=listOf("ui","dialer","sim_calls","dialer_gestures","contact_filters","sms_templates","recording_settings")
            val root=JSONObject().apply{
                put("format","shtalk-settings-v1")
                put("createdAt",System.currentTimeMillis())
                names.forEach{name->
                    val out=JSONObject()
                    getSharedPreferences(name,MODE_PRIVATE).all.forEach{(key,value)->
                        when(value){is String->out.put(key,value);is Boolean->out.put(key,value);is Int->out.put(key,value);is Long->out.put(key,value);is Float->out.put(key,value);is Set<*>->out.put(key,JSONArray(value.toList()))}
                    }
                    put(name,out)
                }
            }
            val file=File(cacheDir,"shtalk-settings-${System.currentTimeMillis()}.json")
            file.writeText(root.toString(2))
            val uri=FileProvider.getUriForFile(this,"${packageName}.fileprovider",file)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply{type="application/json";putExtra(Intent.EXTRA_STREAM,uri);addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)},"Export ShTalk settings"))
        }catch(_:Exception){toast("Could not export settings")}
    }
    private fun hideDialKeyboard(){
        (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(window.decorView.windowToken,0)
        window.decorView.clearFocus()
    }
    private fun showAddContact(){
        navigationToken++
        if(inSipCallScreen) leaveSipCallScreen()
        addContactReturnTab=tab
        mainVisible=false;contactDetailOpen=false
        val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(18),statusInsetPx()+dp(8),dp(18),navigationInsetPx()+dp(16));setBackgroundColor(page)}
        val head=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        head.addView(button("‹",Color.TRANSPARENT,ink){onBackPressed()},LinearLayout.LayoutParams(dp(48),dp(44)))
        head.addView(label("ShTalk",16f,ink,true).apply{typeface=brandTypeface;gravity=Gravity.CENTER_VERTICAL},LinearLayout.LayoutParams(0,dp(44),1f))
        head.addView(vectorButton(R.drawable.sesl_ic_menu_overflow_light,"More options",null),LinearLayout.LayoutParams(dp(40),dp(44)));root.addView(head)
        root.addView(label("Add Contact",16f,ink,true).apply{gravity=Gravity.START;setPadding(dp(8),dp(14),0,dp(8))},LinearLayout.LayoutParams(-1,dp(48)))
        val name=EditText(this).apply{hint="Name";textSize=sp(14f);setTextColor(ink);setHintTextColor(mutedInk);background=rounded(surface,12);setSingleLine(true);setPadding(dp(12),0,dp(12),0)}
        val phone=EditText(this).apply{hint="Number";if(number.isNotBlank())setText(number);textSize=sp(14f);setTextColor(ink);setHintTextColor(mutedInk);background=rounded(surface,12);inputType=android.text.InputType.TYPE_CLASS_PHONE;setSingleLine(true);setPadding(dp(12),0,dp(12),0)}
        val email=EditText(this).apply{hint="Email";textSize=sp(14f);setTextColor(ink);setHintTextColor(mutedInk);background=rounded(surface,12);setSingleLine(true);setPadding(dp(12),0,dp(12),0)}
        listOf(name,phone,email).forEach{root.addView(it,LinearLayout.LayoutParams(-1,dp(42)).apply{bottomMargin=dp(8)})}
        root.addView(button("Save",blue,Color.WHITE){val n=name.text.toString().trim();val p=phone.text.toString().trim();val e=email.text.toString().trim();if(n.isBlank()||p.isBlank()){toast("Name and number are required");return@button};if(checkSelfPermission(Manifest.permission.WRITE_CONTACTS)!=PackageManager.PERMISSION_GRANTED){pendingContact=Triple(n,p,e);requestPermissions(arrayOf(Manifest.permission.WRITE_CONTACTS),14);return@button};saveContact(n,p,e)},LinearLayout.LayoutParams(dp(86),dp(42)).apply{gravity=Gravity.END;topMargin=dp(8)})
        setContentView(root);enter(root)
    }
    private fun saveContact(name:String,phone:String,email:String){
        try{
            val raw=contentResolver.insert(ContactsContract.RawContacts.CONTENT_URI,ContentValues())
            val id=raw?.lastPathSegment?.toLongOrNull()
            if(id==null){toast("Could not save contact");return}
            contentResolver.insert(ContactsContract.Data.CONTENT_URI,ContentValues().apply{put(ContactsContract.Data.RAW_CONTACT_ID,id);put(ContactsContract.Data.MIMETYPE,ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE);put(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,name)})
            contentResolver.insert(ContactsContract.Data.CONTENT_URI,ContentValues().apply{put(ContactsContract.Data.RAW_CONTACT_ID,id);put(ContactsContract.Data.MIMETYPE,ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE);put(ContactsContract.CommonDataKinds.Phone.NUMBER,phone);put(ContactsContract.CommonDataKinds.Phone.TYPE,ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)})
            if(email.isNotBlank())contentResolver.insert(ContactsContract.Data.CONTENT_URI,ContentValues().apply{put(ContactsContract.Data.RAW_CONTACT_ID,id);put(ContactsContract.Data.MIMETYPE,ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE);put(ContactsContract.CommonDataKinds.Email.ADDRESS,email);put(ContactsContract.CommonDataKinds.Email.TYPE,ContactsContract.CommonDataKinds.Email.TYPE_HOME)})
            toast("Contact saved");clearContactCaches();contactsBodyCache=null;renderedScreenKey="";showContacts()
        }catch(_:Exception){toast("Could not save contact")}
    }
    private fun chooseContactNumber(contactId:Long,name:String,fallback:String){
        val nums=mutableListOf<String>();try{contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),"${ContactsContract.CommonDataKinds.Phone.CONTACT_ID}=?",arrayOf(contactId.toString()),null)?.use{while(it.moveToNext())it.getString(0)?.let{n->if(n !in nums)nums.add(n)}}}catch(_:Exception){}
        if(nums.size<=1){showContactDetails(contactId,name,nums.firstOrNull()?:fallback);return}
        android.app.AlertDialog.Builder(this).setTitle(name).setItems(nums.toTypedArray()){_,which->showContactDetails(contactId,name,nums[which])}.show().also{styleHistoryDialog(it)}
    }
    private fun showContactDetails(contactId:Long,name:String,phone:String){
        // This detail screen draws into the shared body, so the cached Contacts
        // view must be rebuilt when the user backs out of it.
        hideDialKeyboard();contactsBodyCache=null;renderedScreenKey="";contactDetailOpen=true
        body.removeAllViews()
        body.addView(button("‹  Contacts",Color.TRANSPARENT,blue){showContacts()},LinearLayout.LayoutParams(-1,dp(48)))
        body.addView(Space(this),LinearLayout.LayoutParams(1,dp(20)))
        body.addView(label(name.trim().firstOrNull()?.uppercase()?:"?",30f,accent,true).apply{background=rounded(softSurface,50)},LinearLayout.LayoutParams(dp(88),dp(88)))
        body.addView(label(name,26f,ink,true),LinearLayout.LayoutParams(-1,dp(54)))
        body.addView(label(phone,16f,mutedInk),LinearLayout.LayoutParams(-1,dp(38)))
        body.addView(Space(this),LinearLayout.LayoutParams(1,dp(18)))
        val calls=row()
        fun callAction(icon:Int,text:String,bg:Int,click:()->Unit)=LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;background=rounded(bg,16)
            setOnClickListener{click()}
            addView(vectorButton(icon,text,null,28,false),LinearLayout.LayoutParams(dp(28),dp(28)))
            addView(label(text,13f,accent,true))
        }
        calls.addView(callAction(R.drawable.contacts_drawer_ic_sim,"SIM",softSurface){number=phone;callSim()},LinearLayout.LayoutParams(0,dp(54),1f).apply{rightMargin=dp(5)})
        calls.addView(callAction(R.drawable.contacts_detail_ic_vcall,"SIP",softSurface){number=phone;startSipCall(phone)},LinearLayout.LayoutParams(0,dp(54),1f).apply{leftMargin=dp(5)})
        body.addView(calls,LinearLayout.LayoutParams(-1,dp(58)))
        val edit=button("Edit contact",softSurface,ink){try{val uri=ContactsContract.Contacts.CONTENT_URI.buildUpon().appendPath(contactId.toString()).build();startActivity(Intent(Intent.ACTION_EDIT,uri))}catch(_:Exception){toast("Contact editor unavailable")}}
        val editLp=LinearLayout.LayoutParams(-1,dp(52));editLp.topMargin=dp(12);body.addView(edit,editLp)
        enter(body.getChildAt(1),0f,20);enter(body.getChildAt(2),0f,50)
    }
    private fun showT9Matches(target:LinearLayout){
        target.removeAllViews()
        if(number.isBlank()||checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED)return
        val query=number
        val generation=++t9SearchGeneration
        pendingT9Search?.let(t9Handler::removeCallbacks)
        val task=Runnable {
            Thread({
                val rows=ArrayList<T9Contact>()
                try {
                    contentResolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,ContactsContract.CommonDataKinds.Phone.NUMBER,ContactsContract.Contacts.PHOTO_THUMBNAIL_URI),
                        null,null,"${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE"
                    )?.use{c->
                        val queryT9=t9(query)
                        val queryDigits=query.filter{it.isDigit()}
                        while(c.moveToNext()&&rows.size<40){
                            val name=c.getString(0)?.takeIf{it.isNotBlank()}?:continue
                            val phone=c.getString(1)?.takeIf{it.isNotBlank()}?:continue
                            val digits=phone.filter{it.isDigit()}
                            if(!t9(name).contains(queryT9)&&!digits.contains(queryDigits))continue
                            rows.add(T9Contact(name,phone,digits,c.getString(2)))
                        }
                    }
                }catch(_:Exception){}
                // The Contacts provider can briefly return an empty cursor
                // while its process is warming or after a tab recreation.
                // Reuse the already-loaded Contacts cache so T9 never appears
                // blank during that window.
                if(rows.isEmpty()){
                    val queryT9=t9(query); val queryDigits=query.filter{it.isDigit()}
                    contactEntries.asSequence()
                        .filter{t9(it.name).contains(queryT9)||it.number.filter(Char::isDigit).contains(queryDigits)}
                        .take(40)
                        .forEach{rows.add(T9Contact(it.name,it.number,it.number.filter(Char::isDigit),it.photo))}
                }
                runOnUiThread{
                    if(generation!=t9SearchGeneration||query!=number||keypadT9View!==target)return@runOnUiThread
                    val wasEmpty = target.childCount == 0
                    renderT9Matches(target,rows)
                    if (wasEmpty && rows.isNotEmpty()) {
                        // Samsung T9 expansion reveal animation
                        target.translationY = -dp(50).toFloat()
                        target.alpha = 0f
                        target.animate().translationY(0f).alpha(1f).setDuration(250).setInterpolator(samsungSwipeInterpolator).start()
                    }
                }
            },"ShTalkT9Search").start()
        }
        pendingT9Search=task
        t9Handler.postDelayed(task,100)
    }

    private fun renderT9Matches(target:LinearLayout,rows:List<T9Contact>){
        target.removeAllViews()
        val matches=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        val resultScroll=android.widget.ScrollView(this).apply{
            isVerticalScrollBarEnabled=false
            clipToPadding=false
            addView(matches,android.view.ViewGroup.LayoutParams(-1,-2))
            var lastY=0f
            setOnTouchListener{view,event->
                when(event.action){
                    android.view.MotionEvent.ACTION_DOWN->{
                        lastY=event.y
                        view.parent?.requestDisallowInterceptTouchEvent(canScrollVertically(1)||canScrollVertically(-1))
                        false
                    }
                    android.view.MotionEvent.ACTION_MOVE->{
                        val dy=lastY-event.y
                        val canScroll=if(dy>0)canScrollVertically(1) else if(dy<0)canScrollVertically(-1) else false
                        view.parent?.requestDisallowInterceptTouchEvent(canScroll)
                        lastY=event.y
                        false
                    }
                    android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL->{
                        view.parent?.requestDisallowInterceptTouchEvent(false);false
                    }
                    else->false
                }
            }
        }
        target.addView(resultScroll,LinearLayout.LayoutParams(-1,-1))
        rows.forEach{(name,phone,digits,photo)->
                    val item=LinearLayout(this).apply{
                        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                        setPadding(dp(8),0,dp(8),0);isClickable=true;isFocusable=true
                        contentDescription="Call $name ${formatPhoneForDisplay(phone)}"
                        setOnClickListener{
                            number=normalizeSipTarget(phone) ?: phone
                            renderedScreenKey="";showMain()
                        }
                    }
                    val avatar=ImageView(this).apply{
                        scaleType=ImageView.ScaleType.CENTER_CROP;setBackground(rounded(softSurface,40))
                        clipToOutline=true;outlineProvider=ViewOutlineProvider.BACKGROUND
                        loadContactPhoto(this,photo?.takeIf{it.isNotBlank()}?.let(Uri::parse))
                    }
                    if(avatar.drawable==null)item.addView(label(name.trim().firstOrNull()?.uppercase()?:"?",13f,accent,true).apply{
                        gravity=Gravity.CENTER;background=rounded(softSurface,40)
                    },LinearLayout.LayoutParams(dp(32),dp(32)))
                    else item.addView(avatar,LinearLayout.LayoutParams(dp(32),dp(32)))
                    val info=LinearLayout(this).apply{
                        orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(12),0,0,0)
                    }
                    info.addView(label(name,13f,ink,true).apply{gravity=Gravity.START})
                    info.addView(label(formatPhoneForDisplay(phone),11f,mutedInk).apply{gravity=Gravity.START})
                    item.addView(info,LinearLayout.LayoutParams(0,dp(44),1f))
                    // T9 results get the same Samsung-style swipe-to-call as
                    // Contacts/Recents. The raw phone is passed to the gesture
                    // (never the truncated digits used to fill the dialpad).
                    val swipeLayer=FrameLayout(this)
                    val revealBg=View(this).apply{background=rounded(0xff11a85f.toInt(),16);alpha=0f}
                    val revealIcon=ImageView(this).apply{
                        setImageResource(R.drawable.phone_keypad_ic_call)
                        imageTintList=ColorStateList.valueOf(Color.WHITE);scaleType=ImageView.ScaleType.CENTER_INSIDE
                        setPadding(dp(3),dp(3),dp(3),dp(3));alpha=0f
                    }
                    val revealLabel=label("Call",17f,0xfffafaff.toInt(),true).apply{alpha=0f}
                    swipeLayer.addView(revealBg,FrameLayout.LayoutParams(-1,-1))
                    swipeLayer.addView(revealIcon,FrameLayout.LayoutParams(dp(30),dp(30),Gravity.CENTER_VERTICAL or Gravity.START).apply{leftMargin=dp(17)})
                    swipeLayer.addView(revealLabel,FrameLayout.LayoutParams(-2,dp(30),Gravity.CENTER_VERTICAL or Gravity.START).apply{leftMargin=dp(53)})
                    swipeLayer.addView(item,FrameLayout.LayoutParams(-1,-1))
                    attachContactSwipe(item,swipeLayer,revealBg,revealIcon,revealLabel,phone){}
                    matches.addView(swipeLayer,LinearLayout.LayoutParams(-1,dp(48)))
        }
    }
    private fun t9(value:String):String { val map="22233344455566677778889999";return value.lowercase().mapNotNull{c->when{c.isDigit()->c;c in 'a'..'z'->map[c-'a'];else->null}}.joinToString("") }
    private fun showFavoritesContent(){
        val p=getSharedPreferences("dialer",MODE_PRIVATE);var any=false
        for(i in 1..9){val n=p.getString("speed_$i",null)?:continue;any=true;body.addView(button("$i   $n",surface,ink){number=n;tab="Keypad";showMain()},LinearLayout.LayoutParams(-1,dp(54)))}
        try{contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,ContactsContract.CommonDataKinds.Phone.NUMBER,ContactsContract.Contacts.STARRED),"${ContactsContract.Contacts.STARRED}=1",null,ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME+" COLLATE NOCASE")?.use{c->val seen=HashSet<String>();while(c.moveToNext()){val n=c.getString(0).orEmpty();val phone=c.getString(1).orEmpty();if(phone.isNotBlank()&&seen.add(phone)){any=true;body.addView(button("★  $n\n$phone",surface,ink){number=phone;tab="Keypad";showMain()},LinearLayout.LayoutParams(-1,dp(64)))}}}}catch(_:Exception){}
        p.all.filter{it.key.startsWith("fav_")&&it.value==true}.forEach{any=true;val n=it.key.removePrefix("fav_");body.addView(button("★   $n",surface,ink){number=n;tab="Keypad";showMain()},LinearLayout.LayoutParams(-1,dp(54)))}
        if(!any)body.addView(label("Long-press a contact to add a favourite or speed dial",15f,mutedInk))
    }
    private fun confirmDeleteHistoryFor(phone:String){
        val normalized=normalizeSipTarget(phone)?:phone
        val name=contactNameFor(normalized)?:normalized
        android.app.AlertDialog.Builder(this)
            .setTitle("Delete call history?")
            .setMessage("Delete all call history for $name?")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Delete"){_,_->deleteHistoryFor(normalized)}
            .show().also{styleHistoryDialog(it)}
    }
    private fun deleteHistoryFor(phone:String){
        val normalized=normalizeSipTarget(phone)?:phone
        if(checkSelfPermission(Manifest.permission.WRITE_CALL_LOG)!=PackageManager.PERMISSION_GRANTED){
            pendingHistoryDelete=normalized
            requestPermissions(arrayOf(Manifest.permission.WRITE_CALL_LOG),19)
            return
        }
        var deleted=0
        try{
            val ids=mutableListOf<String>()
            contentResolver.query(CallLog.Calls.CONTENT_URI,arrayOf(CallLog.Calls._ID,CallLog.Calls.NUMBER),null,null,null)?.use{c->
                while(c.moveToNext()){
                    val raw=c.getString(1).orEmpty()
                    if((normalizeSipTarget(raw)?:raw)==normalized)ids.add(c.getString(0))
                }
            }
            ids.forEach{id->deleted+=contentResolver.delete(CallLog.Calls.CONTENT_URI,"${CallLog.Calls._ID}=?",arrayOf(id))}
        }catch(_:Exception){}
        val prefs=getSharedPreferences("sip_recents",MODE_PRIVATE)
        val calls=prefs.getStringSet("calls",emptySet())?.toMutableSet()?:mutableSetOf()
        val removed=calls.filter{r->val p=r.split('|');val raw=p.firstOrNull().orEmpty();(normalizeSipTarget(raw)?:raw)==normalized}
        if(removed.isNotEmpty()){
            removed.forEach{calls.remove(it)}
            deleted+=removed.size
            prefs.edit().putStringSet("calls",calls).apply()
        }
        recentsBodyCache=null;renderedScreenKey=""
        toast(if(deleted>0)"Deleted $deleted call log(s)" else "No call history found")
        if(tab=="Recents"){mainVisible=true;showMain()}
    }
    private fun runDetailQuickAction(title:String,phone:String){
        val name=contactNameFor(phone)
        when(title){
            "Favorites","Favourite","Favorite"->toggleFavorite(phone,name)
            "Share"->shareNumber(name,phone)
            "Block"->openBlockSettings(phone)
            "Delete"->confirmDeleteHistoryFor(phone)
        }
    }
    private fun toggleFavorite(phone:String,name:String?){
        val prefs=getSharedPreferences("dialer",MODE_PRIVATE);val key="fav_$phone"
        val on=!prefs.getBoolean(key,false)
        prefs.edit().putBoolean(key,on).apply()
        contactsBodyCache=null;renderedScreenKey=""
        toast((name?:phone)+(if(on) " added to favourites" else " removed from favourites"))
    }
    private fun shareNumber(name:String?,phone:String){
        val text=name?.takeIf{it.isNotBlank()&&it!=phone}?.let{"$it\n$phone"}?:phone
        try{
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply{type="text/plain";putExtra(Intent.EXTRA_TEXT,text)},"Share contact"))
        }catch(_:Exception){toast("No app available to share this contact")}
    }
    private fun openBlockSettings(phone:String){
        android.app.AlertDialog.Builder(this).setTitle(if(phone.isBlank())"Block number" else "Block $phone")
            .setMessage("Android only lets the default Phone app block callers. You can block this number in the system Phone app's blocked-numbers settings.")
            .setPositiveButton("Open settings"){_,_->
                try{startActivity(Intent("android.settings.BLOCKED_NUMBERS_SETTINGS"))}
                catch(_:Exception){
                    try{startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:com.samsung.android.dialer")))}
                    catch(_:Exception){toast("Blocked-numbers settings unavailable")}
                }
            }.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }
    private fun openSms(phone:String){ showSmsComposer(phone) }
    /** Opens the WhatsApp chat for this number. Keeps the local 01… form but
     *  adds the 88 country code when WhatsApp expects an international number. */
    private fun openWhatsApp(phone:String){
        val digits=phone.filter(Char::isDigit)
        if(digits.isBlank()){toast("No number for WhatsApp");return}
        val intl=when{
            digits.startsWith("880")->digits
            digits.startsWith("0")&&digits.length==11->"88$digits"
            digits.length==10&&digits.startsWith("1")->"880$digits"
            else->digits
        }
        val appIntent=Intent(Intent.ACTION_VIEW,Uri.parse("whatsapp://send?phone=$intl")).apply{
            setPackage("com.whatsapp")
        }
        try{startActivity(appIntent);return}catch(_:Exception){}
        try{
            startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://wa.me/$intl")))
        }catch(_:Exception){toast("WhatsApp is not installed")}
    }

    private fun closeSmsComposer(){
        smsComposerOpen=false
        // Never leave a background network callback holding a latch that would
        // disable balance refresh or sending after this screen is gone.
        smsBalanceLoading=false
        smsSending=false
        smsBalanceRequestToken++
        smsSendRequestToken++
        hideDialKeyboard()
        smsBalanceView=null
        smsThreadView=null
        smsThreadScroll=null
        smsEmptyView=null
        smsComposeInput=null
        smsSendIcon=null
        smsBubbles.clear()
        mainVisible=true
        tab=smsReturnTab?:"Keypad"
        smsReturnTab=null
        renderedScreenKey=""
        recentsBodyCache=null
        contactsBodyCache=null
        showMain()
    }

    // Wallet rates supplied by the provider. The in-call screen only reports
    // call balance/minutes; SMS estimates belong in the SMS composer.
    private val callRatePerMinute = 0.40
    private val smsRatePerMessage = 0.45

    /** Accepts plain numbers, thousands separators and provider text like
     *  "BDT 1,250.50" or "Available balance 1250.50 BDT". */
    private fun amountValue(raw:String?):Double?{
        if(raw.isNullOrBlank())return null
        val match=Regex("""[0-9][0-9,]*(?:\.[0-9]{1,2})?""").find(raw) ?: return null
        val value=match.value.replace(",","").toDoubleOrNull() ?: return null
        return if(value.isFinite()&&value>=0)value else null
    }

    private fun money(amount:Double):String=
        java.lang.String.format(java.util.Locale.getDefault(),"%.2f",amount)

    private fun formatCallBalance(raw:String?):String{
        val amount=amountValue(raw) ?: return "Balance: checking…"
        val minutes=Math.floor(amount/callRatePerMinute).toLong()
        // Call screen shows only the call wallet; SMS balance/rate stays in SMS.
        return "Balance: ${money(amount)} ৳\n~$minutes min left"
    }

    private fun formatSmsBalance(raw:String):String{
        val amount=amountValue(raw) ?: return "Balance: $raw ৳"
        val sms=Math.floor(amount/smsRatePerMessage).toLong()
        return "Balance: ${money(amount)} ৳ · ~$sms SMS"
    }

    private fun smsChatBackground()=if(darkMode)Color.rgb(1,1,2) else Color.rgb(250,250,252)

    /** Canonical per-recipient key so "017…" and "+88017…" share one thread. */
    private fun smsLogKey(phone:String)="sms_"+SmsApi.normalizeMobile(phone).filter{it.isDigit()}

    /** Old builds stored either local 11-digit or canonical 13-digit keys. Try
     *  every known form and migrate the first hit to the canonical key. */
    private fun smsLogKeyCandidates(phone:String):List<String>{
        val digits=phone.filter{it.isDigit()}
        val canonical=SmsApi.normalizeMobile(phone).filter{it.isDigit()}
        val keys=linkedSetOf<String>()
        keys.add("sms_$canonical")
        keys.add("sms_$digits")
        if(canonical.length==13&&canonical.startsWith("880"))keys.add("sms_0"+canonical.drop(3))
        if(digits.length>11)keys.add("sms_"+digits.takeLast(11))
        if(digits.length>10)keys.add("sms_"+digits.takeLast(10))
        return keys.toList()
    }

    /** Show Bangladeshi numbers in the familiar 01xxxxxxxx form in the UI while
     *  keeping the canonical 880… form for storage. */
    private fun displaySmsPhone(raw:String):String{
        val digits=SmsApi.normalizeMobile(raw).filter{it.isDigit()}
        return if(digits.length==13&&digits.startsWith("880"))"0"+digits.drop(3) else raw
    }

    private fun saveSmsLog(phone:String,entries:List<SmsLogEntry>){
        val arr=JSONArray()
        entries.takeLast(200).forEach{e->
            arr.put(JSONObject().apply{
                put("text",e.text);put("time",e.time);put("status",e.status)
                put("id",e.id);put("error",e.error)
            })
        }
        // commit(): a "sending" row must be on disk before the request starts,
        // and its final status must survive a killed process.
        getSharedPreferences("sms_log",MODE_PRIVATE).edit().putString(smsLogKey(phone),arr.toString()).commit()
    }

    /** Re-read the persisted log before writing. A stale in-memory snapshot
     *  (rotation / fast recipient switch during a send) used to erase messages
     *  that a newer send had already saved. */
    private fun appendSmsLogEntry(phone:String,entry:SmsLogEntry){
        val entries=loadSmsLog(phone)
        entries.add(entry)
        saveSmsLog(phone,entries)
    }

    private fun finishSmsLogEntry(phone:String,mergeId:String,ok:Boolean,message:String):SmsLogEntry?{
        val entries=loadSmsLog(phone)
        val idx=entries.indexOfFirst{it.id==mergeId}
        if(idx<0)return null
        val providerId=if(ok)message.removePrefix("Sent").trim().removePrefix("·").trim()
            .removePrefix("ID").trim() else ""
        val updated=entries[idx].copy(
            status=if(ok)"sent" else "failed",
            id=if(ok&&providerId.isNotBlank()&&!providerId.startsWith("Sent"))providerId else "",
            error=if(ok)"" else message
        )
        entries[idx]=updated
        saveSmsLog(phone,entries)
        return updated
    }

    private fun loadSmsLog(phone:String):MutableList<SmsLogEntry>{
        val prefs=getSharedPreferences("sms_log",MODE_PRIVATE)
        var raw:String?=null
        var foundKey:String?=null
        for(key in smsLogKeyCandidates(phone)){
            val stored=prefs.getString(key,null)
            if(stored!=null){raw=stored;foundKey=key;break}
        }
        if(raw==null)return mutableListOf()
        val canonical=smsLogKey(phone)
        if(foundKey!=null&&foundKey!=canonical){
            // One-time migration: future writes/reads use a single canonical key.
            prefs.edit().putString(canonical,raw).remove(foundKey).apply()
        }
        return try{
            val arr=JSONArray(raw)
            val out=mutableListOf<SmsLogEntry>()
            val now=System.currentTimeMillis()
            for(i in 0 until arr.length()){
                val o=arr.optJSONObject(i)?:continue
                var status=o.optString("status").ifBlank{"sent"}
                var error=o.optString("error")
                // The send request times out after 20s. Anything still marked
                // "sending" after that was interrupted (kill/power loss) and
                // must not be shown as "Sending…" forever.
                if(status=="sending"&&now-o.optLong("time")>20_000L){
                    status="failed";error="interrupted"
                }
                out.add(SmsLogEntry(o.optString("text"),o.optLong("time"),status,o.optString("id"),error))
            }
            out
        }catch(_:Exception){mutableListOf()}
    }

    private fun smsLogStatus(e:SmsLogEntry):String{
        val t=java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(e.time))
        return when(e.status){
            "sending"->"Sending… $t"
            "failed"->"Failed: ${e.error.ifBlank{"unknown error"}}"
            else->if(e.id.isBlank())"Sent ✓ · $t" else "Sent ✓ · ID ${e.id} · $t"
        }
    }

    private fun renderSmsLog(phone:String){
        smsLogEntries=loadSmsLog(phone)
        smsBubbles.clear()
        smsThreadView?.removeAllViews()
        if(smsLogEntries.isEmpty()){
            smsEmptyView?.visibility=android.view.View.VISIBLE
            smsEmptyView?.text="Send a message to ${phone.ifBlank{"your contact"}}"
            smsThreadView?.addView(smsEmptyView,LinearLayout.LayoutParams(-1,dp(220)))
            return
        }
        smsEmptyView?.visibility=android.view.View.GONE
        smsLogEntries.forEach{e->
            val idx=addSmsBubble(e.text,true,smsLogStatus(e),e.status=="failed")
            if(e.status=="sent")updateSmsBubble(idx,smsLogStatus(e),false,true)
        }
        smsThreadView?.post{
            val v=smsThreadView?:return@post
            smsThreadScroll?.post{smsThreadScroll?.smoothScrollTo(0,v.height)}
        }
    }

    private fun showSmsLogDialog(onPick:(String)->Unit){
        val prefs=getSharedPreferences("sms_log",MODE_PRIVATE)
        val keys=prefs.all.keys.filter{it.startsWith("sms_")&&it.length>4}.sorted().toMutableList()
        if(keys.isEmpty()){toast("No message log yet");return}
        val rows=keys.map{k->
            val storedPhone=k.removePrefix("sms_")
            val entries=loadSmsLog(storedPhone)
            val preview=entries.lastOrNull()?.text?.take(34)?.replace("\n"," ") ?: "no messages"
            "${displaySmsPhone(storedPhone)} · ${entries.size} msg\n$preview"
        }
        android.app.AlertDialog.Builder(this).setTitle("Message log")
            .setItems(rows.toTypedArray()){_,which->onPick(keys[which].removePrefix("sms_"))}
            .setNegativeButton("Close",null).show()
    }

    private fun updateSmsSendIcon(){
        val has=smsComposeInput?.text?.isNotBlank()==true
        val enabled=has&&!smsSending
        smsSendIcon?.isEnabled=enabled
        smsSendIcon?.alpha=if(enabled)1f else .45f
        (smsSendIcon?.background as? GradientDrawable)?.setColor(
            if(enabled)blue else if(darkMode)Color.rgb(58,58,62) else Color.rgb(204,204,210))
    }

    private fun addSmsBubble(text:String,outgoing:Boolean,sub:String="",error:Boolean=false):Int{
        smsEmptyView?.let{it.visibility=android.view.View.GONE}
        val wrap=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL
            gravity=if(outgoing)Gravity.END else Gravity.START
            setPadding(dp(8),dp(5),dp(8),dp(5))
        }
        val bubble=label(text,14.5f,when{
            error->0xFFB3261E.toInt()
            outgoing->Color.WHITE
            else->ink
        }).apply{
            gravity=Gravity.START or Gravity.CENTER_VERTICAL
            background=rounded(when{
                error->if(darkMode)Color.rgb(70,35,35) else Color.rgb(253,231,231)
                outgoing->blue
                else->if(darkMode)Color.rgb(48,48,54) else Color.rgb(229,229,234)
            },18)
            setPadding(dp(14),dp(10),dp(14),dp(10))
            maxWidth=(resources.displayMetrics.widthPixels*0.74f).toInt()
        }
        wrap.addView(bubble,LinearLayout.LayoutParams(-2,-2).apply{bottomMargin=dp(3)})
        val subView=label(sub,10.5f,if(error)0xFFB3261E.toInt() else mutedInk).apply{
            gravity=if(outgoing)Gravity.END else Gravity.START
        }
        wrap.addView(subView,LinearLayout.LayoutParams(-2,-2))
        smsThreadView?.addView(wrap)
        val index=smsBubbles.size
        smsBubbles.add(SmsBubble(wrap,subView,bubble))
        smsThreadView?.post{
            val h=smsThreadView?.height?:0
            smsThreadScroll?.smoothScrollTo(0,h)
        }
        return index
    }

    private fun updateSmsBubble(index:Int,sub:String,error:Boolean,delivered:Boolean=false){
        val item=smsBubbles.getOrNull(index)?:return
        item.sub.text=sub
        item.sub.setTextColor(if(error)0xFFB3261E.toInt() else if(delivered)0xFF1FAF5B.toInt() else mutedInk)
        if(error){
            item.bubble.background=rounded(if(darkMode)Color.rgb(70,35,35) else Color.rgb(253,231,231),18)
            item.bubble.setTextColor(0xFFB3261E.toInt())
        }
    }

    private fun showSmsComposer(phone:String){
        navigationToken++
        if(inSipCallScreen) leaveSipCallScreen()
        smsReturnTab=tab
        smsComposerOpen=true
        mainVisible=false;contactDetailOpen=false
        smsBubbles.clear()
        smsReceiver=displaySmsPhone(phone.trim())
        hideDialKeyboard()
        val p=getSharedPreferences("sip",MODE_PRIVATE)
        val username=p.getString("user","").orEmpty().trim()
        val route=SmsApi.routeFor(username)
        val root=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL
            setBackgroundColor(smsChatBackground())
            setPadding(0,statusInsetPx(),0,navigationInsetPx())
        }
        // ---------- chat header ----------
        val header=LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL
            gravity=Gravity.CENTER_VERTICAL
            setBackgroundColor(surface)
            setPadding(dp(8),dp(10),dp(10),dp(10))
        }
        header.addView(button("‹",Color.TRANSPARENT,ink){closeSmsComposer()},LinearLayout.LayoutParams(dp(44),dp(44)))
        var chatTitle: TextView?=null
        var chatSub: TextView?=null
        var chatAvatar: TextView?=null
        fun refreshChatHeader(){
            val name=contactNameFor(smsReceiver)
            chatTitle?.text=name?:smsReceiver.ifBlank{"New message"}
            chatSub?.text=if(name.isNullOrBlank())(route?.title?:"Unknown provider") else smsReceiver
            chatAvatar?.text=(name?:smsReceiver).firstOrNull()?.uppercase()?:"?"
        }
        header.addView(button("Log",Color.TRANSPARENT,ink){
            showSmsLogDialog{phone->
                navigationToken++
                smsReceiver=displaySmsPhone(phone)
                renderSmsLog(smsReceiver)
                refreshChatHeader()
            }
        },LinearLayout.LayoutParams(dp(58),dp(44)).apply{rightMargin=dp(2)})
        header.addView(button("⏱",Color.TRANSPARENT,ink){
            val message=smsComposeInput?.text?.toString()?.trim().orEmpty()
            if(message.isBlank()){toast("Enter a message first");return@button}
            val cal=java.util.Calendar.getInstance().apply{add(java.util.Calendar.MINUTE,5)}
            android.app.DatePickerDialog(this,{_,y,m,d->
                android.app.TimePickerDialog(this,{_,h,min->
                    cal.set(y,m,d,h,min,0);cal.set(java.util.Calendar.MILLISECOND,0)
                    if(cal.timeInMillis<=System.currentTimeMillis()){toast("Choose a future time");return@TimePickerDialog}
                    ScheduledSmsStore.schedule(this,smsReceiver,message,cal.timeInMillis)
                    smsComposeInput?.text?.clear()
                    toast("SMS scheduled")
                },cal.get(java.util.Calendar.HOUR_OF_DAY),cal.get(java.util.Calendar.MINUTE),true).show()
            },cal.get(java.util.Calendar.YEAR),cal.get(java.util.Calendar.MONTH),cal.get(java.util.Calendar.DAY_OF_MONTH)).show()
         }.apply{contentDescription="Schedule SMS"},LinearLayout.LayoutParams(dp(44),dp(44)))
        header.addView(button("T",Color.TRANSPARENT,ink){
            val prefs=getSharedPreferences("sms_templates",MODE_PRIVATE)
            val values=prefs.getStringSet("items",emptySet()).orEmpty().toList().sorted()
            val addTemplate={
                val input=EditText(this).apply{hint="Template text";setTextColor(ink);setHintTextColor(mutedInk)}
                android.app.AlertDialog.Builder(this).setTitle("New SMS template").setView(input)
                    .setPositiveButton("Save"){_,_->val value=input.text.toString().trim();if(value.isNotBlank())prefs.edit().putStringSet("items",(values+value).toSet()).apply()}
                    .setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
            }
            if(values.isEmpty()){addTemplate()}
            else android.app.AlertDialog.Builder(this).setTitle("SMS templates").setItems(values.toTypedArray()){_,which->
                smsComposeInput?.setText(values[which]);smsComposeInput?.setSelection(smsComposeInput?.text?.length?:0)
            }.setNeutralButton("Add"){_,_->addTemplate()}.setNegativeButton("Close",null).show().also{styleHistoryDialog(it)}
        }.apply{contentDescription="SMS templates"},LinearLayout.LayoutParams(dp(38),dp(44)))
        val avatarView=label((contactNameFor(smsReceiver)?:smsReceiver).firstOrNull()?.uppercase()?:"?",17f,Color.WHITE,true).apply{
            gravity=Gravity.CENTER;background=rounded(accent,90)
        }
        chatAvatar=avatarView
         header.addView(avatarView,LinearLayout.LayoutParams(dp(42),dp(42)).apply{rightMargin=dp(10)})
        val who=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.START}
        val titleView=label(contactNameFor(smsReceiver)?:smsReceiver.ifBlank{"New message"},16f,ink,true).apply{gravity=Gravity.START}
        chatTitle=titleView
        who.addView(titleView,LinearLayout.LayoutParams(-2,-2))
        val subView=label(if(contactNameFor(smsReceiver).isNullOrBlank())(route?.title?:"Unknown provider") else smsReceiver,12f,mutedInk).apply{gravity=Gravity.START}
        chatSub=subView
        who.addView(subView,LinearLayout.LayoutParams(-2,-2))
        who.setOnClickListener{
            val edit=EditText(this).apply{
                hint="Mobile number";setText(smsReceiver);inputType=android.text.InputType.TYPE_CLASS_PHONE
                setTextColor(ink);setHintTextColor(mutedInk);textSize=sp(15f);setPadding(dp(18),dp(12),dp(18),dp(12))
            }
            android.app.AlertDialog.Builder(this).setTitle("Change recipient").setView(edit)
                .setPositiveButton("Done"){_,_->
                    val next=edit.text.toString().trim()
                    if(next.isNotBlank()){
                        navigationToken++
                        smsReceiver=displaySmsPhone(next)
                        renderSmsLog(smsReceiver)
                        refreshChatHeader()
                    }
                }.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
        }
        header.addView(who,LinearLayout.LayoutParams(0,dp(44),1f))
        smsBalanceView=label("",11.5f,accent,true).apply{
            background=rounded(if(darkMode)Color.rgb(28,44,34) else Color.rgb(231,246,236),14)
            setPadding(dp(9),dp(6),dp(9),dp(6))
            isClickable=true;isFocusable=true;contentDescription="Refresh SMS balance"
            setOnClickListener{refreshSmsBalance(username)}
        }
        header.addView(smsBalanceView,LinearLayout.LayoutParams(-2,dp(32)))
        root.addView(header,LinearLayout.LayoutParams(-1,-2))
        root.addView(View(this).apply{setBackgroundColor(divider)},LinearLayout.LayoutParams(-1,dp(1)))
        // ---------- message thread ----------
        smsThreadScroll=ScrollView(this).apply{
            setBackgroundColor(smsChatBackground())
            isFillViewport=true
            setPadding(dp(8),dp(10),dp(8),dp(10))
        }
        smsThreadView=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        smsThreadScroll!!.addView(smsThreadView,LinearLayout.LayoutParams(-1,-2))
        root.addView(smsThreadScroll,LinearLayout.LayoutParams(-1,0,1f))
        smsEmptyView=label("",14f,mutedInk).apply{gravity=Gravity.CENTER}
        renderSmsLog(smsReceiver)
        // ---------- composer bar ----------
        val composer=LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL
            gravity=Gravity.CENTER_VERTICAL
            setBackgroundColor(surface)
            setPadding(dp(10),dp(9),dp(10),dp(9))
        }
        // Samsung Messages puts an add (contact) affordance beside the input.
        composer.addView(label("+",22f,mutedInk,true).apply{
            gravity=Gravity.CENTER
            background=rounded(if(darkMode)Color.rgb(48,48,53) else Color.rgb(232,232,237),20)
            isClickable=true;isFocusable=true;contentDescription="Insert contact"
            setOnClickListener{press(this){showSmsContactPicker()}}
        },LinearLayout.LayoutParams(dp(40),dp(40)).apply{rightMargin=dp(8)})
        smsComposeInput=EditText(this).apply{
            hint="Text message"
            setTextColor(ink);setHintTextColor(mutedInk);textSize=sp(15f)
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine=false;maxLines=4
            setPadding(dp(16),dp(11),dp(16),dp(11))
            background=rounded(if(darkMode)Color.rgb(38,38,42) else Color.rgb(238,238,242),20)
            addTextChangedListener(object:android.text.TextWatcher{
                override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
                override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){}
                override fun afterTextChanged(s:android.text.Editable?){updateSmsSendIcon()}
            })
        }
        composer.addView(smsComposeInput,LinearLayout.LayoutParams(0,dp(46),1f))
        smsSendIcon=label("→",21f,Color.WHITE,true).apply{
            background=rounded(blue,22)
            isClickable=true;isFocusable=true;contentDescription="Send message"
            setOnClickListener{press(this){sendSmsNow()}}
        }
        composer.addView(smsSendIcon,LinearLayout.LayoutParams(dp(46),dp(46)).apply{leftMargin=dp(8)})
        root.addView(composer,LinearLayout.LayoutParams(-1,-2))
        root.addView(View(this).apply{setBackgroundColor(divider)},LinearLayout.LayoutParams(-1,dp(1)))
        setContentView(root)
        enter(root)
        updateSmsSendIcon()
        smsBalanceView?.text=when{
            route==null->"Balance: —"
            cachedSmsBalanceAccount==username&&cachedSmsBalance!=null->formatSmsBalance(cachedSmsBalance!!)
            else->"Balance: checking…"
        }
        if(route!=null)refreshSmsBalance(username)
        if(route==null)addSmsBubble("Unsupported SIP number. SMS supports 09644 and 09639 accounts.",false,"",true)
        else if(username.isBlank())addSmsBubble("Save your SIP account in Settings first.",false,"",true)
    }

    /** Inserts "Name number" at the cursor (or appends) in the SMS composer. */
    private fun insertSmsContact(name:String, phone:String){
        val input=smsComposeInput?:return
        val existing=input.text?.toString().orEmpty()
        val sep=if(existing.isEmpty()||existing.endsWith(" ")||existing.endsWith("\n"))"" else " "
        val snippet="${name.trim()} ${formatPhoneForDisplay(phone)}".trim()
        if(snippet.isBlank())return
        input.text.append(sep+snippet)
        input.setSelection(input.text.length)
        updateSmsSendIcon()
        input.requestFocus()
    }

    /** In-app contact picker for the SMS composer. Queries the provider off the
     *  UI thread so opening it never blocks the chat screen. */
    private fun showSmsContactPicker(){
        if(checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED){
            toast("Allow Contacts access to insert a contact")
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS),18)
            return
        }
        val container=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL
            setPadding(dp(14),dp(10),dp(14),dp(4))
        }
        val search=EditText(this).apply{
            hint="Search name or number"
            inputType=android.text.InputType.TYPE_CLASS_TEXT
            setTextColor(ink);setHintTextColor(mutedInk);textSize=sp(15f)
            setSingleLine(true)
            setPadding(dp(14),dp(10),dp(14),dp(10))
            background=rounded(if(darkMode)Color.rgb(38,38,42) else Color.rgb(238,238,242),18)
        }
        container.addView(search,LinearLayout.LayoutParams(-1,dp(46)))
        val list=ListView(this).apply{
            divider=ColorDrawable(this@MainActivity.divider)
            dividerHeight=dp(1)
            setPadding(0,dp(6),0,0)
            clipToPadding=false
        }
        container.addView(list,LinearLayout.LayoutParams(-1,dp(340)))
        val all=ArrayList<Pair<String,String>>()
        val shown=ArrayList<Pair<String,String>>()
        val adapter=object:android.widget.BaseAdapter(){
            override fun getCount():Int=shown.size
            override fun getItem(position:Int):Any=shown[position]
            override fun getItemId(position:Int):Long=position.toLong()
            override fun getView(position:Int,convertView:View?,parent:android.view.ViewGroup?):View{
                val row=(convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply{
                    orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL
                    setPadding(dp(10),dp(8),dp(10),dp(8))
                }
                row.removeAllViews()
                val item=shown[position]
                row.addView(label(item.first,15f,ink,true).apply{gravity=Gravity.START},LinearLayout.LayoutParams(-1,-2))
                row.addView(label(formatPhoneForDisplay(item.second),12f,mutedInk).apply{gravity=Gravity.START},LinearLayout.LayoutParams(-1,-2))
                return row
            }
        }
        list.adapter=adapter
        fun applyFilter(){
            val q=search.text.toString().trim()
            shown.clear()
            if(q.isBlank())shown.addAll(all.take(400))
            else all.asSequence().filter{
                it.first.contains(q,true)||it.second.filter(Char::isDigit).contains(q.filter(Char::isDigit))
            }.take(400).forEach{shown.add(it)}
            adapter.notifyDataSetChanged()
        }
        search.addTextChangedListener(object:android.text.TextWatcher{
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){}
            override fun afterTextChanged(s:android.text.Editable?){applyFilter()}
        })
        val dialog=android.app.AlertDialog.Builder(this)
            .setTitle("Insert contact")
            .setView(container)
            .setNegativeButton("Cancel",null)
            .create()
        list.setOnItemClickListener{_,_,position,_->
            shown.getOrNull(position)?.let{insertSmsContact(it.first,it.second)}
            dialog.dismiss()
        }
        dialog.show()
        styleHistoryDialog(dialog)
        // Query the provider after the dialog is visible. The first contacts
        // appear without freezing the keyboard or the chat thread.
        Thread{
            val rows=LinkedHashMap<String,Pair<String,String>>()
            try{
                contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER),
                    null,null,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC"
                )?.use{c->
                    while(c.moveToNext()){
                        val name=c.getString(0)?.trim().orEmpty()
                        val phone=c.getString(1)?.trim().orEmpty()
                        if(name.isBlank()||phone.isBlank())continue
                        val key="${name.lowercase()}|${digitsOnly(phone).takeLast(10)}"
                        if(!rows.containsKey(key))rows[key]=name to phone
                    }
                }
            }catch(_:Exception){}
            runOnUiThread{
                all.clear();all.addAll(rows.values)
                applyFilter()
                if(all.isEmpty())toast("No contacts found on this device")
            }
        }.start()
    }

    private fun refreshSmsBalance(account:String){
        val p=getSharedPreferences("sip",MODE_PRIVATE)
        val password=SipSecretStore.read(this)
        val token=navigationToken
        val route=SmsApi.routeFor(account)
        // 09644 uses its own API key/secret; the SIP password is only required
        // by the 09639 Anbernet API. Requiring it here made valid 09644 keys
        // show "Balance: unavailable" forever.
        if(account.isBlank()||route==null||
            (route==SmsApi.Route.ANBERNET&&password.isBlank())){
            smsBalanceView?.text="Balance: —"
            return
        }
        if(smsBalanceLoading)return
        val requestToken=++smsBalanceRequestToken
        smsBalanceLoading=true
        smsBalanceView?.text="Balance: checking…"
        val opts=mapOf(
            "sms_token" to p.getString("sms_token","").orEmpty(),
            "sms_senderid" to p.getString("sms_senderid","").orEmpty(),
            "sms_api_key" to SipSecretStore.readSmsApiKey(this),
            "sms_secret" to SipSecretStore.readSmsSecret(this)
        )
        Thread{
            val result=try{SmsApi.fetchBalance(account,password,opts)}
                catch(t:Throwable){SmsApi.Result(false,t.localizedMessage?.take(200)?:"Network error")}
            runOnUiThread{
                // A superseded request cannot unlock the newer one's latch.
                if(requestToken!=smsBalanceRequestToken)return@runOnUiThread
                smsBalanceLoading=false
                if(token!=navigationToken||!smsComposerOpen)return@runOnUiThread
                if(result.ok){
                    cachedSmsBalance=result.message
                    cachedSmsBalanceAccount=account
                    smsBalanceView?.text=formatSmsBalance(result.message)
                    smsBalanceView?.setTextColor(accent)
                }else{
                    // Show the provider/network reason instead of a generic
                    // "unavailable" so a bad key or rejected response is clear.
                    smsBalanceView?.text="Balance: ${result.message.take(48)}"
                    smsBalanceView?.setTextColor(0xFFE0813C.toInt())
                }
            }
        }.start()
    }

    private fun sendSmsNow(){
        if(smsSending)return
        val p=getSharedPreferences("sip",MODE_PRIVATE)
        val username=p.getString("user","").orEmpty().trim()
        val password=SipSecretStore.read(this)
        val receiver=smsReceiver.trim()
        val text=smsComposeInput?.text?.toString()?.trim().orEmpty()
        val token=navigationToken
        val route=SmsApi.routeFor(username)
        when{
            username.isBlank()->{addSmsBubble("Save your SIP account in Settings first.",false,"",true);return}
            receiver.isBlank()->{addSmsBubble("Enter a mobile number.",false,"",true);return}
            text.isBlank()->{return}
            route==null->{addSmsBubble("Unsupported SIP number. SMS supports 09644 and 09639 accounts.",false,"",true);return}
            // Only Anbernet needs the SIP password; 09644 uses its own keys.
            route==SmsApi.Route.ANBERNET&&password.isBlank()->{addSmsBubble("Save your SIP account in Settings first.",false,"",true);return}
        }
        val opts=mapOf(
            "sms_token" to p.getString("sms_token","").orEmpty(),
            "sms_senderid" to p.getString("sms_senderid","").orEmpty(),
            "sms_api_key" to SipSecretStore.readSmsApiKey(this),
            "sms_secret" to SipSecretStore.readSmsSecret(this)
        )
        // Unique merge key: re-reading the log by id keeps concurrent sends
        // (rotation / recipient switches) from overwriting each other.
        val mergeId=java.util.UUID.randomUUID().toString()
        val entry=SmsLogEntry(text,System.currentTimeMillis(),"sending",mergeId,"")
        appendSmsLogEntry(receiver,entry)
        smsLogEntries=loadSmsLog(receiver)
        val index=addSmsBubble(text,true,smsLogStatus(entry))
        smsComposeInput?.text?.clear()
        val requestToken=++smsSendRequestToken
        smsSending=true
        updateSmsSendIcon()
        Thread{
            val result=try{SmsApi.send(username,password,receiver,text,opts)}
                catch(t:Throwable){SmsApi.Result(false,t.localizedMessage?.take(200)?:"Network error")}
            runOnUiThread{
                val r=result
                // Always persist this request's own result, even if a newer
                // send has since taken over the latch.
                val updated=finishSmsLogEntry(receiver,mergeId,r.ok,r.message)
                if(requestToken!=smsSendRequestToken)return@runOnUiThread
                smsSending=false
                if(token==navigationToken&&smsComposerOpen&&!isFinishing&&!isDestroyed){
                    smsLogEntries=loadSmsLog(receiver)
                    if(updated!=null)updateSmsBubble(index,smsLogStatus(updated),!r.ok,r.ok)
                    updateSmsSendIcon()
                }
            }
        }.start()
    }
    private fun contactIdFor(phone:String):Long?{
        if(phone.isBlank()||checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED)return null
        return try{
            contentResolver.query(ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon().appendPath(Uri.encode(phone)).build(),
                arrayOf(ContactsContract.PhoneLookup.CONTACT_ID),null,null,null)?.use{if(it.moveToFirst())it.getLong(0) else null}
        }catch(_:Exception){null}
    }
    private fun openContactInfo(phone:String){
        if(checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS),11);return
        }
        val id=contactIdFor(phone)
        if(id==null){toast("No saved contact for this number");return}
        try{
            startActivity(Intent(Intent.ACTION_VIEW,ContactsContract.Contacts.CONTENT_URI.buildUpon().appendPath(id.toString()).build()))
        }catch(_:Exception){toast("Contact app unavailable")}
    }
    private fun deleteContactById(id:Long,name:String){
        if(checkSelfPermission(Manifest.permission.WRITE_CONTACTS)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(arrayOf(Manifest.permission.WRITE_CONTACTS),15);return
        }
        android.app.AlertDialog.Builder(this).setTitle("Delete contact").setMessage("Delete $name from your contacts?")
            .setPositiveButton("Delete"){_,_->
                try{
                    contentResolver.delete(ContactsContract.RawContacts.CONTENT_URI,
                        "${ContactsContract.RawContacts.CONTACT_ID}=?",arrayOf(id.toString()))
                    clearContactCaches();contactsBodyCache=null;renderedScreenKey=""
                    toast("Contact deleted");showContacts()
                }catch(_:Exception){toast("Could not delete this contact")}
            }.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }
    private fun contactActions(id:Long,name:String,phone:String){
        val p=getSharedPreferences("dialer",MODE_PRIVATE);val key="fav_$phone"
        val recordKey=phone.filter(Char::isDigit).takeLast(11)
        val recordingPrefs=getSharedPreferences("recording_settings",MODE_PRIVATE)
        val autoDisabled=recordingPrefs.getBoolean("auto_disabled_$recordKey",false)
        val items=arrayOf(if(p.getBoolean(key,false))"Remove favourite" else "Add favourite","Set speed dial","Preferred SIM for calls","Edit contact","Review duplicate contacts",if(autoDisabled)"Enable auto-record for this contact" else "Disable auto-record for this contact","Set contact ringtone","Call via SIM","Call via SIP")
        android.app.AlertDialog.Builder(this).setTitle(name).setItems(items){_,which->when(which){0->p.edit().putBoolean(key,!p.getBoolean(key,false)).apply();1->showSpeedDialPicker(phone);2->chooseContactSim(phone);3->try{startActivity(Intent(Intent.ACTION_EDIT,ContactsContract.Contacts.CONTENT_URI.buildUpon().appendPath(id.toString()).build()))}catch(_:Exception){toast("Could not open contact editor")};4->reviewDuplicateContacts(name);5->recordingPrefs.edit().putBoolean("auto_disabled_$recordKey",!autoDisabled).apply();6->{pendingRingtoneContactId=id;try{startActivityForResult(Intent(android.media.RingtoneManager.ACTION_RINGTONE_PICKER).putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_TYPE,android.media.RingtoneManager.TYPE_RINGTONE).putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_TITLE,"Contact ringtone"),ringtoneRequestCode)}catch(_:Exception){toast("Ringtone picker unavailable")}};7->{number=phone;callSim()};8->{number=phone;startSipCall(phone)}}}.show().also{styleHistoryDialog(it)}
    }
    private fun showSpeedDialPicker(phone:String){
        val prefs=getSharedPreferences("dialer",MODE_PRIVATE)
        android.app.AlertDialog.Builder(this).setTitle("Assign speed dial")
            .setItems((1..9).map{"$it${prefs.getString("speed_$it",null)?.let{"  ·  assigned"}?:"  ·  empty"}"}.toTypedArray()){_,index->
                val slot=index+1;val key="speed_$slot";val previous=prefs.getString(key,null)
                val save={prefs.edit().putString(key,phone).apply();toast("Speed dial $slot saved")}
                if(!previous.isNullOrBlank()&&previous!=phone){
                    android.app.AlertDialog.Builder(this).setTitle("Replace speed dial $slot?")
                        .setMessage("This replaces the number currently assigned to key $slot.")
                        .setPositiveButton("Replace"){_,_->save()}.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
                }else save()
            }.setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }
    private fun reviewDuplicateContacts(name:String){
        val ids=mutableListOf<Long>()
        try{contentResolver.query(ContactsContract.Contacts.CONTENT_URI,arrayOf(ContactsContract.Contacts._ID),"${ContactsContract.Contacts.DISPLAY_NAME}=?",arrayOf(name),null)?.use{c->while(c.moveToNext())ids.add(c.getLong(0))}}catch(_:Exception){}
        if(ids.size<2){toast("No duplicate contacts found");return}
        android.app.AlertDialog.Builder(this).setTitle("Possible duplicates")
            .setMessage("Found ${ids.size} contacts named $name. ShTalk will not delete or combine contacts automatically, to avoid losing numbers. Review and merge them in your Contacts app.")
            .setPositiveButton("Open Contacts"){_,_->try{startActivity(Intent(Intent.ACTION_VIEW,ContactsContract.Contacts.CONTENT_URI))}catch(_:Exception){toast("Contacts app unavailable")}}
            .setNegativeButton("Cancel",null).show().also{styleHistoryDialog(it)}
    }
    override fun onRequestPermissionsResult(requestCode:Int, permissions:Array<out String>, grantResults:IntArray){
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        val granted=grantResults.firstOrNull()==PackageManager.PERMISSION_GRANTED
        when(requestCode){
            // SIM calls are placed by the system telephony stack; CALL_PHONE is
            // requested on first use so the direct-call handoff keeps working.
            10->if(granted)placeSimCall() else openSystemDialer()
            11->{
                clearContactCaches();contactsBodyCache=null;renderedScreenKey=""
                if(granted){showContacts()}
                else{
                    body.addView(label("Contacts access is off",15f,mutedInk).apply{setPadding(0,dp(24),0,dp(8))})
                    body.addView(button("Open app settings",softSurface,ink){openAppSettings()},LinearLayout.LayoutParams(dp(190),dp(48)))
                    toast("Allow contacts access to view contacts")
                }
            }
            12->{
                callLogPermissionAsked=false
                recentsBodyCache=null;renderedScreenKey=""
                if(granted){tab="Recents";showMain()}
                else{
                    toast("Call history needs permission")
                    try{startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))}catch(_:Exception){}
                }
            }
            17->{
                // WRITE_CALL_LOG result for the call-log delete action.
                if(granted&&pendingDeleteConfirm){pendingDeleteConfirm=false;confirmDeleteSelectedCallLogs()}
                else if(!granted){pendingDeleteConfirm=false;toast("Allow call history access to delete calls")}
            }
            13->{
                val target=pendingSipTarget;pendingSipTarget=null
                // Only the microphone is mandatory. Bluetooth is best-effort —
                // denying it must not stop a normal SIP call.
                val micIdx=permissions.indexOf(Manifest.permission.RECORD_AUDIO)
                val micOk=if(micIdx<0)checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
                          else grantResults.getOrNull(micIdx)==PackageManager.PERMISSION_GRANTED
                if(micOk&&target!=null){
                    // Do NOT call startSipCall() again: Bluetooth is optional and
                    // a denial would immediately re-request it in a tight loop.
                    if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){
                        pendingNotificationSipTarget=target
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),16)
                    } else startSipCallNow(target)
                } else toast("Microphone permission is needed for SIP calls")
            }
            16->{val target=pendingNotificationSipTarget;pendingNotificationSipTarget=null;if(target!=null)startSipCallNow(target)}
            // READ_CONTACTS requested by the SMS composer's Insert contact.
            // Stay on the composer; never fall through to showMain().
            18->{
                clearContactCaches()
                if(granted&&smsComposerOpen)showSmsContactPicker()
                else if(!granted)toast("Contacts permission is needed to insert a contact")
            }
            19->{
                val target=pendingHistoryDelete;pendingHistoryDelete=null
                if(granted&&target!=null)deleteHistoryFor(target)
                else if(!granted)toast("Allow call history access to delete calls")
            }
            14->{val contact=pendingContact;pendingContact=null;if(granted&&contact!=null)saveContact(contact.first,contact.second,contact.third)else toast("Contacts permission is needed to save this contact")}
            15->if(granted)toast("Permission granted. Tap Delete again") else toast("Contacts permission is needed to delete contacts")
            // Unknown request codes must not tear down a nested screen
            // (SMS composer, call screen, settings).
            else->if(mainVisible&&!smsComposerOpen&&!inSipCallScreen)showMain()
        }
    }
}


/** Sends SMS through the provider HTTP APIs using the saved SIP account.
 *  09644 uses the SYSSMS /sendtext API; 09639 uses Anbernet RAPI then WAPI.
 *  No Android SMS permission and no separate SMS password is required. */
internal object SmsApi {
    enum class Route(val title:String){
        ITALK("09644 · SYSSMS"),
        ANBERNET("09639 · Anbernet")
    }
    /** ambiguous=true means the gateway may have accepted the SMS but the
     *  response was lost. Callers must not auto-retry/fall back in that case. */
    data class Result(val ok:Boolean,val message:String,val ambiguous:Boolean=false)

    fun routeFor(username:String):Route?=when{
        username.trim().startsWith("09644")->Route.ITALK
        username.trim().startsWith("09639")->Route.ANBERNET
        else->null
    }

    fun send(account:String,password:String,receiver:String,message:String,opts:Map<String,String>):Result{
        val route=routeFor(account) ?: return Result(false,"Unsupported SIP username prefix")
        val to=normalizeMobile(receiver)
        if(!Regex("^8801[0-9]{9}$").matches(to))return Result(false,"Invalid mobile number")
        val apiKey=opts["sms_api_key"].orEmpty().trim()
        val secret=opts["sms_secret"].orEmpty().trim()
        // Never fall back to SIP credentials for 09644: they would be sent in
        // clear text to the SMS balance host and produce false auth results.
        if(route==Route.ITALK&&(apiKey.isBlank()||secret.isBlank()))
            return Result(false,"SMS API key/secret not configured in Settings")
        return try{
            when(route){
                Route.ITALK->sendItalk(apiKey,secret,to,message,opts)
                Route.ANBERNET->sendAnbernet(account,password,to,message,opts)
            }
        }catch(e:Exception){
            Result(false,e.localizedMessage?.take(200)?:"Network error")
        }
    }

    /** SMS and call screens both use the provider's own HTTPS balance API;
     *  the SIP panel WebView scraper is only a Settings fallback. */
    fun fetchBalance(account:String,password:String,opts:Map<String,String>):Result{
        val route=routeFor(account) ?: return Result(false,"Unsupported SIP username prefix")
        val apiKey=opts["sms_api_key"].orEmpty().trim()
        val secret=opts["sms_secret"].orEmpty().trim()
        if(route==Route.ITALK&&(apiKey.isBlank()||secret.isBlank()))
            return Result(false,"SMS API key/secret not configured in Settings")
        return try{
            when(route){
                Route.ITALK->fetchItalkBalance(apiKey,secret)
                Route.ANBERNET->fetchAnbernetBalance(account,password,opts)
            }
        }catch(e:Exception){
            Result(false,e.localizedMessage?.take(200)?:"Network error")
        }
    }

    private fun fetchItalkBalance(apiKey:String,secret:String):Result{
        // Provider sample uses an 8-hex clienttransid (e.g. 04ca3a2e).
        val transId=java.util.UUID.randomUUID().toString().replace("-","").take(8)
        val json=JSONObject().apply{
            put("username",apiKey)
            put("password",secret)
            put("clienttransid",transId)
        }.toString()
        // TLS endpoints on the same allowlisted SYSSMS host used for /sendtext.
        // v3 is primary; v2 answers some accounts when v3 returns a generic
        // error. Credentials never leave this allowlisted HTTPS host.
        var lastError=""
        for(path in listOf("/api/v3/balance","/api/v2/balance")){
            try{
                val parsed=parseBalanceResponse(
                    httpPostJson("https://portal.syssms.com:2781$path",json))
                if(parsed.ok)return parsed
                lastError=parsed.message
            }catch(e:Exception){
                lastError=e.localizedMessage?.take(160)?:"Network error"
            }
        }
        return Result(false,lastError.ifBlank{"Could not read SMS balance"})
    }

    private fun fetchAnbernetBalance(account:String,password:String,opts:Map<String,String>):Result{
        val token=opts["sms_token"].orEmpty().ifBlank{password}
        val params=linkedMapOf("account" to account,"password" to password,"token" to token)
        val bases=listOf(
            "https://rapi.anbernet.com:9978/api/v1",
            "https://wapi.anbernet.com:9956/api/v1"
        )
        var lastError=""
        for(base in bases){
            try{
                val response=httpPostForm("$base/balance",params)
                val parsed=parseBalanceResponse(response)
                if(parsed.ok)return parsed
                lastError=parsed.message
            }catch(e:Exception){
                lastError=e.localizedMessage?.take(200)?:"Network error"
            }
        }
        return Result(false,lastError.ifBlank{"Could not reach balance API"})
    }

    private val goodStatuses=setOf("0","00","ok","true","success","successful","accepted","accept",
        "queued","submitted")
    private val badStatuses=setOf("-1","false","fail","failed","failure","error","unsuccessful",
        "rejected","rejectd","reject","denied","expired","invalid","109")

    private val providerErrorWords=listOf("insufficient","invalid","rejected","rejectd","reject",
        "denied","expired","failure","failed","not accepted","unsuccessful","unauthorized",
        "authentication","bad credential")

    /** All status-like fields, not just the first one: `code:0, status:FAILED`
     *  must be rejected, never reported as Sent. */
    private fun providerStatuses(response:String):List<String> =
        Regex("(?i)\"(?:status|statuscode|status_code|result|code)\"\\s*:\\s*\"?([A-Za-z0-9_+\\-]+)\"?")
            .findAll(response).map{it.groupValues[1].lowercase()}.toList()

    private fun String.hasProviderErrorText():Boolean =
        providerErrorWords.any{contains(it)}

    /** Only named status/error fields decide failure. Scanning every JSON
     *  string used to mark a delivered SMS as failed when the echoed message
     *  body happened to contain a word like "failed". */
    private fun hasProviderError(response:String):Boolean{
        val trimmed=response.trimStart()
        if(!(trimmed.startsWith("{")||trimmed.startsWith("[")))return trimmed.lowercase().hasProviderErrorText()
        return try{
            fun normalize(k:String)=k.lowercase().replace("_","").replace("-","").replace(" ","")
            val errorKeys=setOf("errordescription","errormessage","error","responsemessage",
                "message","status","statuscode","result","code","responsestatus")
            fun scan(value:Any?):Boolean{
                when(value){
                    is org.json.JSONObject->{
                        for(k in value.keys()){
                            val v=value.opt(k)
                            if(normalize(k) in errorKeys&&v is String&&v.lowercase().hasProviderErrorText())return true
                            if(scan(v))return true
                        }
                    }
                    is org.json.JSONArray->{
                        for(i in 0 until value.length())if(scan(value.opt(i)))return true
                    }
                }
                return false
            }
            scan(org.json.JSONTokener(trimmed).nextValue())
        }catch(_:Exception){trimmed.lowercase().hasProviderErrorText()}
    }

    private fun isBadProviderStatus(statuses:List<String>)=statuses.any{it in badStatuses}
    private fun isGoodProviderStatus(statuses:List<String>)=
        statuses.isNotEmpty()&&statuses.any{it in goodStatuses}&&statuses.none{it in badStatuses}

    private fun parseBalanceResponse(response:String):Result{
        val text=response.take(240)
        val trimmed=response.trim()
        if(trimmed.startsWith("{")||trimmed.startsWith("[")){
            try{
                fun normalize(k:String)=k.lowercase().replace("_","").replace("-","").replace(" ","")
                fun field(o:org.json.JSONObject,vararg names:String):String?{
                    for(k in o.keys()){
                        if(names.any{normalize(k)==it}){
                            val v=o.opt(k)
                            if(v!=null&&v!=org.json.JSONObject.NULL){
                                val s=v.toString().trim()
                                if(s.isNotBlank())return s
                            }
                        }
                    }
                    return null
                }
                val root=org.json.JSONObject(trimmed)
                val info=root.optJSONObject("statusInfo") ?: root
                // SYSSMS rejects bad keys with statusCode 109 and
                // errordescription REJECTD while still returning balance "0.0".
                // Never turn that into a fake successful balance.
                val errorText=field(info,"errordescription","errormessage","responsemessage","error","message")
                // SYSSMS sends the positive acknowledgement as errordescription
                // "ACCEPTD" (and rejections as "REJECTD").
                if(!errorText.isNullOrBlank() &&
                    errorText.lowercase() !in setOf("ok","success","successful","0","00","none",
                        "accept","acceptd","accepted"))
                    return Result(false,errorText.take(160))
                val status=field(info,"status","statuscode","result","code")
                if(!status.isNullOrBlank()&&status.lowercase() in badStatuses)
                    return Result(false,status)
                val amount=extractAmount(trimmed)
                    ?: return Result(false,text.ifBlank{"Balance not found in response"})
                return Result(true,amount)
            }catch(_:Exception){}
        }
        if(hasProviderError(response))return Result(false,text.ifBlank{"Rejected by provider"})
        val statuses=providerStatuses(response)
        if(isBadProviderStatus(statuses))return Result(false,text.ifBlank{"Rejected by provider"})
        val amount=extractAmount(response)
            ?: return Result(false,text.ifBlank{"Balance not found in response"})
        return Result(true,amount)
    }

    /** Reads only balance-like fields (case/underscore insensitive) or a label
     *  immediately followed by a number. Dates, status codes and top-up hints
     *  are ignored. A statusCode 0 must never become a fake 0.00 balance. */
    private fun extractAmount(response:String):String?{
        fun clean(value:String):String?{
            val m=Regex("""^[0-9][0-9,]*(?:\.[0-9]+)?$""").find(value.trim()) ?: return null
            val number=m.value.replace(",","").toDoubleOrNull() ?: return null
            if(!number.isFinite()||number<0)return null
            return java.lang.String.format(java.util.Locale.US,"%.2f",number)
        }
        val labeled=Regex("""(?i)(?:available\s*)?(?:balance|credit)\s*(?:is)?\s*:?\s*([0-9][0-9,]*(?:\.[0-9]+)?)""")
        val trimmed=response.trim()
        if(trimmed.startsWith("{")||trimmed.startsWith("[")){
            try{
                fun normalize(k:String)=k.lowercase().replace("_","").replace("-","").replace(" ","")
                val balanceKeys=setOf("availablebalance","balance","credit","amount",
                    "remainingbalance","remainingcredit","bal")
                fun find(value:Any?):String?{
                    when(value){
                        is org.json.JSONObject->{
                            for(k in value.keys()){
                                if(normalize(k) in balanceKeys){
                                    val raw=value.opt(k) ?: continue
                                    clean(raw.toString())?.let{return it}
                                }
                            }
                            for(k in value.keys()){
                                val child=value.opt(k) ?: continue
                                if(child is org.json.JSONObject||child is org.json.JSONArray)
                                    find(child)?.let{return it}
                                if(child is String)labeled.find(child)?.let{return clean(it.groupValues[1])}
                            }
                        }
                        is org.json.JSONArray->{
                            for(i in 0 until value.length())find(value.opt(i))?.let{return it}
                        }
                        is String->labeled.find(value)?.let{return clean(it.groupValues[1])}
                    }
                    return null
                }
                find(org.json.JSONTokener(trimmed).nextValue())?.let{return it}
            }catch(_:Exception){}
        }
        labeled.find(trimmed)?.let{return clean(it.groupValues[1])}
        if(!trimmed.startsWith("{")&&!trimmed.startsWith("["))return clean(trimmed)
        return null
    }

    fun normalizeMobile(raw:String):String{
        val digits=raw.filter{it.isDigit()}
        // International access prefixes: 00 / 0880 → 880.
        val d=when{
            digits.startsWith("00")->digits.drop(2)
            digits.startsWith("0880")->digits.drop(1)
            else->digits
        }
        return when{
            d.startsWith("880")&&d.length==13->d
            d.startsWith("0")&&d.length==11->"880"+d.drop(1)
            d.length==10->"880"+d
            else->d
        }
    }

    private fun sendItalk(apiKey:String,secret:String,to:String,message:String,opts:Map<String,String>):Result{
        // Only the allowlisted provider host may ever receive the credentials.
        val base="https://portal.syssms.com:2781"
        val sender=opts["sms_senderid"].orEmpty().ifBlank{"ShTalk"}
        val json=JSONObject().apply{
            put("apikey",apiKey)
            put("secretkey",secret)
            put("callerID",sender)
            put("toUser",to)
            put("messageContent",message)
        }.toString()
        // POST only. A GET retry on timeout can send the same SMS twice (the
        // provider may have accepted the POST before the response timed out)
        // and would put apikey/secretkey in the URL and access logs.
        return try{
            parseItalk(httpPostJson("$base/sendtext",json))
        }catch(e:Exception){
            Result(false,e.localizedMessage?.take(200)?:"Network error")
        }
    }

    private fun sendAnbernet(account:String,password:String,to:String,message:String,opts:Map<String,String>):Result{
        val token=opts["sms_token"].orEmpty().ifBlank{password}
        val sender=opts["sms_senderid"].orEmpty().ifBlank{"ShTalk"}
        val params=linkedMapOf(
            "account" to account,
            "password" to password,
            "token" to token,
            "senderid" to sender,
            "receivers" to to,
            "msgdata" to message,
            "flashon" to "0",
            "transtype" to "1",
            "campaignId" to "0"
        )
        val bases=listOf(
            "https://rapi.anbernet.com:9978/api/v1",
            "https://wapi.anbernet.com:9956/api/v1"
        )
        var lastError=""
        for(base in bases){
            val parsed=try{
                parseAnbernet(httpPostForm("$base/sendsms",params))
            }catch(e:Exception){
                // A timeout is ambiguous: RAPI may already have accepted the
                // SMS. Never POST the same message to WAPI after that.
                return Result(false,e.localizedMessage?.take(200)?:"Network error",true)
            }
            if(parsed.ok)return parsed
            // Only a clear rejection is safe to retry on the alternate host.
            if(parsed.ambiguous)return parsed
            lastError=parsed.message
        }
        return Result(false,lastError.ifBlank{"Could not reach SMS gateway"})
    }

    private fun parseItalk(response:String):Result{
        val text=response.take(240)
        if(hasProviderError(response))return Result(false,text.ifBlank{"Rejected by provider"})
        val statuses=providerStatuses(response)
        if(isBadProviderStatus(statuses))return Result(false,text.ifBlank{"Rejected by provider"})
        if(isGoodProviderStatus(statuses))return Result(true,sentDetail(response))
        // Legacy plain-text gateway returns exactly "0" on success. A bare
        // startsWith("0") accepted error text like "0 - Insufficient balance".
        if(response.trim()=="0")return Result(true,"Sent")
        return Result(false,text.ifBlank{"Empty response"})
    }

    private fun parseAnbernet(response:String):Result{
        val text=response.take(240)
        if(hasProviderError(response))return Result(false,text.ifBlank{"Rejected by provider"})
        val statuses=providerStatuses(response)
        if(isBadProviderStatus(statuses))return Result(false,text.ifBlank{"Rejected by provider"})
        if(isGoodProviderStatus(statuses))return Result(true,sentDetail(response))
        if(response.trim()=="0")return Result(true,"Sent")
        return Result(false,text.ifBlank{"Gateway did not confirm delivery; check SMS log before retrying"},true)
    }

    /** Provider message id is shown with the delivery status so a send can be
     *  matched with the gateway record later. */
    private fun sentDetail(response:String):String{
        // Prefer the provider's real message ID. A generic "id" can belong to
        // an account/transaction and must only be used as a last resort.
        val id=listOf(
            "(?i)\"(?:message_?id|msgid)\"\\s*:\\s*\"?([A-Za-z0-9_+\\-]+)\"?",
            "(?i)\"id\"\\s*:\\s*\"?([A-Za-z0-9_+\\-]+)\"?"
        ).firstNotNullOfOrNull{Regex(it).find(response)?.groupValues?.getOrNull(1)}
        return if(id.isNullOrBlank())"Sent" else "Sent · ID $id"
    }

    private fun encode(value:String)=java.net.URLEncoder.encode(value,"UTF-8")

    private fun httpPostJson(url:String,body:String):String=openAndRead(url,"POST",
        "application/json; charset=UTF-8",body.toByteArray(Charsets.UTF_8))

    private fun httpPostForm(url:String,params:Map<String,String>):String{
        val body=params.map{(k,v)->encode(k)+"="+encode(v)}.joinToString("&")
        return openAndRead(url,"POST","application/x-www-form-urlencoded; charset=UTF-8",body.toByteArray(Charsets.UTF_8))
    }

    private fun httpGet(url:String):String=openAndRead(url,"GET",null,null)

    private fun openAndRead(url:String,method:String,contentType:String?,payload:ByteArray?):String{
        val conn=URL(url).openConnection() as HttpURLConnection
        conn.requestMethod=method
        conn.connectTimeout=15000
        conn.readTimeout=20000
        conn.instanceFollowRedirects=true
        if(contentType!=null)conn.setRequestProperty("Content-Type",contentType)
        conn.setRequestProperty("Accept","application/json, text/plain, */*")
        if(payload!=null){
            conn.doOutput=true
            conn.outputStream.use{it.write(payload)}
        }
        val code=conn.responseCode
        val stream=if(code in 200..299)conn.inputStream else conn.errorStream
        // Providers return UTF-8 even when no charset is declared. The
        // platform default charset mangled non-ASCII status/glyphs on some
        // devices, so decode explicitly.
        val text=stream?.bufferedReader(Charsets.UTF_8)?.use{it.readText()}.orEmpty()
        conn.disconnect()
        if(code !in 200..299)throw Exception("HTTP $code ${text.take(120)}")
        return text
    }
}

/** Encrypts the SIP password with an Android Keystore AES/GCM key so it is
 *  never stored in plain text in SharedPreferences. Legacy plain-text values
 *  are migrated transparently the first time they are read. */
internal object SipSecretStore {
    private const val SECURE_PREFS = "secure_sip"
    private const val CIPHER_KEY = "pass_cipher"
    private const val KEY_ALIAS = "shtalk_sip_password"
    private const val LEGACY_PREFS = "sip"
    private const val LEGACY_KEY = "pass"
    // 09644-only SMS balance credentials. Saved once, encrypted with the
    // same Keystore key, never shown again after masking.
    private const val SMS_API_KEY_CIPHER = "sms_api_key_cipher"
    private const val SMS_SECRET_CIPHER = "sms_secret_cipher"

    private fun secretKey(): javax.crypto.SecretKey {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? java.security.KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = javax.crypto.KeyGenerator.getInstance(
            android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false)
                .build())
        return generator.generateKey()
    }

    /** Encrypt only; the caller commits one editor for all credentials so a
     *  failure cannot leave a half-written key/secret pair. */
    private fun sealValue(value: String): String {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, secretKey())
        val blob = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(blob, android.util.Base64.NO_WRAP)
    }

    private fun securePrefs(context: android.content.Context) =
        context.getSharedPreferences(SECURE_PREFS, android.content.Context.MODE_PRIVATE)

    private fun unseal(context: android.content.Context, prefKey: String): String {
        val encoded = context.getSharedPreferences(SECURE_PREFS, android.content.Context.MODE_PRIVATE)
            .getString(prefKey, null) ?: return ""
        return try {
            val blob = android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP)
            if (blob.size <= 12) return ""
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secretKey(),
                javax.crypto.spec.GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            String(cipher.doFinal(blob.copyOfRange(12, blob.size)), Charsets.UTF_8)
        } catch (_: Exception) { "" }
    }

    fun write(context: android.content.Context, password: String): Boolean {
        return try {
            val encrypted = sealValue(password)
            val ok = securePrefs(context).edit().putString(CIPHER_KEY, encrypted).commit()
            if (ok) context.getSharedPreferences(LEGACY_PREFS, android.content.Context.MODE_PRIVATE)
                .edit().remove(LEGACY_KEY).apply()
            ok
        } catch (_: Exception) {
            // Fail closed: never persist a plaintext password when Keystore
            // sealing fails. The caller already shows a secure-storage error.
            context.getSharedPreferences(LEGACY_PREFS, android.content.Context.MODE_PRIVATE)
                .edit().remove(LEGACY_KEY).apply()
            false
        }
    }

    fun read(context: android.content.Context): String {
        val encrypted = unseal(context, CIPHER_KEY)
        if (encrypted.isNotBlank()) return encrypted
        val legacyPrefs = context.getSharedPreferences(LEGACY_PREFS, android.content.Context.MODE_PRIVATE)
        val legacy = legacyPrefs.getString(LEGACY_KEY, null).orEmpty()
        if (legacy.isBlank()) return ""
        // Migrate legacy installs, but never keep/use plaintext if migration fails.
        if (!write(context, legacy)) {
            legacyPrefs.edit().remove(LEGACY_KEY).apply()
            return ""
        }
        return legacy
    }

    /** Returns false (and writes nothing) if Keystore cannot seal the keys.
     *  Callers must show an error instead of silently falling back to the SIP
     *  password, which would leak it over the SMS balance API. */
    fun writeSmsCredentials(context: android.content.Context, apiKey: String, secret: String): Boolean {
        return try {
            val encryptedKey = sealValue(apiKey)
            val encryptedSecret = sealValue(secret)
            securePrefs(context).edit()
                .putString(SMS_API_KEY_CIPHER, encryptedKey)
                .putString(SMS_SECRET_CIPHER, encryptedSecret)
                .commit()
        } catch (_: Exception) { false }
    }

    fun readSmsApiKey(context: android.content.Context): String = unseal(context, SMS_API_KEY_CIPHER)
    fun readSmsSecret(context: android.content.Context): String = unseal(context, SMS_SECRET_CIPHER)
}

// Samsung marks the "1" key with a voicemail glyph instead of letters.
private class VoicemailGlyph(context:android.content.Context,color:Int):View(context){
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{
        this.color=color;style=android.graphics.Paint.Style.STROKE;strokeWidth=2.2f
    }
    override fun onDraw(canvas:android.graphics.Canvas){
        val w=width.toFloat();val h=height.toFloat();val r=(h/2f).coerceAtMost(w*0.22f)
        canvas.drawCircle(w*0.32f,h*0.5f,r,paint)
        canvas.drawCircle(w*0.68f,h*0.5f,r,paint)
    }
}
