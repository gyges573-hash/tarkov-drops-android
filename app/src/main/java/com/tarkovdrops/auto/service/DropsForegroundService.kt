package com.tarkovdrops.auto.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.tarkovdrops.auto.R
import com.tarkovdrops.auto.TarkovDropsApp
import com.tarkovdrops.auto.data.AppPrefs
import com.tarkovdrops.auto.data.CampaignScheduleParser
import com.tarkovdrops.auto.data.DropsStateRepository
import com.tarkovdrops.auto.data.ServiceMode
import com.tarkovdrops.auto.data.TargetGame
import com.tarkovdrops.auto.ui.MainActivity
import com.tarkovdrops.auto.webview.BackgroundWebView
import com.tarkovdrops.auto.webview.CampaignRouting
import com.tarkovdrops.auto.webview.ChannelAccess
import com.tarkovdrops.auto.webview.ChannelPlaybackVerifier
import com.tarkovdrops.auto.webview.GqlDropCampaign
import com.tarkovdrops.auto.webview.ParticipantRule
import com.tarkovdrops.auto.webview.SeenCampaign
import com.tarkovdrops.auto.webview.SeenParticipantRule
import com.tarkovdrops.auto.webview.WatchProgress
import com.tarkovdrops.auto.webview.GqlCampaignFetchResult
import com.tarkovdrops.auto.webview.isActiveAt
import com.tarkovdrops.auto.webview.ResourceBlocker
import com.tarkovdrops.auto.webview.TwitchConfig
import com.tarkovdrops.auto.webview.TwitchGqlClient
import com.tarkovdrops.auto.webview.TwitchScripts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

class DropsForegroundService : LifecycleService() {

    private enum class OverlayMode {
        STEALTH_WATCH, // 64x36 physical px, alpha 0.01
        STEALTH_SCAN,  // 360x220 dp, alpha 0.01 (briefly during DOM scan)
        PREVIEW        // 220x130 dp, alpha 0.78
    }

    private enum class CampaignCheckOutcome {
        STARTED_WATCHING,
        INACTIVE,
        TRANSIENT_ERROR
    }

    private lateinit var prefs: AppPrefs
    private var windowManager: WindowManager? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkAllowedFlow = MutableStateFlow(true)

    private var overlayContainer: FrameLayout? = null
    private var watchWebView: BackgroundWebView? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var watchLoopJob: Job? = null
    private var inventoryLoopJob: Job? = null
    private var campaignWaitJob: Job? = null

    private val watchMutex = Mutex()
    private val routingRefreshMutex = Mutex()
    private val inventoryMutex = Mutex()
    private val campaignMutex = Mutex()
    private val instantSwitchSignal = Channel<Unit>(Channel.CONFLATED)
    private var lastStreamEndedSignalAt: Long = 0L

