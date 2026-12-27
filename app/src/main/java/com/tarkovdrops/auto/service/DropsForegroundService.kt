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
import com.tarkovdrops.auto.data.DropsStateRepository
import com.tarkovdrops.auto.data.ServiceMode
import com.tarkovdrops.auto.data.TargetGame
import com.tarkovdrops.auto.ui.MainActivity
import com.tarkovdrops.auto.webview.BackgroundWebView
import com.tarkovdrops.auto.webview.ResourceBlocker
import com.tarkovdrops.auto.webview.TwitchConfig
import com.tarkovdrops.auto.webview.TwitchScripts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs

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
    private val inventoryMutex = Mutex()
    private val campaignMutex = Mutex()
    private val instantSwitchSignal = Channel<Unit>(Channel.CONFLATED)
    private var lastStreamEndedSignalAt: Long = 0L

    private var currentMode: ServiceMode = ServiceMode.IDLE
    private var activeChannel: String? = null
    private var activeChannelGameKey: String = "eft"
    private var preferredBothGameKey: String = "eft"
    private var lastVideoTime: Double = -1.0
    private var lastVideoHeight: Int = 160
    private var lastChatCollapsed: Boolean = true
    private var stallCount: Int = 0
    private var isHealthyStreaming: Boolean = false
    private var currentInventoryIntervalMs: Long = INVENTORY_NORMAL_MS
    private var emptyInventoryChecks: Int = 0
    private var loginAlertSent: Boolean = false
    private var lastReadyToClaimAlertCount: Int = 0
    private var pausedNetworkReason: String = ""
    private var lastCheckTimeStr: String = ""
    private var nextCheckTimeStr: String = ""
    private var isScanningDom: Boolean = false
    private val channelCooldowns = mutableMapOf<String, Long>()
    private val shortTimeFmt = SimpleDateFormat("HH:mm", Locale.KOREA)

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                DropsStateRepository.log("실행 중지")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CHECK_INVENTORY -> {
                when (currentMode) {
                    ServiceMode.WAITING_FOR_DROPS, ServiceMode.CHECKING -> {
                        lifecycleScope.launch { checkTarkovCampaignNow(manual = true, notifyOnStart = true) }
                    }
                    ServiceMode.WATCHING -> {
                        lifecycleScope.launch { checkInventoryNow(manual = true) }
                    }
                    ServiceMode.IDLE -> Unit
                }
                return START_STICKY
            }
            ACTION_CLAIM_SELECTED -> {
                val selected = intent.getStringArrayListExtra(EXTRA_SELECTED_DROP_NAMES) ?: arrayListOf()
                if (selected.isNotEmpty() && currentMode != ServiceMode.IDLE) {
                    lifecycleScope.launch {
                        checkInventoryNow(manual = true, selectedDropNames = selected)
                    }
                }
                return START_STICKY
            }
            ACTION_SWITCH_CHANNEL -> {
                if (currentMode == ServiceMode.WATCHING) {
                    lifecycleScope.launch {
                        activeChannel?.let { putOnCooldown(it) }
                        DropsStateRepository.log("채널 수동 전환")
                        findAndOpenTargetChannel()
                    }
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
                    ServiceMode.IDLE -> Unit
                }
                return START_STICKY
            }
            ACTION_REFRESH_NETWORK -> {
                recomputeNetworkState()
                refreshServiceNotification()
                return START_STICKY
            }
            ACTION_REFRESH_NOTIFICATION -> {
                refreshServiceNotification()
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
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            lifecycleScope.launch(Dispatchers.Main) {
                try {
                    watchWebView?.clearCache(false)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startUnifiedAutoMode(initialLog: Boolean) {
        currentMode = ServiceMode.CHECKING
        activeChannel = null
        loginAlertSent = false
        emptyInventoryChecks = 0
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
                claimedCount = prefs.totalClaimedCount,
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

    private suspend fun runCampaignWaitLoop() {
        var firstCheck = true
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
                    nextCheckTimeStr = formatTimeOffset(CAMPAIGN_RETRY_ERROR_MS)
                    refreshServiceNotification()
                    delay(CAMPAIGN_RETRY_ERROR_MS)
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
        notifyOnStart: Boolean
    ): CampaignCheckOutcome = campaignMutex.withLock {
        val (allowed, _) = isNetworkAllowed()
        if (!allowed || !TwitchConfig.isLoggedIn()) return@withLock CampaignCheckOutcome.TRANSIENT_ERROR

        val targetGame = prefs.targetGame
        if (manual) {
            DropsStateRepository.log("캠페인 확인 중 (${targetGame.shortBadge})")
        }

        var result: JSONObject? = null
        withScanViewport {
            var tempWebView: BackgroundWebView? = null
            try {
                tempWebView = withContext(Dispatchers.Main) {
                    ensureOverlayContainer()
                    createManagedWebView(isWatchView = false).apply {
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
                        loadUrl(TwitchConfig.TWITCH_CAMPAIGNS_URL)
                    }
                }

                val js = TwitchScripts.checkTarkovCampaignJs(targetGame.jsMode)
                var prevCampaignCount = -1
                result = pollUntilReady(initialDelayMs = 3_000L, stepMs = 1_500L, maxAttempts = 5) {
                    val r = evalWebViewJson(tempWebView, js)
                    val cnt = r?.optInt("totalCampaigns", 0) ?: 0
                    val stabilized = cnt > 0 && cnt == prevCampaignCount
                    prevCampaignCount = cnt
                    val ready = r != null && (
                        r.optBoolean("loggedOut", false) ||
                            r.optBoolean("active", false) ||
                            stabilized
                        )
                    r to ready
                }
                if (result != null &&
                    !result!!.optBoolean("active", false) &&
                    !result!!.optBoolean("loggedOut", false)
                ) {
                    // Scroll Twitch's actual SimpleBar/root-scroller container 3 steps to cover the full campaign list
                    val scrollJs = TwitchScripts.scrollTwitchContainersJs(1400)
                    for (step in 0 until 3) {
                        withContext(Dispatchers.Main) {
                            tempWebView.evaluateJavascript(scrollJs, null)
                        }
                        delay(1_200L)
                        val r2 = evalWebViewJson(tempWebView, js)
                        if (r2 != null) {
                            result = r2
                            if (r2.optBoolean("active", false) || r2.optBoolean("loggedOut", false)) break
                        }
                    }
                }

                // Stage 2 cross-check: if /drops/campaigns missed Tarkov due to virtualized DOM/GQL timing,
                // verify live DropsEnabled tag badges directly on the EFT / Arena directory (?sort=VIEWER_COUNT).
                if (result == null ||
                    (!result!!.optBoolean("active", false) && !result!!.optBoolean("loggedOut", false))
                ) {
                    var dirEftActive = false
                    var dirArenaActive = false
                    val checkEft = targetGame != TargetGame.ARENA_ONLY
                    val checkArena = targetGame != TargetGame.EFT_ONLY

                    if (checkEft) {
                        withContext(Dispatchers.Main) {
                            tempWebView.loadUrl(TwitchConfig.TARKOV_DROPS_DIRECTORY_URL)
                        }
                        val d = pollUntilReady(initialDelayMs = 2_500L, stepMs = 1_200L, maxAttempts = 4) {
                            val j = evalWebViewJson(tempWebView, TwitchScripts.EXTRACT_CHANNELS_JS)
                            val ready = j != null && (j.optJSONArray("channels")?.length() ?: 0) >= 3
                            j to ready
                        }
                        if (d != null && d.optBoolean("dropsLikelyActive", false)) {
                            dirEftActive = true
                        }
                    }

                    if (!dirEftActive && checkArena) {
                        withContext(Dispatchers.Main) {
                            tempWebView.loadUrl(TwitchConfig.ARENA_DROPS_DIRECTORY_URL)
                        }
                        val d = pollUntilReady(initialDelayMs = 2_500L, stepMs = 1_200L, maxAttempts = 4) {
                            val j = evalWebViewJson(tempWebView, TwitchScripts.EXTRACT_CHANNELS_JS)
                            val ready = j != null && (j.optJSONArray("channels")?.length() ?: 0) >= 2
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
                            put("totalCampaigns", result?.optInt("totalCampaigns", 0) ?: 0)
                        }
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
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

        val res = result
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

            val campaignKey = "${targetGame.jsMode}:${titleSummary.take(70)}"
            val isNewCampaign = prefs.lastNotifiedCampaignKey != campaignKey
            prefs.lastNotifiedCampaignKey = campaignKey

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
        lastVideoTime = -1.0
        isHealthyStreaming = false
        currentInventoryIntervalMs = INVENTORY_NORMAL_MS

        DropsStateRepository.update {
            it.copy(
                mode = ServiceMode.WATCHING,
                claimedCount = prefs.totalClaimedCount,
                needsLogin = false,
                playerState = "채널 탐색 중",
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
            delay(20_000L)
            while (isActive && currentMode == ServiceMode.WATCHING) {
                if (networkAllowedFlow.value) {
                    checkInventoryNow(manual = false)
                }
                delay(currentInventoryIntervalMs)
            }
        }
    }

    private fun formatTimeOffset(offsetMs: Long): String =
        synchronized(shortTimeFmt) { shortTimeFmt.format(Date(System.currentTimeMillis() + offsetMs)) }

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
        val claimTag = if (prefs.autoClaimDrops) "자동수령 ON" else "수동수령"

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
                NotificationContent(
                    title = "드롭스 대기 중 (방송 OFF)",
                    line1 = "대상: $targetBadge · $timeLine",
                    line2 = "시작 감지 시 알림 및 자동 시청 시작",
                    subText = "절전 대기"
                )
            }
            else -> {
                val ch = activeChannel?.let { formatChannelDisplay(it, activeChannelGameKey) }
                val nTitle = if (ch != null) {
                    "시청 중 · $ch (${lastVideoHeight}p 음소거)"
                } else {
                    "방송 탐색 중 · $targetBadge"
                }
                val progLine = status.dropProgressText.lineSequence().firstOrNull()
                    ?.removePrefix("• ")?.trim()
                    ?: "진행률 확인 중"
                val stateLabel = if (isHealthyStreaming) "정상 재생" else "연결/확인 중"
                val subSummary = if (status.readyToClaimCount > 0) {
                    "달성 ${status.readyToClaimCount} · 수령 ${prefs.totalClaimedCount}"
                } else {
                    "수령 ${prefs.totalClaimedCount}개"
                }
                NotificationContent(
                    title = nTitle,
                    line1 = progLine,
                    line2 = "$stateLabel · $claimTag (데이터 절약 모드 ${ResourceBlocker.totalBlocked()}건 차단)",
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
        targetUrl: String? = null
    ) {
        val openIntent = if (!targetUrl.isNullOrBlank()) {
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(targetUrl)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        } else {
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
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

    @SuppressLint("WakelockTimeout")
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
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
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
        fun onStreamEnded(reason: String?) {
            val now = System.currentTimeMillis()
            if (currentMode != ServiceMode.WATCHING || isScanningDom) return
            if (now - lastStreamEndedSignalAt < 8_000L) return
            val currentCh = activeChannel ?: return
            lastStreamEndedSignalAt = now
            DropsStateRepository.log("방송 종료 즉시 감지 ($currentCh · ${reason ?: "ended"}) -> 다른 방송으로 전환")
            putOnCooldown(currentCh)
            activeChannel = null
            isHealthyStreaming = false
            instantSwitchSignal.trySend(Unit)
        }
    }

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
                    val scheme = request?.url?.scheme?.lowercase() ?: ""
                    return scheme != "http" && scheme != "https" && scheme != "about"
                }

                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    super.onPageStarted(view, url, favicon)
                    if (isWatchView && url?.contains("twitch.tv") == true) {
                        view?.evaluateJavascript(
                            TwitchScripts.enforceUltraLightJs(stealthThrottleRaf = !prefs.showPreview),
                            null
                        )
                    } else if (!isWatchView && url?.contains("/drops/inventory") == true) {
                        view?.evaluateJavascript(TwitchScripts.INSTALL_INVENTORY_CLAIM_OBSERVER_JS, null)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    CookieManager.getInstance().flush()
                    if (isWatchView && url?.contains("twitch.tv") == true) {
                        view?.evaluateJavascript(
                            TwitchScripts.enforceUltraLightJs(stealthThrottleRaf = !prefs.showPreview),
                            null
                        )
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    if (isWatchView && currentMode == ServiceMode.WATCHING) {
                        DropsStateRepository.log("WebView 렌더러 복구")
                        lifecycleScope.launch(Dispatchers.Main) {
                            recoverWatchWebView()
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
            watchWebView?.loadUrl(TwitchConfig.channelUrl(ch))
        }
    }

    private fun resolveOverlayMode(): OverlayMode = when {
        currentMode == ServiceMode.WATCHING && prefs.showPreview -> OverlayMode.PREVIEW
        isScanningDom -> OverlayMode.STEALTH_SCAN
        else -> OverlayMode.STEALTH_WATCH
    }

    private fun applyOverlayMode() {
        val wm = windowManager ?: return
        val container = overlayContainer ?: return
        if (!Settings.canDrawOverlays(this)) return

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
                    delay(HEALTH_RECOVER_MS)
                }
                continue
            }

            checkWatchHealth()
            if (activeChannel == null) {
                // Zero-delay immediate channel switch when offline/game-change/error/stall is detected
                continue
            }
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

    private suspend fun findAndOpenTargetChannel() = watchMutex.withLock {
        val targetGame = prefs.targetGame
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
        val preferred = prefs.preferredStreamersList().filter { !isOnCooldown(it, now) }
        for (candidate in preferred) {
            DropsStateRepository.log("선호 채널 확인: $candidate")
            loadWatchUrl(TwitchConfig.channelUrl(candidate))
            val health = pollUntilReady(initialDelayMs = 2_500L, stepMs = 1_500L, maxAttempts = 5) {
                val h = evalWatchJson(TwitchScripts.checkStreamHealthJs(targetGame.jsMode))
                val ready = h != null && (h.optBoolean("offline", false) || h.optBoolean("hasVideo", false))
                h to ready
            }
            val offline = health?.optBoolean("offline", true) ?: true
            val isTarget = health?.optBoolean("isTargetGame", true) ?: true
            val detected = health?.optString("detectedGame", "eft") ?: "eft"
            val hasVideo = health?.optBoolean("hasVideo", false) ?: false
            if (!offline && isTarget && hasVideo) {
                val gKey = if (detected == "arena") "arena" else "eft"
                activateChannel(candidate, gKey)
                return@withLock
            } else {
                putOnCooldown(candidate)
            }
        }

        var chosenChannel: String? = null
        var chosenGameKey = if (targetGame == TargetGame.ARENA_ONLY) "arena" else "eft"
        var candidateCount = 0

        withScanViewport {
            for ((gameKey, urls) in directoryScanPlan(targetGame)) {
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
            DropsStateRepository.log("라이브 방송 없음 · 잠시 후 재시도")
            DropsStateRepository.update {
                it.copy(
                    currentChannel = "-",
                    playerState = "라이브 방송 대기 중",
                    perfStatsText = buildPerfSummary()
                )
            }
            refreshServiceNotification()
            return@withLock
        }

        val gLabel = if (chosenGameKey == "arena") "아레나" else "본편"
        DropsStateRepository.log("채널 선택: [$gLabel] $target (후보 ${candidateCount}개)")
        loadWatchUrl(TwitchConfig.channelUrl(target))
        activateChannel(target, chosenGameKey)
    }

    private suspend fun <T> withScanViewport(block: suspend () -> T): T {
        isScanningDom = true
        withContext(Dispatchers.Main) { applyOverlayMode() }
        return try {
            block()
        } finally {
            isScanningDom = false
            withContext(Dispatchers.Main) { applyOverlayMode() }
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

    private fun activateChannel(channel: String, gameKey: String) {
        activeChannel = channel
        activeChannelGameKey = gameKey
        lastVideoTime = -1.0
        lastVideoHeight = 160
        stallCount = 0
        isHealthyStreaming = false
        val display = formatChannelDisplay(channel, gameKey)
        DropsStateRepository.update {
            it.copy(
                currentChannel = display,
                playerState = "연결 중 · 160p 음소거",
                perfStatsText = buildPerfSummary()
            )
        }
        refreshServiceNotification()
    }

    private suspend fun checkWatchHealth() = watchMutex.withLock {
        val channel = activeChannel ?: return@withLock
        val targetGame = prefs.targetGame
        withContext(Dispatchers.Main) {
            watchWebView?.evaluateJavascript(
                TwitchScripts.enforceUltraLightJs(stealthThrottleRaf = !prefs.showPreview),
                null
            )
        }
        val health = evalWatchJson(TwitchScripts.checkStreamHealthJs(targetGame.jsMode)) ?: return@withLock

        if (health.optBoolean("loggedOut", false)) {
            handleLoginExpired()
            return@withLock
        }

        val offline = health.optBoolean("offline", false)
        val isTargetGame = health.optBoolean("isTargetGame", true)
        val detectedGame = health.optString("detectedGame", activeChannelGameKey)
        val playerError = health.optString("playerError", "")
        val hasVideo = health.optBoolean("hasVideo", false)
        val paused = health.optBoolean("paused", true)
        val currentTime = health.optDouble("currentTime", 0.0)
        val readyState = health.optInt("readyState", 0)
        val videoHeight = health.optInt("videoHeight", 0)
        val chatCollapsed = health.optBoolean("chatCollapsed", true)
        val downgraded = health.optBoolean("qualityDowngradeTriggered", false)

        if (detectedGame == "eft" || detectedGame == "arena") {
            activeChannelGameKey = detectedGame
        }
        if (videoHeight > 0) lastVideoHeight = videoHeight
        lastChatCollapsed = chatCollapsed

        if (downgraded) {
            DropsStateRepository.log("화질 하향: ${videoHeight}p -> 160p")
        }

        if (offline) {
            DropsStateRepository.log("방송 종료 ($channel) -> 채널 전환")
            putOnCooldown(channel)
            activeChannel = null
            isHealthyStreaming = false
            return@withLock
        }

        if (!isTargetGame) {
            DropsStateRepository.log("게임 변경 ($channel) -> 채널 전환")
            putOnCooldown(channel)
            activeChannel = null
            isHealthyStreaming = false
            return@withLock
        }

        if (playerError.isNotBlank()) {
            DropsStateRepository.log("플레이어 오류 -> 채널 전환")
            putOnCooldown(channel)
            activeChannel = null
            isHealthyStreaming = false
            return@withLock
        }

        val progressed = hasVideo && readyState >= 2 && !paused &&
            (lastVideoTime < 0 || abs(currentTime - lastVideoTime) > 0.2)

        val display = formatChannelDisplay(channel, activeChannelGameKey)
        if (progressed) {
            lastVideoTime = currentTime
            stallCount = 0
            isHealthyStreaming = true
            DropsStateRepository.update {
                it.copy(
                    currentChannel = display,
                    playerState = "정상 시청 중 · ${lastVideoHeight}p 음소거",
                    perfStatsText = buildPerfSummary()
                )
            }
            refreshServiceNotification()
        } else {
            stallCount += 1
            lastVideoTime = currentTime
            isHealthyStreaming = false
            DropsStateRepository.update {
                it.copy(
                    currentChannel = display,
                    playerState = "재생 확인 중 ($stallCount/3)",
                    perfStatsText = buildPerfSummary()
                )
            }
            refreshServiceNotification()
            if (stallCount >= 3) {
                DropsStateRepository.log("영상 정체 ($channel) -> 채널 전환")
                putOnCooldown(channel)
                activeChannel = null
            }
        }
    }

    private suspend fun checkInventoryNow(
        manual: Boolean,
        selectedDropNames: List<String>? = null
    ) = inventoryMutex.withLock {
        val (allowed, _) = isNetworkAllowed()
        if (!allowed || !TwitchConfig.isLoggedIn()) return@withLock

        val targetGame = prefs.targetGame
        val selectiveMode = !selectedDropNames.isNullOrEmpty()
        if (selectiveMode) {
            DropsStateRepository.log("선택 드롭스 수령 요청 (${selectedDropNames!!.size}개)")
        } else if (manual) {
            DropsStateRepository.log("인벤토리 확인 중")
        }

        var shouldRecheckCampaignEnded = false

        withScanViewport {
            var tempWebView: BackgroundWebView? = null
            try {
                tempWebView = withContext(Dispatchers.Main) {
                    ensureOverlayContainer()
                    // Use native Android User-Agent (matches Sec-CH-UA & LoginActivity session),
                    // disable ResourceBlocker and image blocking on /drops/inventory so Twitch's
                    // Kasada Client-Integrity & DropsPage_ClaimDropRewards succeed identically to Chrome.
                    createManagedWebView(
                        isWatchView = false,
                        useResourceBlocker = false,
                        useDesktopUserAgent = false
                    ).apply {
                        setStealthImageBlocking(false)
                        alpha = if (prefs.showPreview) 0.01f else 1f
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

                val autoClaim = if (selectiveMode) false else prefs.autoClaimDrops
                val invJs = TwitchScripts.scanAndClaimInventoryJs(
                    targetMode = targetGame.jsMode,
                    autoClaim = autoClaim,
                    selectedNames = selectedDropNames.orEmpty()
                )
                var result = pollUntilReady(initialDelayMs = 3_500L, stepMs = 1_500L, maxAttempts = 5) {
                    withContext(Dispatchers.Main) {
                        tempWebView.evaluateJavascript(TwitchScripts.INSTALL_INVENTORY_CLAIM_OBSERVER_JS, null)
                    }
                    val r = evalWebViewJson(tempWebView, invJs)
                    val hasProgress = (r?.optJSONArray("progressSummaries")?.length() ?: 0) > 0
                    val ready = r != null && (
                        r.optBoolean("loggedOut", false) ||
                            r.optInt("claimedCount", 0) > 0 ||
                            r.optInt("readyToClaimCount", 0) > 0 ||
                            (r.optBoolean("targetFound", false) && hasProgress)
                        )
                    r to ready
                }
                if (result != null &&
                    result.optBoolean("targetFound", false) &&
                    result.optInt("claimedCount", 0) == 0 &&
                    result.optInt("readyToClaimCount", 0) == 0 &&
                    !result.optBoolean("loggedOut", false)
                ) {
                    delay(1_500L)
                    result = evalWebViewJson(tempWebView, invJs) ?: result
                }
                if (result != null &&
                    !result.optBoolean("targetFound", false) &&
                    !result.optBoolean("loggedOut", false)
                ) {
                    val scrollJs = TwitchScripts.scrollTwitchContainersJs(900)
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

                val claimedNow = result.optInt("claimedCount", 0)
                val readyToClaim = result.optInt("readyToClaimCount", 0)
                val targetFound = result.optBoolean("targetFound", false)
                val eftInProgress = result.optBoolean("eftInProgress", false)
                val arenaInProgress = result.optBoolean("arenaInProgress", false)
                val needsLink = result.optBoolean("needsAccountLink", false)
                val maxPct = result.optInt("maxProgressPct", -1)

                val unclickedReadyNames = mutableListOf<String>()
                val readyArr = result.optJSONArray("readyDrops")
                if (readyArr != null) {
                    for (i in 0 until readyArr.length()) {
                        val n = readyArr.optString(i).trim()
                        if (n.isNotEmpty()) unclickedReadyNames.add(n)
                    }
                }
                val finalReadyNames = unclickedReadyNames.toMutableList()

                if (targetFound || claimedNow > 0 || readyToClaim > 0) {
                    emptyInventoryChecks = 0
                } else {
                    emptyInventoryChecks += 1
                    if (emptyInventoryChecks >= 3) {
                        shouldRecheckCampaignEnded = true
                    }
                }

                if (targetGame == TargetGame.BOTH) {
                    if (activeChannelGameKey == "eft" && !eftInProgress && arenaInProgress) {
                        preferredBothGameKey = "arena"
                        DropsStateRepository.log("본편 완료 / 아레나 잔여 -> 아레나 전환")
                        activeChannel = null
                    } else if (activeChannelGameKey == "arena" && !arenaInProgress && eftInProgress) {
                        preferredBothGameKey = "eft"
                        DropsStateRepository.log("아레나 완료 / 본편 잔여 -> 본편 전환")
                        activeChannel = null
                    }
                }

                currentInventoryIntervalMs = when {
                    maxPct >= 90 -> INVENTORY_NEAR_COMPLETE_MS
                    targetFound -> INVENTORY_NORMAL_MS
                    else -> INVENTORY_IDLE_MS
                }

                if (claimedNow > 0) {
                    // Wait for Twitch DropsPage_ClaimDropRewards response, retry once if button is still active,
                    // and only count drops confirmed removed/disabled from the DOM.
                    var allConfirmed = mutableListOf<String>()
                    var lastGqlAttempted = 0
                    var lastGqlSucceeded = 0
                    var lastGqlStatus = ""
                    var lastGqlError = ""
                    var lastRejectReason = ""
                    var remainingCount = claimedNow
                    var remainingPendingNames = emptyList<String>()

                    delay(3_500L)
                    for (attempt in 0 until 4) {
                        val verify = evalWebViewJson(tempWebView, TwitchScripts.VERIFY_CLAIMED_DROPS_JS)
                        if (verify != null) {
                            val confirmedArr = verify.optJSONArray("confirmedNames")
                            if (confirmedArr != null) {
                                for (i in 0 until confirmedArr.length()) {
                                    val name = confirmedArr.optString(i).trim()
                                    if (name.isNotEmpty()) allConfirmed.add(name)
                                }
                            }
                            remainingCount = verify.optInt("remainingCount", 0)
                            val remArr = verify.optJSONArray("remainingNames")
                            val remList = mutableListOf<String>()
                            if (remArr != null) {
                                for (i in 0 until remArr.length()) {
                                    val rn = remArr.optString(i).trim()
                                    if (rn.isNotEmpty()) remList.add(rn)
                                }
                            }
                            remainingPendingNames = remList
                            lastGqlAttempted = verify.optInt("gqlAttempted", lastGqlAttempted)
                            lastGqlSucceeded = verify.optInt("gqlSucceeded", lastGqlSucceeded)
                            lastGqlStatus = verify.optString("gqlStatus", lastGqlStatus)
                            lastGqlError = verify.optString("gqlError", lastGqlError)
                            val rej = verify.optString("rejectReason", "")
                            if (rej.isNotBlank()) lastRejectReason = rej
                            val loading = verify.optInt("loadingCount", 0)
                            if (remainingCount <= 0) break
                            if (lastGqlError.contains("integrity", ignoreCase = true)) {
                                // Twitch anti-bot integrity gate rejected embedded WebView claim — do not retry in loop
                                break
                            }
                            if (attempt == 1 && loading == 0) {
                                // Retry click once only if button is NOT still loading
                                evalWebViewJson(tempWebView, TwitchScripts.RETRY_PENDING_CLAIMS_JS)
                            }
                        }
                        if (remainingCount <= 0) break
                        delay(2_000L)
                    }

                    if (remainingPendingNames.isNotEmpty()) {
                        for (rn in remainingPendingNames) {
                            if (!finalReadyNames.contains(rn)) finalReadyNames.add(rn)
                        }
                    }

                    val uniqueConfirmed = mutableListOf<String>()
                    for (name in allConfirmed) {
                        if (prefs.recordClaimedRewardKeyIfNew(name)) {
                            uniqueConfirmed.add(name)
                        }
                    }

                    if (uniqueConfirmed.isNotEmpty()) {
                        val delta = uniqueConfirmed.size
                        val newTotal = prefs.incrementClaimedCount(delta)
                        val names = uniqueConfirmed.joinToString(", ")

                        DropsStateRepository.log("수령 완료 (+${delta}, 누적 ${newTotal}): $names")
                        DropsStateRepository.update { it.copy(claimedCount = newTotal) }
                        postAlertNotification(
                            NOTIFICATION_ID_CLAIMED,
                            "드롭스 수령 완료 (+${delta}개)",
                            "누적 ${newTotal}개 · $names"
                        )
                    } else if (lastRejectReason.isNotBlank()) {
                        DropsStateRepository.log("수령 제외: $lastRejectReason")
                    } else if (lastGqlError.contains("integrity", ignoreCase = true)) {
                        val readyCnt = maxOf(finalReadyNames.size, remainingCount)
                        val previewNames = finalReadyNames.take(3).joinToString(", ")
                        DropsStateRepository.log("트위치 보안 검증(Integrity)으로 WebView 자동 수령 제한 · 달성 ${readyCnt}개 대기 (트위치에서 바로 받기 이용)")
                        if (readyCnt != lastReadyToClaimAlertCount || manual) {
                            lastReadyToClaimAlertCount = readyCnt
                            postAlertNotification(
                                NOTIFICATION_ID_CLAIMED,
                                "드롭스 ${readyCnt}개 달성 완료 · 눌러서 바로 수령",
                                if (previewNames.isNotBlank()) {
                                    "$previewNames · 트위치 인벤토리에서 '지금 받기'를 눌러 수령하세요."
                                } else {
                                    "트위치 인벤토리에서 '지금 받기'를 눌러 수령하세요."
                                },
                                targetUrl = TwitchConfig.TWITCH_INVENTORY_URL
                            )
                        }
                    } else if (remainingCount > 0) {
                        val gqlDiag = listOfNotNull(
                            "GQL ${lastGqlSucceeded}/${lastGqlAttempted}".takeIf { lastGqlAttempted > 0 },
                            lastGqlStatus.takeIf { it.isNotBlank() },
                            lastGqlError.takeIf { it.isNotBlank() }
                        ).joinToString(" · ").ifBlank { "응답 대기" }
                        DropsStateRepository.log("수령 미반영 (${remainingCount}건 대기 · $gqlDiag) · 다음 주기 재시도")
                    } else {
                        DropsStateRepository.log("이미 수령 처리된 드롭스 (중복 카운트 방지)")
                    }
                } else if (!autoClaim && readyToClaim > 0) {
                    if (readyToClaim != lastReadyToClaimAlertCount || manual) {
                        lastReadyToClaimAlertCount = readyToClaim
                        val previewNames = finalReadyNames.take(3).joinToString(", ")
                        DropsStateRepository.log("달성 완료 ${readyToClaim}개 대기 중 ($previewNames)")
                        postAlertNotification(
                            NOTIFICATION_ID_CLAIMED,
                            "드롭스 ${readyToClaim}개 달성 완료 · 눌러서 수령",
                            if (previewNames.isNotBlank()) {
                                "$previewNames · 탭하면 트위치 인벤토리가 바로 열립니다."
                            } else {
                                "탭하면 트위치 인벤토리가 바로 열립니다."
                            },
                            targetUrl = TwitchConfig.TWITCH_INVENTORY_URL
                        )
                    }
                } else if (readyToClaim == 0) {
                    lastReadyToClaimAlertCount = 0
                }

                if (needsLink) {
                    DropsStateRepository.log("BSG 계정 미연동 감지 (profile.tarkov.com 확인)")
                }

                val finalReadyCount = finalReadyNames.size
                val summaries = result.optJSONArray("progressSummaries")
                val progressText = buildString {
                    if (finalReadyCount > 0) {
                        append("달성(수령 가능) ${finalReadyCount}개: ")
                        append(finalReadyNames.take(3).joinToString(", "))
                        if (finalReadyCount > 3) append(" 외 ${finalReadyCount - 3}개")
                        if (summaries != null && summaries.length() > 0) append("\n")
                    }
                    if (summaries != null && summaries.length() > 0) {
                        for (i in 0 until minOf(summaries.length(), 4)) {
                            if (i > 0) append("\n")
                            append("• ").append(summaries.optString(i))
                        }
                    } else if (finalReadyCount == 0) {
                        if (targetFound) {
                            append("[${targetGame.shortBadge}] 드롭스 진행률 집계 중")
                        } else {
                            append("진행 중인 [${targetGame.shortBadge}] 드롭스 없음")
                        }
                    }
                }

                DropsStateRepository.update {
                    it.copy(
                        dropProgressText = progressText,
                        readyToClaimCount = finalReadyCount,
                        readyDropNames = finalReadyNames.toList(),
                        claimedCount = prefs.totalClaimedCount,
                        perfStatsText = buildPerfSummary()
                    )
                }
                refreshServiceNotification()

                if (manual && claimedNow == 0) {
                    val first = progressText.lineSequence().firstOrNull() ?: progressText
                    DropsStateRepository.log("인벤토리: $first")
                }
            } finally {
                withContext(Dispatchers.Main) {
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

        if (shouldRecheckCampaignEnded && currentMode == ServiceMode.WATCHING) {
            DropsStateRepository.log("드롭스 종료 여부 확인 중")
            withContext(Dispatchers.Main) {
                startUnifiedAutoMode(initialLog = false)
            }
        }
    }

    private fun buildPerfSummary(): String {
        val blocked = ResourceBlocker.totalBlocked()
        val chatTag = if (lastChatCollapsed) "채팅 차단" else "채팅 접기 대기"
        return "${lastVideoHeight}p 음소거 · $chatTag · 데이터 절약 모드 ${blocked}건 차단"
    }

    private fun handleLoginExpired() {
        DropsStateRepository.update {
            it.copy(
                needsLogin = true,
                playerState = "트위치 재로그인 필요"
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
        channelCooldowns[channel.lowercase()] = System.currentTimeMillis() + CHANNEL_COOLDOWN_MS
    }

    private fun isOnCooldown(channel: String, now: Long): Boolean {
        val until = channelCooldowns[channel.lowercase()] ?: return false
        if (now >= until) {
            channelCooldowns.remove(channel.lowercase())
            return false
        }
        return true
    }

    private suspend fun loadWatchUrl(url: String) {
        withContext(Dispatchers.Main) {
            watchWebView?.loadUrl(url)
        }
    }

    private suspend fun evalWatchJson(script: String): JSONObject? =
        evalWebViewJson(watchWebView, script)

    private suspend fun evalWebViewJson(webView: WebView?, script: String): JSONObject? {
        if (webView == null) return null
        return withContext(Dispatchers.Main) {
            val raw = suspendCancellableCoroutine<String?> { cont ->
                try {
                    webView.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
            if (raw.isNullOrBlank() || raw == "null") return@withContext null
            try {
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

        DropsStateRepository.update {
            it.copy(
                mode = ServiceMode.IDLE,
                currentChannel = "-",
                playerState = "대기 중",
                perfStatsText = "-"
            )
        }

        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.tarkovdrops.auto.ACTION_START"
        const val ACTION_STOP = "com.tarkovdrops.auto.ACTION_STOP"
        const val ACTION_CHECK_INVENTORY = "com.tarkovdrops.auto.ACTION_CHECK_INVENTORY"
        const val ACTION_CLAIM_SELECTED = "com.tarkovdrops.auto.ACTION_CLAIM_SELECTED"
        const val EXTRA_SELECTED_DROP_NAMES = "selected_drop_names"
        const val ACTION_SWITCH_CHANNEL = "com.tarkovdrops.auto.ACTION_SWITCH_CHANNEL"
        const val ACTION_UPDATE_PREVIEW = "com.tarkovdrops.auto.ACTION_UPDATE_PREVIEW"
        const val ACTION_UPDATE_TARGET_GAME = "com.tarkovdrops.auto.ACTION_UPDATE_TARGET_GAME"
        const val ACTION_REFRESH_NETWORK = "com.tarkovdrops.auto.ACTION_REFRESH_NETWORK"
        const val ACTION_REFRESH_NOTIFICATION = "com.tarkovdrops.auto.ACTION_REFRESH_NOTIFICATION"

        private const val NOTIFICATION_ID_SERVICE = 1001
        private const val NOTIFICATION_ID_CLAIMED = 1002
        private const val NOTIFICATION_ID_LOGIN = 1003
        private const val NOTIFICATION_ID_DROPS_STARTED = 1004

        private const val HEALTH_STEADY_MS = 60_000L
        private const val HEALTH_RECOVER_MS = 12_000L

        private const val INVENTORY_NEAR_COMPLETE_MS = 90_000L
        private const val INVENTORY_NORMAL_MS = 300_000L
        private const val INVENTORY_IDLE_MS = 480_000L

        private const val CAMPAIGN_POLL_INTERVAL_MS = 10 * 60 * 1000L
        private const val CAMPAIGN_RETRY_ERROR_MS = 60_000L
        private const val CHANNEL_COOLDOWN_MS = 20 * 60 * 1000L
    }
}