    @Volatile
    private var currentMode: ServiceMode = ServiceMode.IDLE
    @Volatile
    private var activeChannel: String? = null
    private var activeChannelGameKey: String = "eft"
    @Volatile private var activeChannelWasNamed = false
    private var activeNamedAt = 0L
    private var activeNamedGame = ""
    private var activeNamedIds: Set<String> = emptySet()
    @Volatile
    private var preferredBothGameKey: String = "eft"
    private val playbackVerifier = ChannelPlaybackVerifier()
    private var retriedIdentityMismatch = false
    private var lastVideoHeight: Int = 160
    private var lastChatCollapsed: Boolean = true
    private var stallCount: Int = 0
    private var unconfirmedSinceMs = 0L
    @Volatile
    private var isHealthyStreaming: Boolean = false
    private var firstHealthyStreamAtMs: Long = 0L
    private var currentInventoryIntervalMs: Long = INVENTORY_NORMAL_MS
    private var emptyInventoryChecks: Int = 0
    private var loginAlertSent: Boolean = false
    private var lastReadyToClaimAlertCount: Int = 0
    private var peakTotalDropCount: Int = 0
    private var allDoneConfirmStreak: Int = 0
    private var lastAllDoneConfirmAtMs: Long = 0L
    private var pausedAfterAllDropsCompleted: Boolean = false
    private var completedCampaignSignature: String = ""
    private var lastSeenWatchableCampaignIds: Set<String> = emptySet()
    @Volatile private var routingCampaigns: List<GqlDropCampaign> = emptyList()
    private var routingSeen: List<SeenCampaign> = emptyList()
    private var routingPageSeen: List<SeenParticipantRule> = emptyList()
    private val inventoryCompletedAt = linkedMapOf<String, Long>()
    @Volatile private var routingUpdatedAt = 0L
    @Volatile private var routingPageAt = 0L
    @Volatile private var routingPageComplete = false
    @Volatile private var lastRoutingRefreshAttempt = 0L
    @Volatile private var lastInventoryRouteRecoveryAt = 0L
    @Volatile private var verifiedInventoryRouteLabels: Map<String, Boolean> = emptyMap()
    @Volatile private var lastNoRouteLogAt = 0L
    @Volatile private var lastNoRouteReason = ""
    @Volatile private var quickRouteRetryUsed = false
    @Volatile private var startupRouteRetryPending = false
    @Volatile private var lastInventoryWatchTarget: TargetGame? = null
    @Volatile private var lastInventoryWatchPendingAt = 0L
    private var pausedNetworkReason: String = ""
    private var lastCheckTimeStr: String = ""
    private var nextCheckTimeStr: String = ""
    private val scanViewportRefCount = AtomicInteger(0)
    private val isScanningDom: Boolean
        get() = scanViewportRefCount.get() > 0
    private var rendererCrashCount: Int = 0
    private var lastRendererCrashAt: Long = 0L
    private var overlayMissingLogged: Boolean = false
    private val channelCooldowns = ConcurrentHashMap<String, Long>()
    private val shortTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.KOREA)

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val action = intent?.action

        // Always enter foreground promptly for non-stop commands to avoid ForegroundServiceDidNotStartInTimeException
        if (action != ACTION_STOP) {
            startForegroundCompat()
        }

        when (action) {
            ACTION_STOP -> {
                if (prefs.autoWakeEnabled) {
                    val wakeMs = AutoWakeScheduler.scheduleSmartNextWake(this)
                    val whenStr = CampaignScheduleParser.formatShortDateTime(wakeMs)
                    DropsStateRepository.log("실행 중지 (자동 기상 예약: $whenStr)")
                } else {
                    AutoWakeScheduler.cancel(this)
                    DropsStateRepository.log("실행 중지")
                }
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_AUTO_WAKE_CHECK -> {
                if (currentMode == ServiceMode.WATCHING) {
                    return START_NOT_STICKY
                }
                runColdAutoWakeCheck()
                return START_NOT_STICKY
            }
            ACTION_CHECK_INVENTORY -> {
                when (currentMode) {
                    ServiceMode.WAITING_FOR_DROPS, ServiceMode.CHECKING -> {
                        lifecycleScope.launch {
                            DropsStateRepository.update { it.copy(manualBusy = true) }
                            try {
                                if (pausedAfterAllDropsCompleted) {
                                    checkNewDropsAfterCompletion(manual = true)
                                } else {
                                    checkTarkovCampaignNow(manual = true, notifyOnStart = true)
                                }
                            } finally {
                                DropsStateRepository.update { it.copy(manualBusy = false) }
                            }
                        }
                    }
                    ServiceMode.WATCHING -> {
                        lifecycleScope.launch {
                            DropsStateRepository.update { it.copy(manualBusy = true) }
                            try {
                                checkInventoryNow(manual = true)
                            } finally {
                                DropsStateRepository.update { it.copy(manualBusy = false) }
                            }
                        }
                    }
                    ServiceMode.IDLE -> startUnifiedAutoMode(initialLog = true)
                }
                return START_STICKY
            }
            ACTION_SWITCH_CHANNEL -> {
                if (currentMode == ServiceMode.WATCHING) {
                    activeChannel?.let { putOnCooldown(it) }
                    activeChannel = null
                    isHealthyStreaming = false
                    DropsStateRepository.log("채널 수동 전환")
                    instantSwitchSignal.trySend(Unit)
                } else if (currentMode == ServiceMode.IDLE) {
                    stopSelf()
                }
                return START_STICKY
            }
            ACTION_UPDATE_PREVIEW -> {
                if (currentMode == ServiceMode.WATCHING) {
                    watchWebView?.setStealthImageBlocking(!prefs.showPreview)
                    watchWebView?.evaluateJavascript(
                        TwitchScripts.enforceUltraLightJs(stealthThrottleRaf = !prefs.showPreview),
                        null
                    )
                    applyOverlayMode()
                } else if (currentMode == ServiceMode.IDLE) {
                    stopSelf()
                }
                return START_STICKY
            }
            ACTION_UPDATE_TARGET_GAME -> {
                when (currentMode) {
                    ServiceMode.WAITING_FOR_DROPS, ServiceMode.CHECKING -> {
                        lifecycleScope.launch { checkTarkovCampaignNow(manual = true, notifyOnStart = true) }
                    }
                    ServiceMode.WATCHING -> {
                        val tgt = prefs.targetGame
                        val matchesCurrent = when (tgt) {
                            TargetGame.BOTH -> true
                            TargetGame.EFT_ONLY -> activeChannelGameKey == "eft"
                            TargetGame.ARENA_ONLY -> activeChannelGameKey == "arena"
                        }
                        if (!matchesCurrent) {
                            startUnifiedAutoMode(initialLog = false)
                        } else {
                            refreshServiceNotification()
                        }
                    }
                    ServiceMode.IDLE -> stopSelf()
                }
                return START_STICKY
            }
            ACTION_REFRESH_NETWORK -> {
                if (currentMode == ServiceMode.IDLE) {
                    stopSelf()
                } else {
                    recomputeNetworkState()
                    refreshServiceNotification()
                }
                return START_STICKY
            }
            ACTION_REFRESH_NOTIFICATION -> {
                if (currentMode == ServiceMode.IDLE) {
                    stopSelf()
                } else {
                    refreshServiceNotification()
                }
                return START_STICKY
            }
            else -> {
                startUnifiedAutoMode(initialLog = true)
                return START_STICKY
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            lifecycleScope.launch(Dispatchers.Main) {
                try {
                    watchWebView?.clearCache(false)
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Cold wake check triggered by AutoWakeScheduler while the app/service was completely stopped.
     * Checks if new watchable Drops are available; starts watching if yes, otherwise reschedules and stops immediately (0% idle battery).
     */
    private fun runColdAutoWakeCheck() {
        currentMode = ServiceMode.CHECKING
        pausedAfterAllDropsCompleted = false
        completedCampaignSignature = prefs.completedCampaignSignature
        registerNetworkMonitor()
        recomputeNetworkState()
        ensureOverlayContainer()
        applyOverlayMode()

        DropsStateRepository.log("예약 기상: 새 드롭스 시작 여부 확인 중")
        DropsStateRepository.update {
            it.copy(
                mode = ServiceMode.CHECKING,
                currentChannel = "예약 확인 중",
                playerState = "새 드롭스 여부 자동 확인 중",
                perfStatsText = "영상 OFF · 자동 기상 체크"
            )
        }
        refreshServiceNotification()

        campaignWaitJob?.cancel()
        campaignWaitJob = lifecycleScope.launch {
            var (allowed, reason) = isNetworkAllowed()
            if (!allowed) {
                // Brief grace wait after Doze wakeup for Wi-Fi / cellular socket recovery
                withTimeoutOrNull(8_000L) {
                    networkAllowedFlow.first { it }
                }
                val rechecked = isNetworkAllowed()
                allowed = rechecked.first
                reason = rechecked.second
            }
            val loggedIn = TwitchConfig.isLoggedIn()
            prefs.hasTwitchSession = loggedIn
            if (!allowed || !loggedIn) {
                DropsStateRepository.log("예약 기상 보류 (${if (!allowed) reason else "로그인 필요"}) -> 재예약")
                AutoWakeScheduler.scheduleSmartNextWake(this@DropsForegroundService, "재확인 예약")
                stopSelf()
                return@launch
            }

            // First check /drops/campaigns (expands Tarkov accordion to parse exact end dates too)
            var campOutcome = checkTarkovCampaignNow(
                manual = false,
                notifyOnStart = true,
                allowStartIfAlreadyCompletedSig = false
            )
            if (campOutcome == CampaignCheckOutcome.TRANSIENT_ERROR && startupRouteRetryPending) {
                delay(ROUTE_QUICK_RETRY_MS)
                campOutcome = checkTarkovCampaignNow(manual=false, notifyOnStart=true, allowStartIfAlreadyCompletedSig=false)
            }
            if (campOutcome == CampaignCheckOutcome.STARTED_WATCHING) {
                return@launch
            }
            if (campOutcome == CampaignCheckOutcome.TRANSIENT_ERROR && startupRouteRetryPending) {
                // Cold wake performs at most one quick and one regular bounded retry.
                // A still-unresolved page is not a confirmed empty campaign; schedule the next normal wake.
                nextCheckTimeStr = formatTimeOffset(CAMPAIGN_RETRY_ERROR_MS)
                refreshServiceNotification()
                delay(CAMPAIGN_RETRY_ERROR_MS)
                campOutcome = checkTarkovCampaignNow(manual=false, notifyOnStart=true, allowStartIfAlreadyCompletedSig=false)
                if (campOutcome == CampaignCheckOutcome.STARTED_WATCHING) return@launch
            }

            // No new watchable drops right now -> schedule next alarm and shut down cleanly to save 100% battery
            val wakeMs = AutoWakeScheduler.scheduleSmartNextWake(this@DropsForegroundService)
            val whenStr = CampaignScheduleParser.formatShortDateTime(wakeMs)
            DropsStateRepository.log(if (campOutcome == CampaignCheckOutcome.TRANSIENT_ERROR) "캠페인 확인 실패 -> 다음 자동 확인 $whenStr" else "새 드롭스 없음 -> 절전 종료 (다음 자동 기상: $whenStr)")
            stopSelf()
        }
    }

    private fun startUnifiedAutoMode(initialLog: Boolean) {
        currentMode = ServiceMode.CHECKING
        activeChannel = null
        loginAlertSent = false
        emptyInventoryChecks = 0
        peakTotalDropCount = 0
        allDoneConfirmStreak = 0
        lastAllDoneConfirmAtMs = 0L
        firstHealthyStreamAtMs = 0L
        pausedAfterAllDropsCompleted = false
        completedCampaignSignature = ""
        pausedNetworkReason = ""

        startForegroundCompat()

        watchLoopJob?.cancel()
        inventoryLoopJob?.cancel()
        campaignWaitJob?.cancel()
        destroyWatchWebViewOnly()
        releaseWakeLock()

        registerNetworkMonitor()
        recomputeNetworkState()
        ensureOverlayContainer()
        applyOverlayMode()

        DropsStateRepository.update {
            it.copy(
                mode = ServiceMode.CHECKING,
                currentChannel = "확인 중",
                needsLogin = false,
                playerState = "공식 드롭스 캠페인 확인 중",
                dropProgressText = "트위치 캠페인 조회 중...",
                perfStatsText = "영상 OFF · 캠페인 확인 중"
            )
        }
        refreshServiceNotification()

        if (initialLog) {
            DropsStateRepository.log("시작 (${prefs.targetGame.shortBadge}) · 캠페인 확인 중")
        }

        campaignWaitJob = lifecycleScope.launch {
            runCampaignWaitLoop()
        }
    }

    private suspend fun runCampaignWaitLoop(allowInitialQuickRetry: Boolean = true) {
        var firstCheck = true
        var startupQuickUsed = !allowInitialQuickRetry
        while (lifecycleScope.isActive &&
            (currentMode == ServiceMode.CHECKING || currentMode == ServiceMode.WAITING_FOR_DROPS)
        ) {
            val (allowed, reason) = isNetworkAllowed()
            if (!allowed) {
                currentMode = ServiceMode.WAITING_FOR_DROPS
                pausedNetworkReason = reason
                DropsStateRepository.update {
                    it.copy(
                        mode = ServiceMode.WAITING_FOR_DROPS,
                        currentChannel = "대기 중 (방송 OFF)",
                        dropProgressText = "네트워크 대기 중 ($reason)",
                        playerState = "일시정지 · $reason"
                    )
                }
                refreshServiceNotification()
                networkAllowedFlow.first { it }
                pausedNetworkReason = ""
                continue
            }

            if (!TwitchConfig.isLoggedIn()) {
                handleLoginExpired()
                delay(60_000L)
                continue
            }

            val outcome = checkTarkovCampaignNow(manual = false, notifyOnStart = !firstCheck)
            firstCheck = false

            when (outcome) {
                CampaignCheckOutcome.STARTED_WATCHING -> return
                CampaignCheckOutcome.TRANSIENT_ERROR -> {
                    val retry = if (startupRouteRetryPending && !startupQuickUsed) { startupQuickUsed=true; ROUTE_QUICK_RETRY_MS } else CAMPAIGN_RETRY_ERROR_MS
                    nextCheckTimeStr = formatTimeOffset(retry)
                    refreshServiceNotification()
                    delay(retry)
                }
                CampaignCheckOutcome.INACTIVE -> {
                    nextCheckTimeStr = formatTimeOffset(CAMPAIGN_POLL_INTERVAL_MS)
                    refreshServiceNotification()
                    delay(CAMPAIGN_POLL_INTERVAL_MS)
                }
            }
        }
    }

    private suspend fun checkTarkovCampaignNow(
        manual: Boolean,
        notifyOnStart: Boolean,
        allowStartIfAlreadyCompletedSig: Boolean = true
    ): CampaignCheckOutcome = campaignMutex.withLock {
        startupRouteRetryPending = false
        val (allowed, _) = isNetworkAllowed()
        if (!allowed || !TwitchConfig.isLoggedIn()) return@withLock CampaignCheckOutcome.TRANSIENT_ERROR

        val targetGame = prefs.targetGame
        if (manual) {
            DropsStateRepository.log("캠페인 확인 중 (${targetGame.shortBadge})")
        }

        var result: JSONObject? = null

        // Stage 0 (Ultra-Fast, ~0.1~0.3s, zero WebView): Direct official Twitch GQL query
        val extraLogins = buildList {
            addAll(prefs.preferredStreamersList())
            activeChannel?.let { add(it) }
        }
        val gqlRes = TwitchGqlClient.fetchDropsCampaigns(targetGame, extraLogins = extraLogins)
        if (gqlRes.ok) rememberRouting(gqlRes.campaigns, null, targetGame)
        if (gqlRes.authExpired) {
            result = JSONObject().put("loggedOut", true)
        } else if (gqlRes.ok && (gqlRes.campaigns.isNotEmpty() || gqlRes.totalCampaignsOnTwitch > 0)) {
            val allWatchable = CampaignRouting.active(routingCampaigns, targetGame, System.currentTimeMillis())
            lastSeenWatchableCampaignIds = allWatchable.map { it.id }.toSet()
            val activeWatchable = allWatchable.filter { it.watchProgress != WatchProgress.COMPLETE }
            val eftCamps = activeWatchable.filter { it.gameKey == "eft" }
            val arenaCamps = activeWatchable.filter { it.gameKey == "arena" }
            val endArr = org.json.JSONArray()
            for (c in activeWatchable) {
                if (c.endAtMs != null) {
                    endArr.put(Instant.ofEpochMilli(c.endAtMs).toString())
                }
            }
            val eftActive = eftCamps.isNotEmpty()
            val arenaActive = arenaCamps.isNotEmpty()
            val isActive = when (targetGame) {
                TargetGame.EFT_ONLY -> eftActive
                TargetGame.ARENA_ONLY -> arenaActive
                TargetGame.BOTH -> eftActive || arenaActive
            }
            if (isActive || gqlRes.totalCampaignsOnTwitch > 0) {
                result = JSONObject().apply {
                    put("loggedOut", false)
                    put("active", isActive)
                    put("eftActive", eftActive)
                    put("arenaActive", arenaActive)
                    put("eftTitle", eftCamps.joinToString(" / ") { it.name })
                    put("arenaTitle", arenaCamps.joinToString(" / ") { it.name })
                    put("totalCampaigns", gqlRes.totalCampaignsOnTwitch)
                    put("endTimeTexts", endArr)
                }
            }
        }

        // A successful direct response can still be a partial campaign list (e.g. one reward-only card).
        // Always reconcile the actual campaign page at startup when authentication succeeded.
        val needParticipantPage = gqlRes.ok && !gqlRes.authExpired
        val directResult = result
        if (result == null || needParticipantPage) withScanViewport {
            var tempWebView: BackgroundWebView? = null
            try {
                tempWebView = withContext(Dispatchers.Main) {
                    ensureOverlayContainer()
                    createManagedWebView(
                        isWatchView = false,
                        useResourceBlocker = false
                    ).apply {
                        setStealthImageBlocking(false)
                        alpha = if (prefs.showPreview) 0.01f else 0.5f
                        overlayContainer?.addView(
                            this,
                            0,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                }

                // Stage 1 (Fast Path, ~2.5s): Check live DropsEnabled streams directly on EFT / Arena directory first.
                // Much faster than scrolling 60+ games on /drops/campaigns (especially when Korean 'ㅇ' sorts near the bottom).
                var dirEftActive = false
                var dirArenaActive = false
                val checkEft = targetGame != TargetGame.ARENA_ONLY
                val checkArena = targetGame != TargetGame.EFT_ONLY

                if (checkEft && !needParticipantPage) {
                    withContext(Dispatchers.Main) {
                        tempWebView.loadUrl(TwitchConfig.TARKOV_DROPS_DIRECTORY_URL)
                    }
                    val d = pollUntilReady(initialDelayMs = 1_800L, stepMs = 800L, maxAttempts = 4) {
                        val j = evalWebViewJson(tempWebView, TwitchScripts.EXTRACT_CHANNELS_JS)
                        val ready = j != null && (
                            j.optBoolean("dropsLikelyActive", false) ||
                                (j.optJSONArray("channels")?.length() ?: 0) >= 3
                            )
                        j to ready
                    }
                    if (d != null && d.optBoolean("dropsLikelyActive", false)) {
                        dirEftActive = true
                    }
                }

                if (!dirEftActive && checkArena && !needParticipantPage) {
                    withContext(Dispatchers.Main) {
                        tempWebView.loadUrl(TwitchConfig.ARENA_DROPS_DIRECTORY_URL)
                    }
                    val d = pollUntilReady(initialDelayMs = 1_800L, stepMs = 800L, maxAttempts = 4) {
                        val j = evalWebViewJson(tempWebView, TwitchScripts.EXTRACT_CHANNELS_JS)
                        val ready = j != null && (
                            j.optBoolean("dropsLikelyActive", false) ||
                                (j.optJSONArray("channels")?.length() ?: 0) >= 2
                            )
                        j to ready
                    }
                    if (d != null && d.optBoolean("dropsLikelyActive", false)) {
                        dirArenaActive = true
                    }
                }

                if (dirEftActive || dirArenaActive) {
                    result = JSONObject().apply {
                        put("loggedOut", false)
                        put("active", true)
                        put("eftActive", dirEftActive)
                        put("arenaActive", dirArenaActive)
                        put("eftTitle", if (dirEftActive) "Escape from Tarkov DropsEnabled 라이브 감지" else "")
                        put("arenaTitle", if (dirArenaActive) "Escape from Tarkov: Arena DropsEnabled 라이브 감지" else "")
                        put("totalCampaigns", 0)
                    }
                }
                val directoryResult = result
                if (result == null || needParticipantPage || !gqlRes.ok) {
                    // Stage 2 (Fallback): Check /drops/campaigns directly (catches brand-new campaigns with few live streamers
                    // and expands matching Tarkov/Arena accordions for exact schedule dates).
                    result = if (loadCampaignDiscoveryPage(tempWebView)) scanCampaignPageAll(tempWebView, targetGame) else null
                    // Keep directory activity AND page metadata, even if the page is only partially loaded.
                    result = CampaignRouting.mergePageCheck(directoryResult, result)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Optional participant metadata failure: keep the already known campaign and existing retry flow.
                result = directResult ?: result
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    tempWebView?.let { wv ->
                        try {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            overlayContainer?.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        val page = result
        if (page != null && !page.optBoolean("loggedOut", false)) {
            val pageCampaigns = TwitchGqlClient.parsePageCampaigns(page.optJSONArray("gqlCampaigns"), targetGame, System.currentTimeMillis())
            var pageRules = CampaignRouting.parseRules(page.optJSONArray("participantRules"), targetGame)
            var mergedCampaigns=CampaignRouting.merge(gqlRes.campaigns,pageCampaigns)
            if(!page.optBoolean("routingScanComplete",false)&&pageRules.none{!it.unrestricted}) {
                val recovery=discoverInventoryRoutes(targetGame,mergedCampaigns)
                mergedCampaigns=recovery.campaigns;pageRules=pageRules+recovery.rules
            }
            rememberRouting(mergedCampaigns, pageRules, targetGame, page.optBoolean("routingScanComplete", false))
            val pendingGames = CampaignRouting.pendingPageGames(mergedCampaigns, targetGame,
                System.currentTimeMillis(),pageRules,recentInventoryCompleted(System.currentTimeMillis()))
            for (game in listOf("eft","arena")) if (game !in pendingGames) {
                page.put(game + "Active",false);page.put(game + "Title","")
            }
            page.put("active",pendingGames.isNotEmpty())
            if (pendingGames.isEmpty()) page.put("endTimeTexts",org.json.JSONArray())

        } else {
            val recovery=if(page?.optBoolean("loggedOut",false)==true) InventoryRouteRecovery(gqlRes.campaigns,emptyList()) else discoverInventoryRoutes(targetGame,gqlRes.campaigns)
            rememberRouting(recovery.campaigns,recovery.rules,targetGame,false)
            if(recovery.rules.isNotEmpty()) {
                val games=recovery.rules.map{it.gameKey}.toSet()
                result=JSONObject().put("active",true).put("eftActive","eft" in games).put("arenaActive","arena" in games)
                    .put("eftTitle",if("eft" in games) "확인된 인벤토리 캠페인" else "").put("arenaTitle",if("arena" in games) "확인된 인벤토리 캠페인" else "")
            }
        }
        val res = CampaignRouting.mergePageCheck(directResult, result)
        if (res == null) {
            currentMode = ServiceMode.WAITING_FOR_DROPS
            lastCheckTimeStr = formatTimeOffset(0L)
            nextCheckTimeStr = formatTimeOffset(CAMPAIGN_RETRY_ERROR_MS)
            DropsStateRepository.update {
                it.copy(
                    mode = ServiceMode.WAITING_FOR_DROPS,
                    currentChannel = "대기 중 (방송 OFF)",
                    playerState = "캠페인 응답 지연 · 1분 후 재확인"
                )
            }
            refreshServiceNotification()
            if (manual) DropsStateRepository.log("캠페인 조회 실패 · 1분 후 재시도")
            return@withLock CampaignCheckOutcome.TRANSIENT_ERROR
        }

        if (res.optBoolean("loggedOut", false)) {
            handleLoginExpired()
            return@withLock CampaignCheckOutcome.TRANSIENT_ERROR
        }

        val active = res.optBoolean("active", false)
        val eftActive = res.optBoolean("eftActive", false)
        val arenaActive = res.optBoolean("arenaActive", false)
        val eftTitle = res.optString("eftTitle", "")
        val arenaTitle = res.optString("arenaTitle", "")
        val total = res.optInt("totalCampaigns", 0)
        lastCheckTimeStr = formatTimeOffset(0L)
        val startupNow = System.currentTimeMillis()
        val currentPendingInventory = lastInventoryWatchTarget == targetGame && lastInventoryWatchPendingAt > 0L &&
            startupNow - lastInventoryWatchPendingAt in 0..900_000L
        val unresolvedTarget = CampaignRouting.hasActiveTargetCatalog(routingCampaigns, targetGame, startupNow) ||
            res.optBoolean("participantScopeUnresolved", false) || res.optInt("targetCollapsedCount",0)>0
        // A partial lookup can hide additional target cards even when the only direct record is paid-only.
        // A complete foreign/no-target traversal can still settle inactive, with no use of global campaign count.
        val lookupFailed = !gqlRes.ok || !res.optBoolean("routingTraversalComplete", false)
        if (CampaignRouting.needsStartupRetry(active, routingPageComplete, unresolvedTarget, currentPendingInventory, lookupFailed)) {
            startupRouteRetryPending = true
            currentMode = ServiceMode.WAITING_FOR_DROPS
            DropsStateRepository.update { it.copy(mode=ServiceMode.WAITING_FOR_DROPS, currentChannel="확인 중 (재생 OFF)",
                playerState="캠페인 확인 중 · 재검색 대기",dropProgressText="시청 가능한 캠페인 추가 확인 필요") }
            refreshServiceNotification()
            DropsStateRepository.log("캠페인 확인 미완료 · 재검색 대기 (대상 정보 $unresolvedTarget, 인벤토리 진행 $currentPendingInventory)")
            return@withLock CampaignCheckOutcome.TRANSIENT_ERROR
        }
        recordCampaignEndDates(res)

        if (active) {
            val detectedLabel = when {
                targetGame == TargetGame.ARENA_ONLY || (!eftActive && arenaActive) -> "타르코프 아레나"
                targetGame == TargetGame.EFT_ONLY || (eftActive && !arenaActive) -> "타르코프 본편"
                else -> "타르코프 본편·아레나"
            }

            preferredBothGameKey = if (!eftActive && arenaActive) "arena" else "eft"

            val titleSummary = listOfNotNull(
                eftTitle.takeIf { it.isNotBlank() && targetGame != TargetGame.ARENA_ONLY }?.let { "[본편] $it" },
                arenaTitle.takeIf { it.isNotBlank() && targetGame != TargetGame.EFT_ONLY }?.let { "[아레나] $it" }
            ).joinToString(" / ").ifBlank { "$detectedLabel 드롭스" }

            // During cold auto-wake check (:01/:31):
            // 1) If the calendar day has changed (e.g. 00:01 next day -> Day 3 opens!), NEVER skip!
            //    (Never let a long-running Sub/Quest end date like 1/5 block tomorrow's daily drops!)
            // 2) On the SAME calendar day after completing drops:
            //    - If GQL shows a brand-new watchable campaign ID not in completedCampaignIds (e.g. Arena launched today!), start immediately!
            //    - If GQL shows only already-completed campaign IDs, return INACTIVE in ~0.1s with ZERO WebView!
            //    - Otherwise fall back to /drops/inventory check.
            val todayKey = LocalDate.now().toString()
            val completedSameDay = prefs.completedDayKey.isNotBlank() && prefs.completedDayKey == todayKey
            if (!allowStartIfAlreadyCompletedSig) {
                if (completedSameDay) {
                    val savedIds = prefs.completedCampaignIds
                    val currentIds = lastSeenWatchableCampaignIds
                    val hasBrandNewGqlId = currentIds.isNotEmpty() && savedIds.isNotEmpty() &&
                        currentIds.any { it !in savedIds }

                    if (!hasBrandNewGqlId) {
                        val now = System.currentTimeMillis()
                        if (CampaignRouting.canSkipColdInventory(currentIds,savedIds,routingCampaigns,targetGame,now,pageRulesAt(now),routingPageComplete)) {
                            DropsStateRepository.log("예약 확인: 오늘 드롭스 완료됨(신규 캠페인 없음) -> 웹뷰 없이 절전 복귀")
                            return@withLock CampaignCheckOutcome.INACTIVE
                        }

                        var inventoryEvidence = CampaignRouting.ColdInventoryEvidence.UNKNOWN
                        withScanViewport {
                            var invWv: BackgroundWebView? = null
                            try {
                                invWv = withContext(Dispatchers.Main) {
                                    ensureOverlayContainer()
                                    createManagedWebView(
                                        isWatchView = false,
                                        useResourceBlocker = true
                                    ).apply {
                                        setStealthImageBlocking(true)
                                        alpha = if (prefs.showPreview) 0.01f else 0.5f
                                        overlayContainer?.addView(
                                            this,
                                            0,
                                            FrameLayout.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT
                                            )
                                        )
                                        loadUrl(TwitchConfig.TWITCH_INVENTORY_URL)
                                    }
                                }
                                val invJs = TwitchScripts.scanInventoryJs(targetGame.jsMode)
                                val invRes = pollUntilReady(initialDelayMs = 3_000L, stepMs = 1_200L, maxAttempts = 4) {
                                    val r = evalWebViewJson(invWv, invJs)
                                    val ready = r?.optBoolean("loggedOut", false) == true ||
                                        CampaignRouting.coldInventoryEvidence(r) != CampaignRouting.ColdInventoryEvidence.UNKNOWN
                                    r to ready
                                }
                                recordCampaignEndDates(invRes)
                                inventoryEvidence = CampaignRouting.coldInventoryEvidence(invRes)
                            } finally {
                                withContext(NonCancellable + Dispatchers.Main.immediate) {
                                    invWv?.let { wv ->
                                        try {
                                            wv.stopLoading()
                                            wv.loadUrl("about:blank")
                                            overlayContainer?.removeView(wv)
                                            wv.destroy()
                                        } catch (_: Exception) {
                                        }
                                    }
                                }
                            }
                        }
                        when(inventoryEvidence) {
                            CampaignRouting.ColdInventoryEvidence.PENDING -> Unit // existing strict route selection still gates playback
                            CampaignRouting.ColdInventoryEvidence.NO_PENDING -> {
                                DropsStateRepository.log("자동 확인: 현재 인벤토리 진행 보상 없음 · 다음 확인 대기")
                                return@withLock CampaignCheckOutcome.INACTIVE
                            }
                            CampaignRouting.ColdInventoryEvidence.UNKNOWN -> {
                                startupRouteRetryPending=true
                                currentMode=ServiceMode.WAITING_FOR_DROPS
                                DropsStateRepository.update { it.copy(mode=ServiceMode.WAITING_FOR_DROPS, currentChannel="확인 중 (재생 OFF)", playerState="인벤토리 확인 중 · 재검색 대기") }
                                refreshServiceNotification()
                                DropsStateRepository.log("현재 인벤토리 확인 미완료 · 재검색 대기")
                                return@withLock CampaignCheckOutcome.TRANSIENT_ERROR
                            }
                        }
                    }
                }
                // New calendar day (e.g. 00:01) or new watchable campaign/drop detected -> clear completed lock!
                prefs.completedCampaignSignature = ""
                prefs.completedCampaignEndMs = 0L
                prefs.completedDayKey = ""
                prefs.completedCampaignIds = emptySet()
                completedCampaignSignature = ""
            }

            val campaignKey = "${targetGame.jsMode}:${titleSummary.take(70)}"
            val isNewCampaign = prefs.lastNotifiedCampaignKey != campaignKey
            prefs.lastNotifiedCampaignKey = campaignKey
            if (isNewCampaign) {
                prefs.completedCampaignSignature = ""
                completedCampaignSignature = ""
            }

            DropsStateRepository.log("드롭스 감지: $titleSummary -> 시청 시작")

            if (notifyOnStart || isNewCampaign) {
                postAlertNotification(
                    NOTIFICATION_ID_DROPS_STARTED,
                    "$detectedLabel 드롭스 시작됨",
                    "$titleSummary · 자동 시청을 시작합니다."
                )
            }

            withContext(Dispatchers.Main) {
                enterWatchingMode()
            }
            return@withLock CampaignCheckOutcome.STARTED_WATCHING
        } else {
            val wasChecking = currentMode == ServiceMode.CHECKING
            currentMode = ServiceMode.WAITING_FOR_DROPS
            nextCheckTimeStr = formatTimeOffset(CAMPAIGN_POLL_INTERVAL_MS)
            withContext(Dispatchers.Main) { applyOverlayMode() }

            val msg = "진행 중인 [${targetGame.shortBadge}] 드롭스 없음 (확인 $lastCheckTimeStr · 활성 게임 ${total}개)"
            DropsStateRepository.update {
                it.copy(
                    mode = ServiceMode.WAITING_FOR_DROPS,
                    currentChannel = "대기 중 (방송 OFF)",
                    dropProgressText = msg,
                    playerState = "드롭스 시작 대기 · 다음 확인 $nextCheckTimeStr",
                    perfStatsText = "영상 OFF · 오버레이 OFF · 10분 주기"
                )
            }
            refreshServiceNotification()
            if (manual || wasChecking) {
                DropsStateRepository.log("드롭스 미진행 -> 대기 모드 전환 (다음 확인 $nextCheckTimeStr)")
            }
            return@withLock CampaignCheckOutcome.INACTIVE
        }
    }

    private fun enterWatchingMode() {
        campaignWaitJob?.cancel()

        if (currentMode == ServiceMode.WATCHING && watchLoopJob?.isActive == true) {
            watchWebView?.setStealthImageBlocking(!prefs.showPreview)
            applyOverlayMode()
            refreshServiceNotification()
            return
        }

        currentMode = ServiceMode.WATCHING
        ResourceBlocker.resetStats()
        registerNetworkMonitor()
        recomputeNetworkState()
        acquireWakeLock()
        setupOverlayAndWatchWebView()

        loginAlertSent = false
        emptyInventoryChecks = 0
        lastReadyToClaimAlertCount = 0
        pausedNetworkReason = ""
        stallCount = 0
        playbackVerifier.begin(null)
        isHealthyStreaming = false
        firstHealthyStreamAtMs = 0L
        allDoneConfirmStreak = 0
        lastAllDoneConfirmAtMs = 0L
        quickRouteRetryUsed = false
        currentInventoryIntervalMs = INVENTORY_NORMAL_MS

        DropsStateRepository.update {
            it.copy(
                mode = ServiceMode.WATCHING,
                needsLogin = false,
                playerState = "채널 탐색 중",
                dropProgressText = if (it.dropProgressText.contains("캠페인 조회")) {
                    "시청 시작 · 드롭스 진행률 불러오는 중..."
                } else {
                    it.dropProgressText
                },
                perfStatsText = buildPerfSummary()
            )
        }
        refreshServiceNotification()

        if (!Settings.canDrawOverlays(this)) {
            DropsStateRepository.log("안내: '다른 앱 위에 표시' 권한 허용 시 유튜브 시청 중 일시정지 방지")
        }

        watchLoopJob = lifecycleScope.launch {
            runWatchLoop()
        }

        inventoryLoopJob = lifecycleScope.launch {
            delay(12_000L)
            while (isActive && currentMode == ServiceMode.WATCHING) {
                if (networkAllowedFlow.value) {
                    checkInventoryNow(manual = false)
                }
                delay(currentInventoryIntervalMs)
            }
        }
    }

    private fun formatTimeOffset(offsetMs: Long): String =
        shortTimeFmt.format(
            Instant.ofEpochMilli(System.currentTimeMillis() + offsetMs)
                .atZone(ZoneId.systemDefault())
        )

    private fun recordCampaignEndDates(json: JSONObject?) {
        val arr = json?.optJSONArray("endTimeTexts") ?: return
        val texts = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) texts.add(s)
        }
        if (texts.isEmpty()) return
        val earliestEnd = CampaignScheduleParser.findEarliestFutureEndMs(texts) ?: return
        val prevEnd = prefs.knownCampaignEndMs
        if (kotlin.math.abs(earliestEnd - prevEnd) > 2 * 60 * 1000L) {
            prefs.knownCampaignEndMs = earliestEnd
            val endStr = CampaignScheduleParser.formatShortDateTime(earliestEnd)
            val wakeMs = if (prefs.autoWakeEnabled) {
                AutoWakeScheduler.scheduleSmartNextWake(this, "캠페인 갱신 직후")
            } else {
                0L
            }
            val wakeStr = if (wakeMs > 0L) CampaignScheduleParser.formatShortDateTime(wakeMs) else ""
            DropsStateRepository.log(
                if (wakeStr.isNotBlank()) {
                    "드롭스 일정 감지: ${endStr}까지 자동 시청 (다음 자동 기상: $wakeStr)"
                } else {
                    "드롭스 일정 감지: ${endStr}까지 자동 시청"
                }
            )
            postAlertNotification(
                NOTIFICATION_ID_SCHEDULE,
                "드롭스 일정 감지 · ${endStr}까지 자동 시청",
                if (wakeStr.isNotBlank()) {
                    "전체 달성 시 즉시 시청을 중단하고, 다음 드롭스 갱신($wakeStr)에 자동으로 다시 켜집니다."
                } else {
                    "${endStr}까지 자동 시청하며, 전체 달성 시 자동으로 시청을 중단합니다."
                }
            )
            refreshServiceNotification()
        }
    }

    private fun registerNetworkMonitor() {
        if (networkCallback != null) return
        val cm = connectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = recomputeNetworkState()
            override fun onLost(network: Network) = recomputeNetworkState()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                recomputeNetworkState()
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        try {
            connectivityManager?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        networkCallback = null
    }

    private fun recomputeNetworkState() {
        val (allowed, _) = isNetworkAllowed()
        networkAllowedFlow.value = allowed
    }

    private fun startForegroundCompat() {
        val notification = buildLiveNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID_SERVICE,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID_SERVICE, notification)
        }
    }

    private fun refreshServiceNotification() {
        if (currentMode == ServiceMode.IDLE) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID_SERVICE, buildLiveNotification())
    }

    private fun buildLiveNotification(): Notification {
        val status = DropsStateRepository.state.value
        val targetBadge = prefs.targetGame.shortBadge

        val (title, line1, line2, subText) = when {
            status.needsLogin -> NotificationContent(
                title = "트위치 재로그인 필요",
                line1 = "로그인 세션이 만료되었습니다.",
                line2 = "앱을 열어 다시 로그인해 주세요.",
                subText = "로그인 필요"
            )
            pausedNetworkReason.isNotBlank() -> NotificationContent(
                title = "일시정지 · $pausedNetworkReason",
                line1 = "대상: $targetBadge",
                line2 = "네트워크 복구 시 자동으로 재개됩니다.",
                subText = "네트워크 대기"
            )
            currentMode == ServiceMode.CHECKING -> NotificationContent(
                title = "드롭스 캠페인 확인 중",
                line1 = "대상: $targetBadge",
                line2 = "진행 중이면 즉시 시청, 미진행이면 절전 대기",
                subText = "확인 중"
            )
            currentMode == ServiceMode.WAITING_FOR_DROPS -> {
                val timeLine = buildString {
                    if (lastCheckTimeStr.isNotBlank()) append("마지막 확인 $lastCheckTimeStr")
                    if (nextCheckTimeStr.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append("다음 확인 $nextCheckTimeStr")
                    }
                }.ifBlank { "10분 간격 자동 확인" }
                if (pausedAfterAllDropsCompleted) {
                    val ratio = if (status.totalDropCount > 0) {
                        "${status.completedDropCount}/${status.totalDropCount}개"
                    } else {
                        "완료"
                    }
                    val readyLine = if (status.readyToClaimCount > 0) {
                        "수령 대기 ${status.readyToClaimCount}개 · $timeLine"
                    } else {
                        "수령 대기 없음 · $timeLine"
                    }
                    NotificationContent(
                        title = "드롭스 전체 달성 ($ratio) · 시청 중단",
                        line1 = readyLine,
                        line2 = "새 드롭스 시작 시 자동으로 시청을 재개합니다.",
                        subText = "전체 달성"
                    )
                } else {
                    NotificationContent(
                        title = "드롭스 대기 중 (방송 OFF)",
                        line1 = "대상: $targetBadge · $timeLine",
                        line2 = "시작 감지 시 알림 및 자동 시청 시작",
                        subText = "절전 대기"
                    )
                }
            }
            else -> {
                val ch = activeChannel?.let { formatChannelDisplay(it, activeChannelGameKey) }
                val nTitle = if (ch != null) {
                    if (isHealthyStreaming) "시청 중 · $ch (${lastVideoHeight}p 음소거)" else "대상 채널 확인 중 · $ch"
                } else {
                    "방송 탐색 중 · $targetBadge"
                }
                val progLine = status.dropProgressText.lineSequence().firstOrNull()
                    ?.removePrefix("• ")?.trim()
                    ?: "진행률 확인 중"
                val stateLabel = if (isHealthyStreaming) "정상 재생" else "연결/확인 중"
                val subSummary = when {
                    status.totalDropCount > 0 && status.readyToClaimCount > 0 ->
                        "달성 ${status.completedDropCount}/${status.totalDropCount} · 대기 ${status.readyToClaimCount}"
                    status.totalDropCount > 0 ->
                        "달성 ${status.completedDropCount}/${status.totalDropCount}개"
                    status.readyToClaimCount > 0 ->
                        "달성 ${status.readyToClaimCount}개"
                    else -> targetBadge
                }
                val endMs = prefs.knownCampaignEndMs
                val endTag = if (endMs > System.currentTimeMillis()) {
                    " · ${CampaignScheduleParser.formatShortDateTime(endMs)}까지"
                } else {
                    ""
                }
                NotificationContent(
                    title = nTitle,
                    line1 = progLine,
                    line2 = "$stateLabel$endTag (데이터 절약 모드 ${ResourceBlocker.totalBlocked()}건 차단)",
                    subText = subSummary
                )
            }
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val checkIntent = Intent(this, DropsForegroundService::class.java).apply {
            action = ACTION_CHECK_INVENTORY
        }
        val checkPi = PendingIntent.getService(
            this,
            102,
            checkIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, DropsForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val checkLabel = if (currentMode == ServiceMode.WATCHING) "인벤토리 확인" else "지금 확인"
        val expandedText = "$line1\n$line2"

        val builder = NotificationCompat.Builder(this, TarkovDropsApp.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(line1)
            .setSubText(subText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expandedText))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setContentIntent(openPi)
            .addAction(0, checkLabel, checkPi)

        if (currentMode == ServiceMode.WATCHING) {
            val switchIntent = Intent(this, DropsForegroundService::class.java).apply {
                action = ACTION_SWITCH_CHANNEL
            }
            val switchPi = PendingIntent.getService(
                this,
                103,
                switchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "채널 전환", switchPi)
        }

        return builder.addAction(0, "중지", stopPi).build()
    }

    private data class NotificationContent(
        val title: String,
        val line1: String,
        val line2: String,
        val subText: String
    )

    private fun postAlertNotification(
        id: Int,
        title: String,
        content: String,
        openInventoryPopup: Boolean = false
    ) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (openInventoryPopup) {
                putExtra(MainActivity.EXTRA_OPEN_INVENTORY_POPUP, true)
            }
        }
        val openPi = PendingIntent.getActivity(
            this,
            id,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, TarkovDropsApp.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(id, notif)
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "TarkovDropsAuto::WatchWakeLock"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            // Rolling 30-minute lease renewed on each watch health cycle (safe for >12h sessions)
            wakeLock?.acquire(30 * 60 * 1000L)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureOverlayContainer() {
        if (overlayContainer == null) {
            overlayContainer = FrameLayout(this)
        }
    }

    private fun setupOverlayAndWatchWebView() {
        ensureOverlayContainer()

        if (watchWebView == null) {
            watchWebView = createManagedWebView(isWatchView = true).apply {
                setStealthImageBlocking(!prefs.showPreview)
            }
            overlayContainer?.addView(
                watchWebView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        applyOverlayMode()
    }

    private fun destroyWatchWebViewOnly() {
        playbackVerifier.begin(null)
        isHealthyStreaming = false
        try {
            watchWebView?.let { wv ->
                wv.stopLoading()
                wv.loadUrl("about:blank")
                overlayContainer?.removeView(wv)
                wv.destroy()
            }
        } catch (_: Exception) {
        }
        watchWebView = null
    }

    private inner class WatchJsBridge {
        @JavascriptInterface
        @Suppress("UNUSED_PARAMETER")
        fun onStreamEnded(reason: String?) {
            // Marshal off JavaBridge background thread onto Main to prevent data races
            lifecycleScope.launch(Dispatchers.Main) {
                val now = System.currentTimeMillis()
                if (currentMode != ServiceMode.WATCHING || isScanningDom) return@launch
                if (now - lastStreamEndedSignalAt < 8_000L) return@launch
                val currentCh = activeChannel ?: return@launch
                lastStreamEndedSignalAt = now
                // Old document, ad and preview ended callbacks are only health-check hints.
                if (playbackVerifier.ticket().expected != ChannelPlaybackVerifier.normalizeLogin(currentCh)) return@launch
                instantSwitchSignal.trySend(Unit)
            }
        }
    }

    private fun isTwitchHost(rawUrl: String?): Boolean = TwitchConfig.isTwitchHost(rawUrl)

    @SuppressLint("JavascriptInterface")
    private fun createManagedWebView(
        isWatchView: Boolean,
        useResourceBlocker: Boolean = isWatchView,
        useDesktopUserAgent: Boolean = true
    ): BackgroundWebView {
        return BackgroundWebView(this, useDesktopUserAgent = useDesktopUserAgent).apply {
            if (isWatchView) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                addJavascriptInterface(WatchJsBridge(), "TarkovBridge")
            } else {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (!useResourceBlocker) return null
                    val allowImages = isWatchView && prefs.showPreview
                    return ResourceBlocker.shouldBlock(request, allowPreviewImages = allowImages)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val req = request ?: return true
                    val uri = req.url ?: return true
                    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
                    if (scheme == "about") return false
                    if (scheme != "http" && scheme != "https") return true
                    if (!req.isForMainFrame) return false
                    val host = uri.host?.lowercase(Locale.ROOT) ?: return true
                    // Restrict background WebView top-level navigation to Twitch domains
                    return !(host == "twitch.tv" || host.endsWith(".twitch.tv"))
                }

                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    super.onPageStarted(view, url, favicon)
                    if (isWatchView && view != null && view === watchWebView) {
                        playbackVerifier.pageStarted()
                        activeChannel?.let { channel ->
                            if (isHealthyStreaming) {
                                isHealthyStreaming = false
                                updateUnconfirmedChannel(channel, "채널 이동 확인 중")
                            }
                            instantSwitchSignal.trySend(Unit)
                        }
                    }
                    if (isWatchView && isTwitchHost(url)) {
                        view?.evaluateJavascript(
                            TwitchScripts.enforceUltraLightJs(stealthThrottleRaf = !prefs.showPreview),
                            null
                        )
                    } else if (!isWatchView && isTwitchHost(url) && (url?.contains("/drops/campaigns") == true || url?.contains("/drops/inventory") == true)) {
                        view?.evaluateJavascript(TwitchScripts.INSTALL_CAMPAIGN_GQL_TAP_JS, null)
                    }
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                    super.onReceivedError(view,request,error)
                    if (!isWatchView && request?.isForMainFrame == true && request.url.path?.startsWith("/drops/campaigns") == true)
                        DropsStateRepository.log("캠페인 페이지 로드 오류 ${error?.errorCode ?: 0}")
                }
                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                    super.onReceivedHttpError(view,request,errorResponse)
                    if (!isWatchView && request?.isForMainFrame == true && request.url.path?.startsWith("/drops/campaigns") == true)
                        DropsStateRepository.log("캠페인 페이지 HTTP ${errorResponse?.statusCode ?: 0}")
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    if (isWatchView && view != null && view === watchWebView) playbackVerifier.pageCommitted(url, view.url)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (isWatchView && view != null && view === watchWebView) {
                        // Background WebViews may only deliver finish. The JS/current URL must still agree.
                        playbackVerifier.pageCommitted(url, view.url)
                    }
                    CookieManager.getInstance().flush()
                    if (isWatchView && isTwitchHost(url)) {
                        view?.evaluateJavascript(
                            TwitchScripts.enforceUltraLightJs(stealthThrottleRaf = !prefs.showPreview),
                            null
                        )
                    } else if (!isWatchView && isTwitchHost(url) && (url?.contains("/drops/campaigns") == true || url?.contains("/drops/inventory") == true)) {
                        view?.evaluateJavascript(TwitchScripts.INSTALL_CAMPAIGN_GQL_TAP_JS, null)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    if (isWatchView && currentMode == ServiceMode.WATCHING) {
                        val now = System.currentTimeMillis()
                        if (now - lastRendererCrashAt > 10 * 60 * 1000L) {
                            rendererCrashCount = 0
                        }
                        lastRendererCrashAt = now
                        rendererCrashCount += 1

                        if (rendererCrashCount > MAX_RENDERER_RECOVERIES) {
                            DropsStateRepository.log("WebView 렌더러 반복 종료(${rendererCrashCount}회) -> 안전 중지")
                            postAlertNotification(
                                NOTIFICATION_ID_LOGIN,
                                "시청 엔진 보호 중지",
                                "기기 메모리 부족으로 WebView가 반복 종료되어 안전하게 중지했습니다."
                            )
                            lifecycleScope.launch(Dispatchers.Main) {
                                stopSelf()
                            }
                        } else {
                            val backoffMs = minOf(30_000L, 2_000L shl (rendererCrashCount - 1))
                            DropsStateRepository.log("WebView 렌더러 복구 (${rendererCrashCount}/${MAX_RENDERER_RECOVERIES}, ${backoffMs / 1000}초 후)")
                            lifecycleScope.launch(Dispatchers.Main) {
                                destroyWatchWebViewOnly()
                                delay(backoffMs)
                                if (currentMode == ServiceMode.WATCHING) {
                                    recoverWatchWebView()
                                }
                            }
                        }
                    }
                    return true
                }
            }
        }
    }

    private fun recoverWatchWebView() {
        destroyWatchWebViewOnly()
        setupOverlayAndWatchWebView()
        activeChannel?.let { ch ->
            playbackVerifier.begin(ch)
            updateUnconfirmedChannel(ch, "재연결 확인 중")
            watchWebView?.loadUrl(TwitchConfig.channelUrl(ch))
        }
    }

    private fun resolveOverlayMode(): OverlayMode = when {
        isScanningDom -> OverlayMode.STEALTH_SCAN
        currentMode == ServiceMode.WATCHING && prefs.showPreview -> OverlayMode.PREVIEW
        else -> OverlayMode.STEALTH_WATCH
    }

    private fun applyOverlayMode() {
        val wm = windowManager ?: return
        val container = overlayContainer ?: return
        if (!Settings.canDrawOverlays(this)) {
            if (!overlayMissingLogged && currentMode == ServiceMode.WATCHING) {
                overlayMissingLogged = true
                DropsStateRepository.log("경고: '다른 앱 위에 표시' 권한 미허용 · 백그라운드 정지 가능")
            }
            return
        }
        overlayMissingLogged = false

        if (currentMode != ServiceMode.WATCHING && !isScanningDom) {
            try {
                if (container.windowToken != null) {
                    wm.removeViewImmediate(container)
                }
            } catch (_: Exception) {
            }
            return
        }

        val params = buildOverlayLayoutParams(resolveOverlayMode())
        try {
            if (container.windowToken == null) {
                wm.addView(container, params)
            } else {
                wm.updateViewLayout(container, params)
            }
        } catch (_: Exception) {
        }
    }

    private fun buildOverlayLayoutParams(mode: OverlayMode): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        return when (mode) {
            OverlayMode.PREVIEW -> WindowManager.LayoutParams(
                dpToPx(220),
                dpToPx(130),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dpToPx(12)
                y = dpToPx(72)
                alpha = 0.78f
            }
            OverlayMode.STEALTH_SCAN -> WindowManager.LayoutParams(
                dpToPx(360),
                dpToPx(480),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0.01f
            }
            OverlayMode.STEALTH_WATCH -> WindowManager.LayoutParams(
                64,
                36,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0.01f
            }
        }
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).toInt()

    private fun isNetworkAllowed(): Pair<Boolean, String> {
        val cm = connectivityManager ?: return true to ""
        val activeNet = cm.activeNetwork ?: return false to "인터넷 연결 없음"
        val caps = cm.getNetworkCapabilities(activeNet) ?: return false to "네트워크 확인 불가"
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return false to "인터넷 연결 없음"
        }
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
            return false to "Wi-Fi 인증 필요"
        }
        if (prefs.wifiOnly && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return false to "Wi-Fi 대기 중"
        }
        return true to ""
    }

    private suspend fun runWatchLoop() {
        while (lifecycleScope.isActive && currentMode == ServiceMode.WATCHING) {
            val (allowed, reason) = isNetworkAllowed()
            if (!allowed) {
                pausedNetworkReason = reason
                DropsStateRepository.log("일시정지 ($reason)")
                withContext(Dispatchers.Main) {
                    playbackVerifier.begin(null)
                    isHealthyStreaming = false
                    watchWebView?.loadUrl("about:blank")
                }
                releaseWakeLock()
                DropsStateRepository.update {
                    it.copy(
                        playerState = "일시정지 · $reason",
                        perfStatsText = buildPerfSummary()
                    )
                }
                refreshServiceNotification()

                networkAllowedFlow.first { it }
                pausedNetworkReason = ""
                if (currentMode != ServiceMode.WATCHING) return
                acquireWakeLock()
                DropsStateRepository.log("네트워크 복구 · 시청 재개")
                activeChannel = null
                continue
            }

            if (!TwitchConfig.isLoggedIn()) {
                handleLoginExpired()
                delay(45_000L)
                continue
            }

            if (activeChannel == null) {
                // Drain any pending instant-switch signals before opening the next channel
                while (instantSwitchSignal.tryReceive().isSuccess) {
                    // drained
                }
                findAndOpenTargetChannel()
                if (activeChannel != null) {
                    withTimeoutOrNull(HEALTH_RECOVER_MS) { instantSwitchSignal.receive() }
                } else {
                    // Incomplete routing is not a player failure; avoid noisy 12-second retries.
                    withTimeoutOrNull(if (!routingPageComplete && !quickRouteRetryUsed) ROUTE_QUICK_RETRY_MS else ROUTE_WAIT_RETRY_MS) { instantSwitchSignal.receive() }
                }
                continue
            }

            checkWatchHealth()
            if (activeChannel == null) {
                // Zero-delay immediate channel switch when offline/game-change/error/stall is detected
                continue
            }
            acquireWakeLock()
            val nextDelay = if (isHealthyStreaming) HEALTH_STEADY_MS else HEALTH_RECOVER_MS
            withTimeoutOrNull(nextDelay) { instantSwitchSignal.receive() }
        }
    }

    private fun directoryScanPlan(targetGame: TargetGame): List<Pair<String, List<String>>> {
        val eftPair = "eft" to listOf(
            TwitchConfig.TARKOV_DROPS_DIRECTORY_URL,
            TwitchConfig.TARKOV_DIRECTORY_FALLBACK_URL
        )
        val arenaPair = "arena" to listOf(
            TwitchConfig.ARENA_DROPS_DIRECTORY_URL,
            TwitchConfig.ARENA_DIRECTORY_FALLBACK_URL
        )
        return when (targetGame) {
            TargetGame.EFT_ONLY -> listOf(eftPair)
            TargetGame.ARENA_ONLY -> listOf(arenaPair)
            TargetGame.BOTH -> if (preferredBothGameKey == "arena") {
                listOf(arenaPair, eftPair)
            } else {
                listOf(eftPair, arenaPair)
            }
        }
    }

    @Synchronized
    private fun rememberRouting(campaigns: List<GqlDropCampaign>, pageRules: List<ParticipantRule>?, target: TargetGame, pageComplete: Boolean? = null) {
        val now = System.currentTimeMillis()
        val settled = CampaignRouting.settledCampaigns(campaigns, recentInventoryCompleted(now))
        routingSeen = CampaignRouting.retainPartial(routingSeen, settled, target, now)
        applyInventoryCompleted(now)
        if (pageComplete != null) {
            routingPageComplete = pageComplete
            quickRouteRetryUsed = CampaignRouting.quickRetryUsedAfterPage(quickRouteRetryUsed, pageComplete)
            routingPageSeen = CampaignRouting.retainPageRules(routingPageSeen, pageRules.orEmpty(), pageComplete, now)
            if (pageComplete || !pageRules.isNullOrEmpty()) routingPageAt = now
        } else if (now - routingPageAt > 15 * 60_000L) {
            routingPageSeen = emptyList(); routingPageComplete = false
        }
        routingUpdatedAt = now
        lastRoutingRefreshAttempt = now
        val ids = CampaignRouting.active(routingCampaigns, target, now).map { it.id }.toSet()
        if (ids.isNotEmpty()) lastSeenWatchableCampaignIds = ids
    }

    @Synchronized
    private fun recentInventoryCompleted(now: Long): Set<String> {
        inventoryCompletedAt.entries.removeAll { now - it.value !in 0..900_000L }
        return inventoryCompletedAt.keys.toSet()
    }

    @Synchronized
    private fun applyInventoryCompleted(now: Long) {
        val ids = recentInventoryCompleted(now)
        routingSeen = routingSeen.map { seen ->
            if (seen.campaign.id in ids) seen.copy(campaign = seen.campaign.copy(watchProgress = WatchProgress.COMPLETE)) else seen
        }
        routingCampaigns = routingSeen.map { it.campaign }
    }

    @Synchronized
    private fun rememberInventoryCompleted(ids: Set<String>, now: Long): Set<String> {
        ids.forEach { inventoryCompletedAt[it] = now }
        applyInventoryCompleted(now)
        return recentInventoryCompleted(now)
    }

    @Synchronized
    private fun pageRulesAt(now: Long): List<ParticipantRule> {
        val done = recentInventoryCompleted(now)
        val manual=prefs.preferredStreamersList().map { it.lowercase(Locale.ROOT) }.toSet()
        return CampaignRouting.freshPageRules(routingPageSeen, now).filterNot { it.campaignId in done }.mapNotNull { rule ->
            if (!rule.scopeKey.contains("inventory-verified:")) rule else {
                val names=rule.logins.filter { verifiedInventoryRouteLabels[it]==true || (verifiedInventoryRouteLabels[it]==false && it in manual) }
                if(names.isEmpty()) null else rule.copy(logins=names)
            }
        }
    }

    @Synchronized
    private fun refreshActiveNamedProof(channel: String, game: String, now: Long) {
        if (!routeScope(prefs.targetGame, game, now).named(channel)) return
        val currentRules = pageRulesAt(now).filter { it.gameKey == game && channel.lowercase(Locale.ROOT) in it.logins }
        val evidence = routingPageSeen.filter { it.rule in currentRules }
        if (evidence.isNotEmpty()) {
            activeChannelWasNamed = true
            activeNamedAt = evidence.maxOf { it.observedAtMs }
            activeNamedGame = game
            activeNamedIds = evidence.mapNotNull { it.rule.campaignId }.toSet()
        }
    }

    @Synchronized
    private fun retainActiveNamedDuringPartial(channel: String, game: String, now: Long): Boolean {
        if (routingPageComplete || !activeChannelWasNamed || activeNamedGame != game ||
            activeNamedAt <= 0L || now - activeNamedAt !in 0..900_000L) return false
        val done = recentInventoryCompleted(now)
        val rows = pageRulesAt(now)
        // With no stable ID, preserve only this already selected, previously observed
        // channel for the original evidence TTL. Never add it to new candidates.
        return activeNamedIds.isEmpty() || activeNamedIds.any { id ->
            val c = routingCampaigns.firstOrNull { it.id == id }
            val observed = rows.filter { it.campaignId == id && it.gameKey == game }
            id !in done && (c == null || (c.isActiveAt(now) && c.hasWatchableDrops && c.watchProgress != WatchProgress.COMPLETE)) &&
                (observed.isEmpty() || observed.any { channel.lowercase(Locale.ROOT) in it.logins })
        }
    }

    @Synchronized
    private fun routingPreferences(target: TargetGame, now: Long): List<String> {
        if (now - routingUpdatedAt > 15 * 60_000L) return emptyList()
        val games = when (target) {
            TargetGame.EFT_ONLY -> listOf("eft")
            TargetGame.ARENA_ONLY -> listOf("arena")
            TargetGame.BOTH -> listOf(preferredBothGameKey, if (preferredBothGameKey == "eft") "arena" else "eft")
        }
        val page = pageRulesAt(now)
        return games.flatMap { game -> CampaignRouting.preferredChannels(routingCampaigns, target, now, game,
            prefs.preferredStreamersList(), page) }.distinct()
    }

    @Synchronized
    private fun routeScope(target: TargetGame, game: String, now: Long): CampaignRouting.PlaybackScope {
        val campaigns = routingCampaigns.takeIf { now - routingUpdatedAt <= 15 * 60_000L }.orEmpty()
        val page = pageRulesAt(now)
        return CampaignRouting.playbackScope(campaigns, target, now, game, page, routingPageComplete && now - routingPageAt <= 15 * 60_000L)
    }

    private fun anyNamedPending(target: TargetGame, now: Long): Boolean =
        listOf("eft", "arena").any { routeScope(target, it, now).namedPending }

    private fun permitsRoute(target: TargetGame, game: String, login: String, now: Long): Boolean {
        val scope = routeScope(target, game, now)
        return scope.allowsChannel(login, scope.namedPending)
    }

    private fun permitsGeneral(target: TargetGame, game: String, now: Long): Boolean {
        val scope = routeScope(target, game, now)
        return scope.allowsGeneralFallback(scope.namedPending)
    }

    private fun routeEligibilityLabel(channel: String, game: String): String {
        val now = System.currentTimeMillis()
        val target = prefs.targetGame
        val scope = routeScope(target, game, now)
        return when {
            scope.named(channel) && verifiedInventoryRouteLabels[channel.lowercase(Locale.ROOT)]==true -> " · 인벤토리 캠페인 전체 대상 확인"
            scope.named(channel) && verifiedInventoryRouteLabels[channel.lowercase(Locale.ROOT)]==false -> " · 사용자 지정 참여 확인 (전체 겹침 미확인)"
            scope.confirmedNamed(channel) -> " · 지정 캠페인 참여 대상"
            scope.named(channel) -> " · 표시된 지정 채널 (캠페인 확인 중)"
            anyNamedPending(target, now) && scope.independentGeneral -> " · 일반 캠페인만 (지정 대상 아님)"
            !scope.independentGeneral -> " · 캠페인 확인 중"
            else -> ""
        }
    }

    private data class InventoryRouteRecovery(val campaigns: List<GqlDropCampaign>, val rules: List<ParticipantRule>)

    /** Passive inventory lookup is separate from the existing claim path. No reward action is performed. */
    private suspend fun discoverInventoryRoutes(target: TargetGame, existing: List<GqlDropCampaign>): InventoryRouteRecovery {
        val stamp=System.currentTimeMillis()
        if (stamp-lastInventoryRouteRecoveryAt < 60_000L) return InventoryRouteRecovery(existing,emptyList())
        lastInventoryRouteRecoveryAt=stamp
        var inventory: JSONObject?=null
        withScanViewport {
            var wv: BackgroundWebView?=null
            try {
                wv=withContext(Dispatchers.Main.immediate) {
                    createManagedWebView(isWatchView=false,useResourceBlocker=true).apply {
                        setStealthImageBlocking(true)
                        alpha=0.5f
                        overlayContainer?.addView(this,0,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
                    }
                }
                val view=wv ?: return@withScanViewport
                for (step in 0 until 20) {
                    if(withContext(Dispatchers.Main.immediate){view.isAttachedToWindow&&view.width>0&&view.height>0})break
                    delay(100L)
                }
                val attached=withContext(Dispatchers.Main.immediate){view.isAttachedToWindow&&view.width>0&&view.height>0}
                if(attached) {
                    withContext(Dispatchers.Main.immediate){view.loadUrl(TwitchConfig.TWITCH_INVENTORY_URL)}
                    val js=TwitchScripts.scanInventoryJs(target.jsMode)
                    inventory=withTimeoutOrNull(12_000L) {
                        pollUntilReady(initialDelayMs=3000L,stepMs=1100L,maxAttempts=5) {
                            val r=evalWebViewJson(view,js)
                            val ready=r?.optBoolean("loggedOut",false)==true || (r?.optBoolean("pageLoaded",false)==true&&r.optBoolean("targetFound",false)&&r.optInt("inProgressDropCount",0)>0)
                            r to ready
                        }
                    }
                }
            } finally { withContext(NonCancellable+Dispatchers.Main.immediate) { wv?.let { try {it.stopLoading();it.loadUrl("about:blank");overlayContainer?.removeView(it);it.destroy()} catch(_:Exception){} } } }
        }
        val pending=CampaignRouting.pendingInventory(inventory,target)
        val ids=pending.idsByGame.values.flatten().toSet()
        var campaigns=CampaignRouting.merge(existing,TwitchGqlClient.parsePageCampaigns(inventory?.optJSONArray("gqlCampaigns"),target,System.currentTimeMillis()))
        val manual=prefs.preferredStreamersList().map { it.lowercase(Locale.ROOT) }.toSet()
        if((pending.complete && ids.any { id -> campaigns.none { it.id==id && it.hasWatchableDrops } }) || manual.isNotEmpty()) {
            val fetched=TwitchGqlClient.fetchDropsCampaigns(target,extraLogins=manual.toList(),requiredCampaignIds=ids)
            campaigns=CampaignRouting.merge(campaigns,fetched.campaigns)
        }
        val dynamic=if(pending.complete) campaigns.filter { it.id in ids && it.channelAccess==ChannelAccess.RESTRICTED }.flatMap { it.allowedChannelLogins } else emptyList()
        val candidates=(manual.toList()+dynamic).distinct()
        DropsStateRepository.log("인벤토리 경로 확인: 진행 ${pending.progressCount}, 정확 ID ${ids.size}, 전체 확인 ${pending.complete}, 검증 후보 ${candidates.size}")
        if(candidates.isEmpty())return InventoryRouteRecovery(campaigns,emptyList())
        val verified=TwitchGqlClient.verifyInventoryRoutes(target,pending,candidates,manual)
        if(prefs.targetGame!=target)return InventoryRouteRecovery(existing,emptyList())
        val labels=verified.associate { it.login to it.completeCoverage }
        verifiedInventoryRouteLabels=labels
        val rules=mutableListOf<ParticipantRule>()
        for(route in verified) {
            campaigns=CampaignRouting.merge(campaigns,route.campaigns)
            for(c in route.campaigns)rules.add(ParticipantRule(route.game,listOf(route.login),false,c.id,"inventory-verified:${c.id}",true,true))
        }
        // Same campaign may have several independently verified logins; group by exact ID, not game/title.
        val combined=rules.groupBy { it.gameKey to it.campaignId }.values.map { xs -> xs.first().copy(logins=xs.flatMap { it.logins }.distinct()) }
        DropsStateRepository.log("인벤토리 경로 검증: 일치 ${verified.size}, 전체 겹침 ${verified.count{it.completeCoverage}}, 사용자 지정 일부 ${verified.count{!it.completeCoverage}}")
        return InventoryRouteRecovery(campaigns,combined)
    }

    private suspend fun refreshCampaignRouting(target: TargetGame, prefetched: GqlCampaignFetchResult? = null) {
        try {
            routingRefreshMutex.withLock { refreshCampaignRoutingInternal(target, prefetched) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            DropsStateRepository.log("참여 채널 추가 조회 실패 · 기존 시청 유지")
        }
    }

    private suspend fun refreshCampaignRoutingInternal(target: TargetGame, prefetched: GqlCampaignFetchResult?) {
        lastRoutingRefreshAttempt = System.currentTimeMillis()
        val previous = routingPreferences(target, lastRoutingRefreshAttempt)
        val fetch = prefetched ?: TwitchGqlClient.fetchDropsCampaigns(target,
            extraLogins = prefs.preferredStreamersList() + listOfNotNull(activeChannel))
        if (fetch.authExpired) return // existing inventory path handles login/error
        var campaigns = fetch.campaigns
        var rules: List<ParticipantRule>? = null
        var pageComplete = false
        // Reconcile the campaign page on the existing bounded refresh cadence; a known
        // unrestricted direct result does not prove no other campaign exists.
        run {
            withScanViewport {
                var wv: BackgroundWebView? = null
                try {
                    wv = withContext(Dispatchers.Main) {
                        ensureOverlayContainer()
                        createManagedWebView(isWatchView = false, useResourceBlocker = false).apply {
                            setStealthImageBlocking(false)
                            alpha = if (prefs.showPreview) 0.01f else 0.5f
                            overlayContainer?.addView(this, 0, FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        }
                    }
                    val pageResult = if (loadCampaignDiscoveryPage(wv)) scanCampaignPageAll(wv, target) else null
                    if (pageResult != null && !pageResult.optBoolean("loggedOut", false)) {
                        campaigns = CampaignRouting.merge(campaigns,
                            TwitchGqlClient.parsePageCampaigns(pageResult.optJSONArray("gqlCampaigns"), target, System.currentTimeMillis()))
                        rules = CampaignRouting.parseRules(pageResult.optJSONArray("participantRules"), target)
                        pageComplete = pageResult.optBoolean("routingScanComplete", false)
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        wv?.let { view ->
                            try { view.stopLoading(); view.loadUrl("about:blank"); overlayContainer?.removeView(view); view.destroy() }
                            catch (_: Exception) { }
                        }
                    }
                }
            }
        }
        if (prefs.targetGame != target) return
        if(!pageComplete && rules.orEmpty().none{!it.unrestricted}) {
            val recovery=discoverInventoryRoutes(target,campaigns)
            campaigns=recovery.campaigns;rules=rules.orEmpty()+recovery.rules
        }
        rememberRouting(campaigns, rules.orEmpty(), target, pageComplete)
        if (!fetch.ok && campaigns.isEmpty() && rules.isNullOrEmpty()) return
        val now = System.currentTimeMillis()
        val candidates = routingPreferences(target, now).filter { !isOnCooldown(it, now) }
        val previousEligible = previous.filter { !isOnCooldown(it, now) }
        watchMutex.withLock {
            val current = activeChannel?.lowercase(Locale.ROOT)
            if (currentMode == ServiceMode.WATCHING && current != null &&
                CampaignRouting.shouldSwitchAfterRefresh(current, previousEligible, candidates,
                    retainActiveNamedDuringPartial(current, activeChannelGameKey, now))) {
                DropsStateRepository.log("지정 채널 갱신됨 · 새 우선순위 채널 우선 확인")
                activeChannel = null
                loadWatchUrl("about:blank")
                instantSwitchSignal.trySend(Unit)
            }
        }
    }

    private suspend fun findAndOpenTargetChannel() {
        val targetGame = prefs.targetGame
        val refreshAt = System.currentTimeMillis()
        val quickRetry = !routingPageComplete && !quickRouteRetryUsed
        val delayBeforeRefresh = if (quickRetry) ROUTE_QUICK_RETRY_MS else ROUTE_WAIT_RETRY_MS
        if (refreshAt - lastRoutingRefreshAttempt >= delayBeforeRefresh && (!routingPageComplete || refreshAt - routingPageAt > 15 * 60_000L)) {
            if (quickRetry) quickRouteRetryUsed = true
            refreshCampaignRouting(targetGame)
        }
        watchMutex.withLock {
        if (currentMode != ServiceMode.WATCHING || prefs.targetGame != targetGame || activeChannel != null) return@withLock
        isHealthyStreaming = false
        DropsStateRepository.update {
            it.copy(
                playerState = "채널 탐색 중 (${targetGame.shortBadge})",
                perfStatsText = buildPerfSummary()
            )
        }
        refreshServiceNotification()

        withContext(Dispatchers.Main) {
            watchWebView?.clearCache(false)
        }

        val now = System.currentTimeMillis()
        val campaignPreferred = routingPreferences(targetGame, now)
        val namedPending = anyNamedPending(targetGame, now)
        val generalAvailable = listOf("eft", "arena").any { permitsGeneral(targetGame, it, now) }
        val manual = prefs.preferredStreamersList().takeIf { !namedPending && generalAvailable }.orEmpty()
        val preferred = (campaignPreferred + manual)
            .distinct().filter { !isOnCooldown(it, now) }
        for (candidate in preferred) {
            DropsStateRepository.log(if (candidate in campaignPreferred) "캠페인 참여 채널 확인: $candidate" else "선호 채널 확인: $candidate")
            openChannel(candidate)
            val probe = pollUntilReady(initialDelayMs = 2_500L, stepMs = 1_500L, maxAttempts = 5) {
                val h = captureWatchHealth(targetGame)
                val ready = h != null && h.observation.confirmedChannel &&
                    ((h.observation.statusReliable && h.health.optBoolean("offline", false)) ||
                        h.health.optBoolean("hasVideo", false))
                h to ready
            }
            // Connecting candidates are allowed, but never adopt another or stale page.
            val h = probe?.health
            val identity = probe?.observation
            val currentLogin = withContext(Dispatchers.Main) { ChannelPlaybackVerifier.channelLogin(watchWebView?.url) }
            if (h != null && probe.ticket == playbackVerifier.ticket() &&
                currentLogin == ChannelPlaybackVerifier.normalizeLogin(candidate) &&
                identity?.landingMatches == true && identity.state != ChannelPlaybackVerifier.State.MISMATCH &&
                !h.optBoolean("loggedOut", false) &&
                !ChannelPlaybackVerifier.disqualifiesStatus(h.optBoolean("offline", false), h.optBoolean("isTargetGame", true),
                    h.optBoolean("primaryAd", false), identity.statusReliable, h.optString("playerError", ""))) {
                val detected = if (identity.statusReliable) h.optString("detectedGame", "unknown") else "unknown"
                val stamp = System.currentTimeMillis()
                val possibleGames = when (targetGame) {
                    TargetGame.EFT_ONLY -> listOf("eft")
                    TargetGame.ARENA_ONLY -> listOf("arena")
                    TargetGame.BOTH -> listOf(preferredBothGameKey, if (preferredBothGameKey == "eft") "arena" else "eft")
                }
                val game = CampaignRouting.chooseGameForCandidate(candidate, detected,
                    possibleGames.map { it to routeScope(targetGame, it, stamp) })
                if (game != null && permitsRoute(targetGame, game, candidate, stamp)) {
                    activateChannel(candidate, game)
                    return@withLock
                }
                DropsStateRepository.log("지정 캠페인 참여 대상 미확인: $candidate")
            }
            identity?.observedLogin?.takeIf { it != ChannelPlaybackVerifier.normalizeLogin(candidate) }?.let {
                DropsStateRepository.log("후보 채널 불일치: $candidate / $it")
            }
            putOnCooldown(candidate)
        }

        var chosenChannel: String? = null
        var chosenGameKey = if (targetGame == TargetGame.ARENA_ONLY) "arena" else "eft"
        var candidateCount = 0

        withScanViewport {
            for ((gameKey, urls) in directoryScanPlan(targetGame)) {
                val stamp = System.currentTimeMillis()
                // If only named participants are eligible, ordinary directory discovery cannot satisfy that campaign.
                if (!permitsGeneral(targetGame, gameKey, stamp)) continue
                var discovered = scanDirectoryForChannels(urls[0])
                if (discovered.isEmpty() && urls.size > 1) {
                    discovered = scanDirectoryForChannels(urls[1])
                }
                if (discovered.isNotEmpty()) {
                    val fresh = discovered.filter { !isOnCooldown(it, System.currentTimeMillis()) }
                    chosenChannel = fresh.firstOrNull() ?: discovered.firstOrNull()
                    chosenGameKey = gameKey
                    candidateCount = discovered.size
                    break
                }
            }
        }

        val target = chosenChannel
        if (target == null) {
            activeChannel = null
            // Do not leave the last failed/mismatched candidate playing while waiting for an eligible route.
            if (withContext(Dispatchers.Main) { watchWebView?.url } != "about:blank") loadWatchUrl("about:blank")
            val stamp = System.currentTimeMillis()
            val waitingNamed = anyNamedPending(targetGame, stamp)
            val reason = when {
                waitingNamed && campaignPreferred.isEmpty() -> "표시된 지정 채널 확인 중 · 재검색 대기"
                waitingNamed -> "지정 채널 라이브 확인 불가 · 재시도 대기"
                !routingPageComplete -> "캠페인 확인 중 · 재검색 대기"
                !generalAvailable -> "일반 시청 대상 확인 불가 · 재검색 대기"
                else -> "라이브 방송 대기 중"
            }
            if (reason != lastNoRouteReason || stamp - lastNoRouteLogAt >= ROUTE_WAIT_RETRY_MS) {
                DropsStateRepository.log("$reason (지정 후보 ${campaignPreferred.size}, 확인된 일반 ${if (generalAvailable) 1 else 0}, 페이지 ${if (routingPageComplete) "완료" else "부분"})")
                lastNoRouteReason = reason; lastNoRouteLogAt = stamp
            }
            DropsStateRepository.update {
                it.copy(
                    currentChannel = "-",
                    playerState = reason,
                    perfStatsText = buildPerfSummary()
                )
            }
            refreshServiceNotification()
            return@withLock
        }

        val gLabel = if (chosenGameKey == "arena") "아레나" else "본편"
        val stamp = System.currentTimeMillis()
        if (!permitsRoute(targetGame, chosenGameKey, target, stamp)) {
            DropsStateRepository.log("지정 채널 확인 불가 · 일반 캠페인 미확인")
            loadWatchUrl("about:blank")
            DropsStateRepository.update { it.copy(currentChannel = "-", playerState = "지정 채널 대기 중") }
            refreshServiceNotification()
            return@withLock
        }
        if (anyNamedPending(targetGame, stamp) && !routeScope(targetGame, chosenGameKey, stamp).named(target)) {
            DropsStateRepository.log("지정 채널 확인 불가 · 일반 캠페인 방송만 선택")
        }
        DropsStateRepository.log("채널 선택: [$gLabel] $target (후보 ${candidateCount}개)")
        openChannel(target)
        activateChannel(target, chosenGameKey)
        }
    }

    private suspend fun <T> withScanViewport(block: suspend () -> T): T {
        scanViewportRefCount.incrementAndGet()
        return try {
            withContext(Dispatchers.Main.immediate) { ensureOverlayContainer(); applyOverlayMode() }
            block()
        } finally {
            scanViewportRefCount.decrementAndGet()
            withContext(NonCancellable + Dispatchers.Main.immediate) { applyOverlayMode() }
        }
    }

    private suspend fun scanDirectoryForChannels(url: String): List<String> {
        loadWatchUrl(url)
        val json = pollUntilReady(initialDelayMs = 2_000L, stepMs = 1_000L, maxAttempts = 6) {
            val j = evalWatchJson(TwitchScripts.EXTRACT_CHANNELS_JS)
            val count = j?.optJSONArray("channels")?.length() ?: 0
            j to (count >= 5)
        } ?: return emptyList()
        val arr = json.optJSONArray("channels") ?: return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val slug = arr.optString(i).trim().lowercase()
            if (slug.isNotEmpty()) list.add(slug)
        }
        return list
    }

    // Reuse the existing page/DOM scanner. Never stop just because the first
    // matching campaign is active: other cards can be farther down the page.
    private suspend fun loadCampaignDiscoveryPage(wv: BackgroundWebView): Boolean {
        repeat(20) {
            val ready = withContext(Dispatchers.Main.immediate) {
                applyOverlayMode()
                wv.isAttachedToWindow && wv.width > 0 && wv.height > 0
            }
            if (ready) {
                withContext(Dispatchers.Main.immediate) { wv.setStealthImageBlocking(false); wv.loadUrl(TwitchConfig.TWITCH_CAMPAIGNS_URL) }
                return true
            }
            delay(100L)
        }
        val layout = withContext(Dispatchers.Main.immediate) { "${wv.isAttachedToWindow}/${wv.width}x${wv.height}" }
        DropsStateRepository.log("캠페인 페이지 뷰 연결/크기 미확인: $layout")
        return false
    }

    private suspend fun scanCampaignPageAll(wv: BackgroundWebView?, target: TargetGame): JSONObject? {
        val expand = TwitchScripts.checkTarkovCampaignJs(target.jsMode, expandMatching = true)
        val inspect = TwitchScripts.checkTarkovCampaignJs(target.jsMode, expandMatching = false)
        var result: JSONObject? = null
        var bottomChecks = 0
        var steps = 0
        var scrollContainers = -1
        var lastBottom = false
        // Bound the whole optional scan, including slow WebView callbacks. Keep the
        // last successful partial result on timeout rather than blocking inventory polling.
        val completed = withTimeoutOrNull(30_000L) {
            pollUntilReady(initialDelayMs = 2_200L, stepMs = 1_000L, maxAttempts = 4) {
                val r = evalWebViewJson(wv, expand)
                if (r != null) result = r
                r to (r?.optBoolean("loggedOut", false) == true || r?.optBoolean("gqlReady", false) == true ||
                    (r?.optInt("totalCampaigns", 0) ?: 0) > 0 || (r?.optJSONArray("participantRules")?.length() ?: 0) > 0)
            }
            if (result?.optBoolean("loggedOut", false) == true) return@withTimeoutOrNull true
            if (wv != null && CampaignRouting.isEmptyLoadedPage(result)) {
                DropsStateRepository.log("캠페인 페이지 빈 문서 · 한 번 다시 로드")
                withContext(Dispatchers.Main.immediate) { wv.reload() }
                delay(1800L)
                result = evalWebViewJson(wv, expand) ?: result
            }
            for (step in 0 until 24) {
                val state = evalWebViewJson(wv, TwitchScripts.SCROLL_CAMPAIGN_PAGE_STEP_JS)
                steps++
                scrollContainers = state?.optInt("containers", -1) ?: -1
                lastBottom = state?.optBoolean("bottom", false) == true
                delay(if (result?.optBoolean("expandedJustNow", false) == true) 900L else 600L)
                val refreshed = evalWebViewJson(wv, expand)
                result = refreshed ?: result
                if (refreshed?.optBoolean("loggedOut", false) == true) return@withTimeoutOrNull true
                // Two bottom readings allow newly expanded/lazy-loaded content to grow.
                val settled = CampaignRouting.settledScanStep(state?.optInt("containers", -1) ?: -1,
                    state?.optBoolean("bottom", false) == true, refreshed != null && refreshed.optBoolean("scanError", false) == false,
                    refreshed?.optBoolean("expandedJustNow", true) != false || refreshed.optInt("targetCollapsedCount", 0) > 0,
                    (refreshed?.optJSONArray("participantRules")?.length() ?: 0) + (refreshed?.optInt("domNonWatchCount", 0) ?: 0))
                bottomChecks = if (settled) bottomChecks + 1 else 0
                if (bottomChecks >= 2) break
            }
            delay(1_100L)
            val finalPage = evalWebViewJson(wv, inspect)
            result = finalPage ?: result
            bottomChecks >= 2 && finalPage != null
        } ?: false
        result?.let { page ->
            val uri = try { java.net.URI(page.optString("url", "")) } catch (_: Exception) { null }
            val exactPage = uri?.scheme == "https" && uri.host in setOf("www.twitch.tv", "twitch.tv", "m.twitch.tv") && uri.path?.trimEnd('/') == "/drops/campaigns"
            val rows = CampaignRouting.parseRules(page.optJSONArray("participantRules"), target)
            val verified = CampaignRouting.scanCanComplete(completed, exactPage, page.optBoolean("loggedOut", false),
                page.optBoolean("participantScopeUnresolved", false) || page.optInt("targetCollapsedCount",0)>0, page.optBoolean("scanError", false), rows.size, page.optInt("domNonWatchCount", 0))
            page.put("routingScanComplete", verified)
            val nativeLayout=withContext(Dispatchers.Main.immediate) { if(wv==null) "null" else "${wv.isAttachedToWindow}/${wv.width}x${wv.height}" }
            page.put("routingTraversalComplete", completed && exactPage && !page.optBoolean("loggedOut", false) &&
                !page.optBoolean("participantScopeUnresolved", false) && !page.optBoolean("scanError", false) && page.optInt("targetCollapsedCount",0)==0)
            DropsStateRepository.log("캠페인 페이지 ${if (verified) "완료" else "부분"}: 제목 ${page.optInt("participantHeadingCount")}, 지정 ${rows.count { !it.unrestricted }}, 일반 ${rows.count { it.unrestricted }}, 비시청 ${page.optInt("domNonWatchCount")}, 접힘 ${page.optInt("targetCollapsedCount")}, 미확인 ${page.optBoolean("participantScopeUnresolved")}, GQL 시청/미확인/비시청 ${page.optInt("gqlWatchableCount")}/${page.optInt("gqlUnknownCount")}/${page.optInt("gqlNonWatchableCount")}, 스크롤 $steps/$scrollContainers, 하단 $lastBottom, 정착 $bottomChecks, 탐색완료 $completed, 주소확인 $exactPage, 오류 ${page.optBoolean("scanError")}, 뷰 $nativeLayout, 문서 ${page.optString("readyState")}, 본문 ${page.optInt("bodyTextLength")}/${page.optInt("mainTextLength")}, JS ${page.optInt("scriptCount")}, 화면 ${page.optInt("viewportWidth")}x${page.optInt("viewportHeight")}")
        } ?: DropsStateRepository.log("캠페인 페이지 응답 없음 · 재검색 대기")
        return result
    }

    private suspend fun <T> pollUntilReady(
        initialDelayMs: Long,
        stepMs: Long,
        maxAttempts: Int,
        probe: suspend () -> Pair<T?, Boolean>
    ): T? {
        delay(initialDelayMs)
        var last: T? = null
        repeat(maxAttempts) { idx ->
            val (value, ready) = probe()
            if (value != null) last = value
            if (ready) return last
            if (idx < maxAttempts - 1) delay(stepMs)
        }
        return last
    }

    private fun formatChannelDisplay(channel: String, gameKey: String): String {
        val tag = if (gameKey == "arena") "[아레나]" else "[본편]"
        return "$tag $channel"
    }

    private fun updateUnconfirmedChannel(channel: String, reason: String) {
        DropsStateRepository.update {
            it.copy(currentChannel = "${formatChannelDisplay(channel, activeChannelGameKey)} (대상 확인 중)",
                playerState = reason, perfStatsText = buildPerfSummary())
        }
        refreshServiceNotification()
    }

    private fun activateChannel(channel: String, gameKey: String) {
        activeChannel = channel
        activeChannelGameKey = gameKey
        activeChannelWasNamed = false
        activeNamedAt = 0L
        activeNamedGame = ""
        activeNamedIds = emptySet()
        refreshActiveNamedProof(channel, gameKey, System.currentTimeMillis())
        retriedIdentityMismatch = false
        lastVideoHeight = 160
        stallCount = 0
        unconfirmedSinceMs = android.os.SystemClock.elapsedRealtime()
        isHealthyStreaming = false
        updateUnconfirmedChannel(channel, "연결 중 · 실제 재생 미확인")
    }

    private data class WatchProbe(val ticket: ChannelPlaybackVerifier.Ticket, val health: JSONObject, val observation: ChannelPlaybackVerifier.Observation)

    private suspend fun captureWatchHealth(targetGame: TargetGame): WatchProbe? {
        val view = withContext(Dispatchers.Main) { watchWebView } ?: return null
        val ticket = playbackVerifier.ticket()
        val health = evalWebViewJson(view, TwitchScripts.checkStreamHealthJs(targetGame.jsMode)) ?: return null
        val nativeUrl = withContext(Dispatchers.Main) { if (view !== watchWebView) null else view.url }
        if (view !== watchWebView || ticket != playbackVerifier.ticket()) return null
        val obs = playbackVerifier.inspect(ticket, nativeUrl, ChannelPlaybackVerifier.Sample(
            jsUrl = health.optString("url", ""),
            ownerLogin = health.optString("ownerLogin", ""),
            mediaId = health.optString("primaryMediaId", ""),
            currentTime = health.optDouble("primaryTime", Double.NaN),
            readyState = health.optInt("primaryReadyState", 0),
            paused = health.optBoolean("primaryPaused", true),
            ad = health.optBoolean("primaryAd", false)
        ))
        return WatchProbe(ticket, health, obs)
    }

    private fun noteUnconfirmed(channel: String, reason: String) {
        isHealthyStreaming = false
        val now = android.os.SystemClock.elapsedRealtime()
        if (unconfirmedSinceMs == 0L) unconfirmedSinceMs = now
        stallCount = 0
        updateUnconfirmedChannel(channel, reason)
        if (ChannelPlaybackVerifier.unconfirmedExpired(unconfirmedSinceMs, now)) {
            DropsStateRepository.log("실제 재생 장시간 미확인 ($channel) · 다음 후보 확인")
            putOnCooldown(channel)
            activeChannel = null
        }
    }

    private suspend fun checkWatchHealth() = watchMutex.withLock {
        val channel = activeChannel ?: return@withLock
        val targetGame = prefs.targetGame
        withContext(Dispatchers.Main) {
            watchWebView?.evaluateJavascript(
                TwitchScripts.enforceUltraLightJs(stealthThrottleRaf = !prefs.showPreview), null
            )
        }
        val probe = captureWatchHealth(targetGame)
        if (activeChannel != channel) return@withLock
        if (probe == null) {
            noteUnconfirmed(channel, "채널 상태 확인 중")
            return@withLock
        }
        val health = probe.health
        val observed = probe.observation
        if (observed.state == ChannelPlaybackVerifier.State.STALE) return@withLock
        if (observed.state == ChannelPlaybackVerifier.State.MISMATCH) {
            isHealthyStreaming = false
            stallCount = 0
            DropsStateRepository.log("채널 불일치: 대상 $channel / 확인 ${observed.observedLogin ?: "미확인"}")
            updateUnconfirmedChannel(channel, "대상 채널 재확인 중")
            if (!retriedIdentityMismatch) {
                retriedIdentityMismatch = true
                openChannel(channel)
            } else {
                putOnCooldown(channel)
                activeChannel = null
            }
            return@withLock
        }
        if (health.optBoolean("loggedOut", false)) {
            handleLoginExpired()
            return@withLock
        }
        if (!observed.confirmedChannel) {
            noteUnconfirmed(channel, "채널 주소 확인 중")
            return@withLock
        }
        if (!observed.statusReliable) {
            if (ChannelPlaybackVerifier.disqualifiesStatus(health.optBoolean("offline", false),
                    health.optBoolean("isTargetGame", true), health.optBoolean("primaryAd", false), false, "")) {
                DropsStateRepository.log("후보 오프라인 또는 게임 불일치 ($channel)")
                putOnCooldown(channel)
                activeChannel = null
                isHealthyStreaming = false
            } else noteUnconfirmed(channel, "실제 재생 확인 중")
            return@withLock
        }

        val offline = health.optBoolean("offline", false)
        val isTargetGame = health.optBoolean("isTargetGame", true)
        val detectedGame = health.optString("detectedGame", activeChannelGameKey)
        val playerError = health.optString("playerError", "")
        val videoHeight = health.optInt("videoHeight", 0)
        lastChatCollapsed = health.optBoolean("chatCollapsed", true)
        if (detectedGame == "eft" || detectedGame == "arena") activeChannelGameKey = detectedGame
        val routeNow = System.currentTimeMillis()
        refreshActiveNamedProof(channel, activeChannelGameKey, routeNow)
        if (!permitsRoute(targetGame, activeChannelGameKey, channel, routeNow) &&
            !retainActiveNamedDuringPartial(channel, activeChannelGameKey, routeNow)) {
            isHealthyStreaming = false
            updateUnconfirmedChannel(channel, "지정 캠페인 대상 불일치")
            activeChannel = null
            return@withLock
        }
        if (videoHeight > 0) lastVideoHeight = videoHeight
        if (health.optBoolean("qualityDowngradeTriggered", false)) {
            DropsStateRepository.log("화질 하향: ${videoHeight}p -> 160p")
        }
        if (offline || !isTargetGame ||
            playerError.isNotBlank()) {
            DropsStateRepository.log(when {
                offline -> "방송 종료 ($channel) -> 채널 전환"
                !isTargetGame -> "게임 변경 ($channel) -> 채널 전환"
                else -> "플레이어 오류 -> 채널 전환"
            })
            putOnCooldown(channel)
            activeChannel = null
            isHealthyStreaming = false
            return@withLock
        }

        when (observed.state) {
            ChannelPlaybackVerifier.State.PLAYING -> {
                stallCount = 0
                unconfirmedSinceMs = 0L
                retriedIdentityMismatch = false
                if (firstHealthyStreamAtMs == 0L) firstHealthyStreamAtMs = System.currentTimeMillis()
                if (!isHealthyStreaming) DropsStateRepository.log("실제 채널·재생 확인: $channel")
                isHealthyStreaming = true
                DropsStateRepository.update {
                    it.copy(currentChannel = formatChannelDisplay(channel, activeChannelGameKey),
                        playerState = "정상 시청 중 · ${lastVideoHeight}p 음소거" + routeEligibilityLabel(channel, activeChannelGameKey),
                        perfStatsText = buildPerfSummary())
                }
                refreshServiceNotification()
            }
            ChannelPlaybackVerifier.State.STALLED -> {
                isHealthyStreaming = false
                stallCount += 1
                updateUnconfirmedChannel(channel, "재생 확인 중 ($stallCount/3)")
                if (stallCount >= 3) {
                    DropsStateRepository.log("영상 정체 ($channel) -> 채널 전환")
                    putOnCooldown(channel)
                    activeChannel = null
                }
            }
            else -> {
                // Unknown/ads/iframes and first samples aren't confirmed playback.
                noteUnconfirmed(channel, "실제 재생 확인 중")
            }
        }
    }

    private suspend fun checkInventoryNow(manual: Boolean) = inventoryMutex.withLock {
        val (allowed, _) = isNetworkAllowed()
        if (!allowed || !TwitchConfig.isLoggedIn()) return@withLock

        val targetGame = prefs.targetGame
        if (currentMode == ServiceMode.WATCHING &&
            (manual || System.currentTimeMillis() - lastRoutingRefreshAttempt >= CAMPAIGN_POLL_INTERVAL_MS)) {
            refreshCampaignRouting(targetGame)
        }
        if (manual) {
            DropsStateRepository.log("인벤토리 확인 중")
        }

        var shouldRecheckCampaignEnded = false
        var allDoneResult: Triple<Int, Int, List<String>>? = null
        var allDoneSignature = ""

        withScanViewport {
            var tempWebView: BackgroundWebView? = null
            try {
                tempWebView = withContext(Dispatchers.Main) {
                    ensureOverlayContainer()
                    createManagedWebView(
                        isWatchView = false,
                        useResourceBlocker = true,
                        useDesktopUserAgent = true
                    ).apply {
                        setStealthImageBlocking(true)
                        alpha = if (prefs.showPreview) 0.01f else 0.5f
                        overlayContainer?.addView(
                            this,
                            0,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                        loadUrl(TwitchConfig.TWITCH_INVENTORY_URL)
                    }
                }

                val invJs = TwitchScripts.scanInventoryJs(targetGame.jsMode)
                var result = pollUntilReady(initialDelayMs = 3_500L, stepMs = 1_500L, maxAttempts = 7) {
                    val r = evalWebViewJson(tempWebView, invJs)
                    val hasProgress = (r?.optInt("inProgressDropCount", 0) ?: 0) > 0
                    val rawTotalNow = r?.optInt("totalDropCount", 0) ?: 0
                    val ready = r != null && (
                        r.optBoolean("loggedOut", false) ||
                            (r.optBoolean("targetFound", false) && hasProgress) ||
                            (r.optInt("readyToClaimCount", 0) > 0 && (peakTotalDropCount == 0 || rawTotalNow >= peakTotalDropCount))
                        )
                    r to ready
                }
                if (result != null &&
                    result.optBoolean("targetFound", false) &&
                    result.optInt("inProgressDropCount", 0) == 0 &&
                    !result.optBoolean("loggedOut", false)
                ) {
                    // Scroll & re-check so campaigns below the fold (e.g. Day 1 + Quest Drops) are both loaded
                    val scrollJs = TwitchScripts.scrollTwitchContainersJs(900)
                    withContext(Dispatchers.Main) {
                        tempWebView.evaluateJavascript(scrollJs, null)
                    }
                    delay(2_000L)
                    result = evalWebViewJson(tempWebView, invJs) ?: result
                }
                if (result != null &&
                    !result.optBoolean("targetFound", false) &&
                    !result.optBoolean("loggedOut", false)
                ) {
                    val scrollJs = TwitchScripts.scrollTwitchContainersJs(1600)
                    withContext(Dispatchers.Main) {
                        tempWebView.evaluateJavascript(scrollJs, null)
                    }
                    delay(1_500L)
                    result = evalWebViewJson(tempWebView, invJs) ?: result
                }

                if (result == null) {
                    if (manual) DropsStateRepository.log("인벤토리 조회 실패 · 다음 주기 재시도")
                    return@withScanViewport
                }

                if (result.optBoolean("loggedOut", false)) {
                    handleLoginExpired()
                    return@withScanViewport
                }

                val pageLoaded = result.optBoolean("pageLoaded", false)
                val readyToClaim = result.optInt("readyToClaimCount", 0)
                val inProgressCount = result.optInt("inProgressDropCount", 0)
                val claimedInCampaign = result.optInt("claimedInCampaignCount", 0)
                val rawCompleted = result.optInt("completedDropCount", readyToClaim)
                val rawTotal = result.optInt("totalDropCount", inProgressCount + rawCompleted)
                val targetFound = result.optBoolean("targetFound", false)
                if(pageLoaded && targetFound) {
                    lastInventoryWatchTarget=targetGame
                    lastInventoryWatchPendingAt=if(inProgressCount>0) System.currentTimeMillis() else 0L
                }
                val eftInProgress = result.optBoolean("eftInProgress", false)
                val arenaInProgress = result.optBoolean("arenaInProgress", false)
                val needsLink = result.optBoolean("needsAccountLink", false)
                val maxPct = result.optInt("maxProgressPct", -1)

                // Guard against genuine transient blank/timed-out loads ONLY when pageLoaded == false
                val isTransientBlankLoad = !pageLoaded &&
                    !targetFound &&
                    rawTotal == 0 &&
                    readyToClaim == 0 &&
                    inProgressCount == 0
                if (isTransientBlankLoad) {
                    emptyInventoryChecks += 1
                    if (emptyInventoryChecks >= 3) {
                        shouldRecheckCampaignEnded = true
                    }
                    if (manual) {
                        val prev = DropsStateRepository.state.value
                        val prevTag = if (prev.totalDropCount > 0) {
                            " (${prev.completedDropCount}/${prev.totalDropCount})"
                        } else {
                            ""
                        }
                        DropsStateRepository.log("인벤토리 일시 지연 · 기존 현황 유지$prevTag")
                    }
                    return@withScanViewport
                }

                val readyNames = mutableListOf<String>()
                val readyArr = result.optJSONArray("readyDrops")
                if (readyArr != null) {
                    for (i in 0 until readyArr.length()) {
                        val n = readyArr.optString(i).trim()
                        if (n.isNotEmpty()) readyNames.add(n)
                    }
                }

                val claimedNames = mutableListOf<String>()
                result.optJSONArray("claimedDrops")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val n = arr.optString(i).trim()
                        if (n.isNotEmpty()) claimedNames.add(n)
                    }
                }

                val inProgressNames = mutableListOf<String>()
                result.optJSONArray("inProgressDrops")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val n = arr.optString(i).trim()
                        if (n.isNotEmpty()) inProgressNames.add(n)
                    }
                }

                val campaignTitles = mutableListOf<String>()
                val titlesArr = result.optJSONArray("campaignTitles")
                if (titlesArr != null) {
                    for (i in 0 until titlesArr.length()) {
                        val t = titlesArr.optString(i).trim()
                        if (t.isNotEmpty()) campaignTitles.add(t)
                    }
                }
                val currentSig = campaignTitles.sorted().joinToString("|").ifBlank { prefs.lastNotifiedCampaignKey }
                recordCampaignEndDates(result)

                if (rawTotal > peakTotalDropCount) {
                    peakTotalDropCount = rawTotal
                }
                // Never inflate completedDropCount from unloaded cards when inProgressCount == 0
                val effectiveTotal = if (rawTotal > 0) rawTotal else peakTotalDropCount
                val effectiveCompleted = rawCompleted.coerceAtMost(effectiveTotal.coerceAtLeast(rawCompleted))

                val finalReadyCount = readyNames.size
                val nowMs = System.currentTimeMillis()
                val healthyElapsedMs = if (firstHealthyStreamAtMs > 0L) nowMs - firstHealthyStreamAtMs else 0L
                val emptyActiveInventory = pageLoaded &&
                    !targetFound &&
                    inProgressCount == 0 &&
                    finalReadyCount == 0

                if (targetFound || readyToClaim > 0) {
                    emptyInventoryChecks = 0
                } else {
                    emptyInventoryChecks += 1
                    // Avoid infinite watch-restart loops when inventory is confirmed loaded & empty;
                    // alreadyAllClaimedToday below handles clean watch-stop + sleep instead.
                    if (!emptyActiveInventory && emptyInventoryChecks >= 3) {
                        shouldRecheckCampaignEnded = true
                    } else if (emptyInventoryChecks >= 6) {
                        shouldRecheckCampaignEnded = true
                    }
                }

                if (targetGame == TargetGame.BOTH) {
                    if (activeChannelGameKey == "eft" && !eftInProgress && arenaInProgress) {
                        preferredBothGameKey = "arena"
                        DropsStateRepository.log("본편 완료 / 아레나 잔여 -> 아레나 전환")
                        activeChannel = null
                        instantSwitchSignal.trySend(Unit)
                    } else if (activeChannelGameKey == "arena" && !arenaInProgress && eftInProgress) {
                        preferredBothGameKey = "eft"
                        DropsStateRepository.log("아레나 완료 / 본편 잔여 -> 본편 전환")
                        activeChannel = null
                        instantSwitchSignal.trySend(Unit)
                    }
                }

                currentInventoryIntervalMs = when {
                    maxPct >= 90 -> INVENTORY_NEAR_COMPLETE_MS
                    emptyActiveInventory -> 60_000L
                    targetFound -> INVENTORY_NORMAL_MS
                    else -> INVENTORY_IDLE_MS
                }

                // Require >=2 min confirmed healthy playback (+1 min second check = ~3 min total)
                // so brand-new campaigns always have ample time to appear in /drops/inventory
                val alreadyAllClaimedToday = emptyActiveInventory &&
                    isHealthyStreaming &&
                    healthyElapsedMs >= 120_000L

                // Exact IDs explicitly marked all claimed by the official inventory can settle
                // outdated catalog progress. A reward count or matching title alone cannot.
                val completedIds = buildSet {
                    result.optJSONArray("fullyClaimedCampaignIds")?.let { arr ->
                        for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,128}")) }?.let { add(it) }
                    }
                }
                val settledIds = rememberInventoryCompleted(completedIds, nowMs)
                val restrictedPending = nowMs - routingUpdatedAt <= 15 * 60_000L &&
                    CampaignRouting.blocksCompletion(routingCampaigns, targetGame, nowMs, rawTotal, targetFound,
                        pageRulesAt(nowMs), settledIds)
                if (restrictedPending && inProgressCount == 0) currentInventoryIntervalMs = 60_000L
                val looksAllCompleted = !restrictedPending && ((
                    targetFound &&
                        inProgressCount == 0 &&
                        !eftInProgress &&
                        !arenaInProgress &&
                        (finalReadyCount > 0 || effectiveTotal > 0) &&
                        (peakTotalDropCount == 0 || rawTotal >= peakTotalDropCount || (readyToClaim + claimedInCampaign) >= peakTotalDropCount)
                    ) || alreadyAllClaimedToday)

                if (looksAllCompleted) {
                    if (allDoneConfirmStreak == 0 || (nowMs - lastAllDoneConfirmAtMs) >= 45_000L) {
                        allDoneConfirmStreak += 1
                        lastAllDoneConfirmAtMs = nowMs
                    }
                } else {
                    allDoneConfirmStreak = 0
                    lastAllDoneConfirmAtMs = 0L
                }
                // Require 2 consecutive independent checks spaced >=45s apart before stopping stream
                val allCompletedNow = looksAllCompleted && allDoneConfirmStreak >= 2
                if (looksAllCompleted && !allCompletedNow) {
                    currentInventoryIntervalMs = 60_000L
                    DropsStateRepository.log(
                        if (alreadyAllClaimedToday) {
                            val claimedTag = if (claimedNames.isNotEmpty()) " (수령 완료 ${claimedNames.size}개 확인)" else ""
                            "진행 중인 드롭스 없음$claimedTag -> 1분 후 재확인 후 시청 중단"
                        } else {
                            "전체 달성 후보 감지 -> 1분 후 재확인 후 시청 중단 여부 결정"
                        }
                    )
                }

                if (allCompletedNow) {
                    allDoneResult = Triple(effectiveCompleted, effectiveTotal, readyNames.toList())
                    allDoneSignature = currentSig
                } else if (finalReadyCount > 0) {
                    val prevAlertCount = lastReadyToClaimAlertCount
                    val countIncreased = finalReadyCount > prevAlertCount
                    if (finalReadyCount != prevAlertCount || manual) {
                        lastReadyToClaimAlertCount = finalReadyCount
                        val previewNames = readyNames.take(3).joinToString(", ")
                        val ratioTag = if (effectiveTotal > 0) " ($effectiveCompleted/$effectiveTotal)" else ""
                        DropsStateRepository.log("달성 완료 ${finalReadyCount}개 대기 중$ratioTag ($previewNames)")
                        if (countIncreased) {
                            postAlertNotification(
                                NOTIFICATION_ID_CLAIMED,
                                "드롭스 ${finalReadyCount}개 달성 완료$ratioTag · 눌러서 수령",
                                if (previewNames.isNotBlank()) {
                                    "$previewNames · 탭하면 트위치 인벤토리가 바로 열립니다."
                                } else {
                                    "탭하면 트위치 인벤토리가 바로 열립니다."
                                },
                                openInventoryPopup = true
                            )
                        }
                    }
                } else {
                    lastReadyToClaimAlertCount = 0
                }

                if (needsLink) {
                    DropsStateRepository.log("BSG 계정 미연동 감지 (profile.tarkov.com 확인)")
                }

                val summaries = result.optJSONArray("progressSummaries")
                val progressText = buildString {
                    val activeCampaigns = CampaignRouting.active(routingCampaigns, targetGame, nowMs)
                    if (activeCampaigns.size > 1) {
                        val knownRewards = activeCampaigns.mapNotNull { it.watchableDropCount }.sum()
                        append("캠페인 ${activeCampaigns.size}개")
                        if (activeCampaigns.all { it.watchableDropCount != null }) append(" · 시청 보상 ${knownRewards}개")
                        else append(" · 일부 보상 수 미확인")
                        append("\n")
                    }
                    if (restrictedPending && inProgressCount == 0) append("지정 채널 캠페인 완료 여부 재확인 중\n")
                    if (effectiveTotal > 0) {
                        append("진행 현황: 총 ${effectiveTotal}개 중 ${effectiveCompleted}개 달성")
                        if (inProgressCount > 0) append(" (${inProgressCount}개 남음)")
                        if (finalReadyCount > 0) append(" · 수령 대기 ${finalReadyCount}개")
                        append("\n")
                    }
                    if (finalReadyCount > 0) {
                        append("수령 대기: ")
                        append(readyNames.take(3).joinToString(", "))
                        if (finalReadyCount > 3) append(" 외 ${finalReadyCount - 3}개")
                        if (summaries != null && summaries.length() > 0) append("\n")
                    }
                    if (summaries != null && summaries.length() > 0) {
                        for (i in 0 until minOf(summaries.length(), 4)) {
                            if (i > 0) append("\n")
                            append("• ").append(summaries.optString(i))
                        }
                    } else if (finalReadyCount == 0 && effectiveTotal == 0) {
                        val claimedTag = if (claimedNames.isNotEmpty()) " (수령 완료 ${claimedNames.size}개 확인)" else ""
                        when {
                            targetFound -> append("[${targetGame.shortBadge}] 드롭스 진행률 집계 중")
                            alreadyAllClaimedToday && !allCompletedNow ->
                                append("진행 중인 [${targetGame.shortBadge}] 드롭스 없음$claimedTag · 1분 후 재확인 후 시청 중단")
                            emptyActiveInventory ->
                                append("진행 중인 [${targetGame.shortBadge}] 드롭스 없음$claimedTag · 1분 후 재확인")
                            else ->
                                append("진행 중인 [${targetGame.shortBadge}] 드롭스 없음$claimedTag")
                        }
                    }
                }

                DropsStateRepository.update {
                    it.copy(
                        dropProgressText = progressText,
                        readyToClaimCount = finalReadyCount,
                        readyDropNames = readyNames.toList(),
                        claimedDropNames = claimedNames.toList(),
                        inProgressDropNames = inProgressNames.toList(),
                        completedDropCount = effectiveCompleted,
                        totalDropCount = effectiveTotal,
                        remainingDropCount = inProgressCount,
                        allDropsCompleted = false,
                        perfStatsText = buildPerfSummary()
                    )
                }
                refreshServiceNotification()

                if (manual && finalReadyCount == 0 && !allCompletedNow) {
                    val first = progressText.lineSequence().firstOrNull() ?: progressText
                    DropsStateRepository.log("인벤토리: $first")
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    tempWebView?.let { wv ->
                        try {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            overlayContainer?.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        val done = allDoneResult
        if (done != null && currentMode == ServiceMode.WATCHING) {
            withContext(Dispatchers.Main) {
                enterAllCompletedWaitMode(
                    completed = done.first,
                    total = done.second,
                    readyNames = done.third,
                    campaignSignature = allDoneSignature
                )
            }
            return@withLock
        }

        if (shouldRecheckCampaignEnded && currentMode == ServiceMode.WATCHING) {
            DropsStateRepository.log("드롭스 종료 여부 확인 중")
            withContext(Dispatchers.Main) {
                startUnifiedAutoMode(initialLog = false)
            }
        }
    }

    private fun enterAllCompletedWaitMode(
        completed: Int,
        total: Int,
        readyNames: List<String>,
        campaignSignature: String
    ) {
        watchLoopJob?.cancel()
        inventoryLoopJob?.cancel()
        campaignWaitJob?.cancel()
        destroyWatchWebViewOnly()
        releaseWakeLock()

        currentMode = ServiceMode.WAITING_FOR_DROPS
        activeChannel = null
        isHealthyStreaming = false
        pausedAfterAllDropsCompleted = true
        completedCampaignSignature = campaignSignature
        prefs.completedCampaignSignature = campaignSignature
        prefs.completedCampaignEndMs = 0L
        prefs.completedDayKey = LocalDate.now().toString()
        prefs.completedCampaignIds = lastSeenWatchableCampaignIds
        lastCheckTimeStr = formatTimeOffset(0L)
        nextCheckTimeStr = formatTimeOffset(CAMPAIGN_POLL_INTERVAL_MS)
        applyOverlayMode()

        val noActiveDropsMode = total == 0 && readyNames.isEmpty()
        val ratioText = when {
            total > 0 -> "$completed / ${total}개"
            readyNames.isNotEmpty() -> "${readyNames.size}개"
            else -> "진행 중 없음"
        }
        val readySummary = if (readyNames.isNotEmpty()) {
            "수령 대기 ${readyNames.size}개: ${readyNames.take(3).joinToString(", ")}" +
                if (readyNames.size > 3) " 외 ${readyNames.size - 3}개" else ""
        } else {
            "현재 수령 대기 중인 드롭스 없음"
        }

        // If auto-wake is enabled, schedule an OS alarm for the next :01/:31 slot
        // and shut down the foreground service cleanly (0% idle battery!)
        if (prefs.autoWakeEnabled) {
            val wakeMs = AutoWakeScheduler.scheduleSmartNextWake(this, "다음 드롭스 갱신")
            val wakeStr = CampaignScheduleParser.formatShortDateTime(wakeMs)
            val logMsg = if (noActiveDropsMode) {
                "진행 중인 드롭스 없음 확인 -> 시청 중단 · 절전 종료 (자동 기상 예약: $wakeStr)"
            } else {
                "전체 달성 완료 ($ratioText) -> 절전 종료 (자동 기상 예약: $wakeStr)"
            }
            val channelLabel = if (noActiveDropsMode) "시청 중단 (진행 중 드롭스 없음)" else "시청 중단 (전체 달성)"
            val playerLabel = if (noActiveDropsMode) {
                "진행 중 드롭스 없음 · 다음 자동 기상 $wakeStr"
            } else {
                "전체 달성 완료 · 다음 자동 기상 $wakeStr"
            }
            val progressDesc = if (noActiveDropsMode) {
                "현재 받을 수 있는 진행 중 드롭스가 없어 시청을 중단했습니다.\n다음 자동 기상($wakeStr)에 새 드롭스를 확인합니다."
            } else {
                "받을 수 있는 드롭스를 모두 달성했습니다 ($ratioText)\n$readySummary"
            }
            val notifTitle = if (noActiveDropsMode) {
                "진행 중인 드롭스 없음 · 시청 중단"
            } else {
                "드롭스 전체 달성 완료 ($ratioText) · 시청 중단"
            }
            val notifBody = when {
                noActiveDropsMode ->
                    "오늘 받을 수 있는 진행 중 드롭스가 없어 시청을 중단했습니다 · $wakeStr 에 새 드롭스를 확인합니다."
                readyNames.isNotEmpty() ->
                    "수령 대기 ${readyNames.size}개를 받아주세요 · $wakeStr 에 자동으로 다시 켜져 새 드롭스를 확인합니다."
                else ->
                    "시청을 중단했습니다 · $wakeStr 에 자동으로 다시 켜져 새 드롭스를 확인합니다."
            }

            DropsStateRepository.log(logMsg)
            DropsStateRepository.update {
                it.copy(
                    mode = ServiceMode.IDLE,
                    currentChannel = channelLabel,
                    playerState = playerLabel,
                    dropProgressText = progressDesc,
                    readyToClaimCount = readyNames.size,
                    readyDropNames = readyNames,
                    completedDropCount = completed,
                    totalDropCount = total,
                    remainingDropCount = 0,
                    allDropsCompleted = true,
                    perfStatsText = "앱 절전 종료 · $wakeStr 자동 기상 예약"
                )
            }
            postAlertNotification(
                NOTIFICATION_ID_CLAIMED,
                notifTitle,
                notifBody,
                openInventoryPopup = readyNames.isNotEmpty()
            )
            stopSelf()
            return
        }

        DropsStateRepository.log(
            if (noActiveDropsMode) {
                "진행 중인 드롭스 없음 확인 -> 시청 중단 · 새 드롭스 대기 전환"
            } else {
                "전체 달성 완료 ($ratioText) -> 시청 중단 · 새 드롭스 대기 전환"
            }
        )
        DropsStateRepository.update {
            it.copy(
                mode = ServiceMode.WAITING_FOR_DROPS,
                currentChannel = if (noActiveDropsMode) "시청 중단 (진행 중 드롭스 없음)" else "시청 중단 (전체 달성)",
                playerState = if (noActiveDropsMode) {
                    "진행 중 드롭스 없음 · 다음 확인 $nextCheckTimeStr"
                } else {
                    "전체 달성 완료 · 다음 드롭스 확인 $nextCheckTimeStr"
                },
                dropProgressText = if (noActiveDropsMode) {
                    "현재 받을 수 있는 진행 중 드롭스가 없어 시청을 중단했습니다.\n10분마다 새 드롭스를 확인합니다."
                } else {
                    "받을 수 있는 드롭스를 모두 달성했습니다 ($ratioText)\n$readySummary"
                },
                readyToClaimCount = readyNames.size,
                readyDropNames = readyNames,
                completedDropCount = completed,
                totalDropCount = total,
                remainingDropCount = 0,
                allDropsCompleted = true,
                perfStatsText = "영상 OFF · 오버레이 OFF · 10분마다 새 드롭스 체크"
            )
        }
        refreshServiceNotification()

        postAlertNotification(
            NOTIFICATION_ID_CLAIMED,
            if (noActiveDropsMode) "진행 중인 드롭스 없음 · 시청 중단" else "드롭스 전체 달성 완료 ($ratioText) · 시청 중단",
            when {
                noActiveDropsMode ->
                    "받을 수 있는 진행 중 드롭스가 없어 시청을 중단했습니다 · 새 드롭스 시작 시 자동으로 재개됩니다."
                readyNames.isNotEmpty() ->
                    "수령 대기 ${readyNames.size}개를 트위치에서 받아주세요 · 새 드롭스 시작 시 자동 재개됩니다."
                else ->
                    "시청을 중단했습니다 · 새 드롭스 시작 시 자동으로 시청을 재개합니다."
            },
            openInventoryPopup = readyNames.isNotEmpty()
        )

        campaignWaitJob = lifecycleScope.launch {
            while (isActive && currentMode == ServiceMode.WAITING_FOR_DROPS && pausedAfterAllDropsCompleted) {
                delay(CAMPAIGN_POLL_INTERVAL_MS)
                if (!isActive || currentMode != ServiceMode.WAITING_FOR_DROPS || !pausedAfterAllDropsCompleted) break
                val (allowed, _) = isNetworkAllowed()
                if (!allowed || !TwitchConfig.isLoggedIn()) continue
                checkNewDropsAfterCompletion(manual = false)
            }
        }
    }

    private suspend fun checkNewDropsAfterCompletion(manual: Boolean) = campaignMutex.withLock {
        val (allowed, reason) = isNetworkAllowed()
        if (!allowed) {
            if (manual) DropsStateRepository.log("네트워크 대기 중 ($reason)")
            return@withLock
        }
        if (!TwitchConfig.isLoggedIn()) {
            handleLoginExpired()
            return@withLock
        }

        val targetGame = prefs.targetGame
        if (manual) DropsStateRepository.log("새 드롭스 여부 및 수령 대기 확인 중")

        // Fast path: if calendar day rolled over (e.g. 00:01) or GQL reports a brand-new watchable campaign ID,
        // resume immediately without even spinning up a WebView!
        val todayKey = LocalDate.now().toString()
        val rolledToNewDay = prefs.completedDayKey.isNotBlank() && prefs.completedDayKey != todayKey
        val gqlQuick = TwitchGqlClient.fetchDropsCampaigns(targetGame, extraLogins = prefs.preferredStreamersList())
        if (gqlQuick.authExpired) {
            handleLoginExpired()
            return@withLock
        }
        if (gqlQuick.ok) rememberRouting(gqlQuick.campaigns, null, targetGame)
        val activeWatchableIds = if (gqlQuick.ok) {
            CampaignRouting.active(gqlQuick.campaigns, targetGame, System.currentTimeMillis()).map { it.id }.toSet()
        } else {
            emptySet()
        }
        val hasNewGqlCampaignId = activeWatchableIds.isNotEmpty() &&
            prefs.completedCampaignIds.isNotEmpty() &&
            activeWatchableIds.any { it !in prefs.completedCampaignIds }

        if (rolledToNewDay || hasNewGqlCampaignId) {
            refreshCampaignRouting(targetGame, gqlQuick)
            pausedAfterAllDropsCompleted = false
            peakTotalDropCount = 0
            completedCampaignSignature = ""
            prefs.completedCampaignSignature = ""
            prefs.completedDayKey = ""
            prefs.completedCampaignIds = emptySet()
            DropsStateRepository.log(
                if (rolledToNewDay) "날짜 변경 감지 -> 새 데일리 드롭스 자동 시청 재개"
                else "새 드롭스 캠페인 감지 -> 자동 시청 재개"
            )
            postAlertNotification(
                NOTIFICATION_ID_DROPS_STARTED,
                "새 타르코프 드롭스 감지",
                "받을 수 있는 새 드롭스가 생겨 자동 시청을 재개합니다."
            )
            withContext(Dispatchers.Main) {
                enterWatchingMode()
            }
            return@withLock
        }

        var invResult: JSONObject? = null
        var campResult: JSONObject? = null

        withScanViewport {
            var tempWebView: BackgroundWebView? = null
            try {
                tempWebView = withContext(Dispatchers.Main) {
                    ensureOverlayContainer()
                    createManagedWebView(
                        isWatchView = false,
                        useResourceBlocker = true,
                        useDesktopUserAgent = true
                    ).apply {
                        setStealthImageBlocking(true)
                        alpha = 0f
                        overlayContainer?.addView(
                            this,
                            0,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                        loadUrl(TwitchConfig.TWITCH_INVENTORY_URL)
                    }
                }

                val invJs = TwitchScripts.scanInventoryJs(targetGame.jsMode)
                invResult = pollUntilReady(initialDelayMs = 3_500L, stepMs = 1_500L, maxAttempts = 4) {
                    val r = evalWebViewJson(tempWebView, invJs)
                    val ready = r != null && (
                        r.optBoolean("loggedOut", false) ||
                            r.optBoolean("targetFound", false) ||
                            r.optInt("readyToClaimCount", 0) > 0
                        )
                    r to ready
                }

                val hasNewInProgress = (invResult?.optInt("inProgressDropCount", 0) ?: 0) > 0
                val loggedOut = invResult?.optBoolean("loggedOut", false) == true

                // Also check /drops/campaigns in case a brand-new day/event started before appearing in /inventory
                if (!loggedOut && !hasNewInProgress) {
                    withContext(Dispatchers.Main) {
                        tempWebView.loadUrl(TwitchConfig.TWITCH_CAMPAIGNS_URL)
                    }
                    campResult = scanCampaignPageAll(tempWebView, targetGame)
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    tempWebView?.let { wv ->
                        try {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            overlayContainer?.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        campResult?.takeUnless { it.optBoolean("loggedOut", false) }?.let { pageResult ->
            val page = TwitchGqlClient.parsePageCampaigns(pageResult.optJSONArray("gqlCampaigns"), targetGame, System.currentTimeMillis())
            val rules = CampaignRouting.parseRules(pageResult.optJSONArray("participantRules"), targetGame)
            rememberRouting(CampaignRouting.merge(gqlQuick.campaigns, page), rules, targetGame,
                pageResult.optBoolean("routingScanComplete", false))
        }
        if (invResult?.optBoolean("loggedOut", false) == true || campResult?.optBoolean("loggedOut", false) == true) {
            handleLoginExpired()
            return@withLock
        }

        lastCheckTimeStr = formatTimeOffset(0L)
        nextCheckTimeStr = formatTimeOffset(CAMPAIGN_POLL_INTERVAL_MS)

        val newInProgress = invResult?.optInt("inProgressDropCount", 0) ?: 0
        val newReadyNames = mutableListOf<String>()
        invResult?.optJSONArray("readyDrops")?.let { arr ->
            for (i in 0 until arr.length()) {
                val n = arr.optString(i).trim()
                if (n.isNotEmpty()) newReadyNames.add(n)
            }
        }
        val newClaimedNames = mutableListOf<String>()
        invResult?.optJSONArray("claimedDrops")?.let { arr ->
            for (i in 0 until arr.length()) {
                val n = arr.optString(i).trim()
                if (n.isNotEmpty()) newClaimedNames.add(n)
            }
        }

        val invTitles = mutableListOf<String>()
        invResult?.optJSONArray("campaignTitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optString(i).trim()
                if (t.isNotEmpty()) invTitles.add(t)
            }
        }
        val campEft = campResult?.optString("eftTitle", "")?.trim().orEmpty()
        val campArena = campResult?.optString("arenaTitle", "")?.trim().orEmpty()
        val campCombined = listOfNotNull(
            campEft.takeIf { it.isNotBlank() }?.let { "[본편] $it" },
            campArena.takeIf { it.isNotBlank() }?.let { "[아레나] $it" }
        ).joinToString("|")

        val newEftTitle = campEft.isNotBlank() &&
            !completedCampaignSignature.contains(campEft, ignoreCase = true)
        val newArenaTitle = campArena.isNotBlank() &&
            !completedCampaignSignature.contains(campArena, ignoreCase = true)
        val brandNewCampaignDetected = campResult?.optBoolean("active", false) == true &&
            campCombined.isNotBlank() &&
            completedCampaignSignature.isNotBlank() &&
            (newEftTitle || newArenaTitle)

        if (newInProgress > 0 || brandNewCampaignDetected) {
            pausedAfterAllDropsCompleted = false
            peakTotalDropCount = 0
            completedCampaignSignature = ""
            DropsStateRepository.log("새 드롭스 감지 (잔여 ${newInProgress}개) -> 자동 시청 재개")
            postAlertNotification(
                NOTIFICATION_ID_DROPS_STARTED,
                "새 타르코프 드롭스 감지",
                "받을 수 있는 새 드롭스가 생겨 자동 시청을 재개합니다."
            )
            withContext(Dispatchers.Main) {
                enterWatchingMode()
            }
            return@withLock
        }

        val prev = DropsStateRepository.state.value
        val ratioText = if (prev.totalDropCount > 0) "${prev.completedDropCount} / ${prev.totalDropCount}개" else "완료"
        val readySummary = if (newReadyNames.isNotEmpty()) {
            "수령 대기 ${newReadyNames.size}개: ${newReadyNames.take(3).joinToString(", ")}" +
                if (newReadyNames.size > 3) " 외 ${newReadyNames.size - 3}개" else ""
        } else {
            "수령 대기 중인 드롭스 없음 · 새 드롭스 시작 대기 중"
        }

        DropsStateRepository.update {
            it.copy(
                mode = ServiceMode.WAITING_FOR_DROPS,
                currentChannel = "시청 중단 (전체 달성)",
                playerState = "전체 달성 완료 · 다음 확인 $nextCheckTimeStr",
                dropProgressText = "받을 수 있는 드롭스를 모두 달성했습니다 ($ratioText)\n$readySummary",
                readyToClaimCount = newReadyNames.size,
                readyDropNames = newReadyNames,
                claimedDropNames = if (newClaimedNames.isNotEmpty()) newClaimedNames else it.claimedDropNames,
                inProgressDropNames = emptyList(),
                allDropsCompleted = true,
                perfStatsText = "영상 OFF · 오버레이 OFF · 10분마다 새 드롭스 체크"
            )
        }
        refreshServiceNotification()
        if (manual) {
            DropsStateRepository.log("새 드롭스 없음 · 수령 대기 ${newReadyNames.size}개 (다음 확인 $nextCheckTimeStr)")
        }
    }

    private fun buildPerfSummary(): String {
        val blocked = ResourceBlocker.totalBlocked()
        val chatTag = if (lastChatCollapsed) "채팅 차단" else "채팅 접기 대기"
        return "${lastVideoHeight}p 음소거 · $chatTag · 데이터 절약 모드 ${blocked}건 차단"
    }

    private fun handleLoginExpired() {
        prefs.hasTwitchSession = false
        watchLoopJob?.cancel()
        inventoryLoopJob?.cancel()
        destroyWatchWebViewOnly()
        releaseWakeLock()
        activeChannel = null
        isHealthyStreaming = false
        if (currentMode == ServiceMode.WATCHING) {
            currentMode = ServiceMode.WAITING_FOR_DROPS
        }
        applyOverlayMode()

        DropsStateRepository.update {
            it.copy(
                mode = currentMode,
                needsLogin = true,
                currentChannel = "로그인 필요",
                playerState = "트위치 재로그인 필요",
                perfStatsText = "영상 OFF · 재로그인 대기"
            )
        }
        refreshServiceNotification()
        if (!loginAlertSent) {
            loginAlertSent = true
            DropsStateRepository.log("트위치 세션 만료 · 재로그인 필요")
            postAlertNotification(
                NOTIFICATION_ID_LOGIN,
                "트위치 재로그인 필요",
                "앱을 열어 트위치에 다시 로그인해 주세요."
            )
        }
    }

    private fun putOnCooldown(channel: String) {
        channelCooldowns[channel.lowercase(Locale.ROOT)] = System.currentTimeMillis() + CHANNEL_COOLDOWN_MS
    }

    private fun isOnCooldown(channel: String, now: Long): Boolean {
        val key = channel.lowercase(Locale.ROOT)
        val until = channelCooldowns[key] ?: return false
        if (now >= until) {
            channelCooldowns.remove(key)
            return false
        }
        return true
    }

    private suspend fun openChannel(login: String) {
        withContext(Dispatchers.Main) {
            playbackVerifier.begin(login)
            watchWebView?.loadUrl(TwitchConfig.channelUrl(login))
        }
    }

    private suspend fun loadWatchUrl(url: String) {
        withContext(Dispatchers.Main) {
            playbackVerifier.begin(null)
            isHealthyStreaming = false
            watchWebView?.loadUrl(url)
        }
    }

    private suspend fun evalWatchJson(script: String): JSONObject? =
        evalWebViewJson(watchWebView, script)

    private suspend fun evalWebViewJson(webView: WebView?, script: String): JSONObject? {
        if (webView == null) return null
        val raw = withTimeoutOrNull(EVAL_JS_TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<String?> { cont ->
                    try {
                        webView.evaluateJavascript(script) { value ->
                            if (cont.isActive) cont.resume(value)
                        }
                    } catch (_: Exception) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val decoded = JSONTokener(raw).nextValue()
            when (decoded) {
                is JSONObject -> decoded
                is String -> JSONObject(decoded)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun onDestroy() {
        watchLoopJob?.cancel()
        inventoryLoopJob?.cancel()
        campaignWaitJob?.cancel()
        unregisterNetworkMonitor()

        destroyWatchWebViewOnly()

        try {
            overlayContainer?.let { container ->
                if (container.windowToken != null) {
                    windowManager?.removeViewImmediate(container)
                }
            }
        } catch (_: Exception) {
        }
        overlayContainer = null

        releaseWakeLock()
        wakeLock = null
        currentMode = ServiceMode.IDLE

        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }

        val keepCompletedSummary = pausedAfterAllDropsCompleted && prefs.autoWakeEnabled
        DropsStateRepository.update {
            if (keepCompletedSummary) {
                it.copy(mode = ServiceMode.IDLE)
            } else {
                it.copy(
                    mode = ServiceMode.IDLE,
                    currentChannel = "-",
                    playerState = "대기 중",
                    perfStatsText = "-"
                )
            }
        }

        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.tarkovdrops.auto.ACTION_START"
        const val ACTION_STOP = "com.tarkovdrops.auto.ACTION_STOP"
        const val ACTION_AUTO_WAKE_CHECK = "com.tarkovdrops.auto.ACTION_AUTO_WAKE_CHECK"
        const val ACTION_CHECK_INVENTORY = "com.tarkovdrops.auto.ACTION_CHECK_INVENTORY"
        const val ACTION_SWITCH_CHANNEL = "com.tarkovdrops.auto.ACTION_SWITCH_CHANNEL"
        const val ACTION_UPDATE_PREVIEW = "com.tarkovdrops.auto.ACTION_UPDATE_PREVIEW"
        const val ACTION_UPDATE_TARGET_GAME = "com.tarkovdrops.auto.ACTION_UPDATE_TARGET_GAME"
        const val ACTION_REFRESH_NETWORK = "com.tarkovdrops.auto.ACTION_REFRESH_NETWORK"
        const val ACTION_REFRESH_NOTIFICATION = "com.tarkovdrops.auto.ACTION_REFRESH_NOTIFICATION"

        private const val EVAL_JS_TIMEOUT_MS = 12_000L
        private const val MAX_RENDERER_RECOVERIES = 5

        private const val NOTIFICATION_ID_SERVICE = 1001
        private const val NOTIFICATION_ID_CLAIMED = 1002
        private const val NOTIFICATION_ID_LOGIN = 1003
        private const val NOTIFICATION_ID_DROPS_STARTED = 1004
        private const val NOTIFICATION_ID_SCHEDULE = 1005

        private const val HEALTH_STEADY_MS = 60_000L
        private const val HEALTH_RECOVER_MS = 12_000L
        private const val ROUTE_WAIT_RETRY_MS = 60_000L
        private const val ROUTE_QUICK_RETRY_MS = 18_000L

        private const val INVENTORY_NEAR_COMPLETE_MS = 90_000L
        private const val INVENTORY_NORMAL_MS = 300_000L
        private const val INVENTORY_IDLE_MS = 480_000L

        private const val CAMPAIGN_POLL_INTERVAL_MS = 10 * 60 * 1000L
        private const val CAMPAIGN_RETRY_ERROR_MS = 60_000L
        private const val CHANNEL_COOLDOWN_MS = 20 * 60 * 1000L
    }
}
