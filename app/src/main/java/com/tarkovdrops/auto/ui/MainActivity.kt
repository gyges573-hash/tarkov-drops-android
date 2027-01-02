package com.tarkovdrops.auto.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tarkovdrops.auto.R
import com.tarkovdrops.auto.data.AppPrefs
import com.tarkovdrops.auto.data.CampaignScheduleParser
import com.tarkovdrops.auto.data.DropsStateRepository
import com.tarkovdrops.auto.data.DropsStatus
import com.tarkovdrops.auto.data.ReleaseInfo
import com.tarkovdrops.auto.data.ServiceMode
import com.tarkovdrops.auto.data.TargetGame
import com.tarkovdrops.auto.data.UpdateCheckResult
import com.tarkovdrops.auto.data.UpdateChecker
import com.tarkovdrops.auto.databinding.ActivityMainBinding
import com.tarkovdrops.auto.service.AutoWakeScheduler
import com.tarkovdrops.auto.service.DropsForegroundService
import com.tarkovdrops.auto.webview.BackgroundWebView
import com.tarkovdrops.auto.webview.CampaignRouting
import com.tarkovdrops.auto.webview.ChannelAccess
import com.tarkovdrops.auto.webview.ResourceBlocker
import com.tarkovdrops.auto.webview.TwitchConfig
import com.tarkovdrops.auto.webview.TwitchGqlClient
import com.tarkovdrops.auto.webview.TwitchScripts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private enum class RequiredPerm(
        val title: String,
        val shortReason: String,
        val stepGuide: String
    ) {
        NOTIFICATIONS(
            title = "1. 알림 표시",
            shortReason = "상단 알림창에 현재 시청 채널·진행률·대기 상태를 표시하고, 드롭스 시작·수령 시 알림을 보내기 위해 필요합니다.",
            stepGuide = "시스템 팝업에서 '허용'을 눌러주세요."
        ),
        OVERLAY(
            title = "2. 다른 앱 위에 표시",
            shortReason = "유튜브·크롬을 전체화면으로 보는 동안에도 트위치 재생이 OS에 의해 일시정지되지 않도록 보이지 않는 투명 뷰를 유지합니다. (화면 시야나 터치는 방해하지 않습니다.)",
            stepGuide = "설정 화면에서 '타르코프 드롭스' 항목의 스위치를 켠 뒤 뒤로 돌아오세요."
        ),
        BATTERY(
            title = "3. 배터리 제한 없음",
            shortReason = "화면이 꺼지거나 장시간 대기·시청할 때 삼성/안드로이드 절전 기능이 앱을 강제 종료하지 않도록 방지합니다.",
            stepGuide = "팝업에서 '허용'을 누르거나 배터리 설정에서 '제한 없음'을 선택해 주세요."
        )
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private var bsgCheckJob: Job? = null
    private var scheduleCheckJob: Job? = null
    private var updateCheckJob: Job? = null

    private var guidedPermFlowActive = false
    private var autoStartAfterPerms = false
    private var lastRequestedPerm: RequiredPerm? = null

    private var notifSystemPromptTried = false
    private var openedNotifSettings = false
    private var logsExpanded = false
    private var openedInventoryTab = false

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshPermissionsUi()
            lastRequestedPerm = null
            if (!granted) {
                val permanentlyDenied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
                if (permanentlyDenied && !openedNotifSettings) {
                    openedNotifSettings = true
                    openAppNotificationSettings()
                } else {
                    guidedPermFlowActive = false
                    autoStartAfterPerms = false
                }
                return@registerForActivityResult
            }
            if (guidedPermFlowActive) {
                continueGuidedPermissionFlow()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)

        setupInputsAndListeners()
        if (prefs.autoWakeEnabled) {
            AutoWakeScheduler.restoreSavedScheduleIfEnabled(this)
        }
        observeDropsState()
        binding.tvAppVersion.text = "버전 v${currentAppVersion()}"
        checkForUpdates(manual = false)

        if (intent?.getBooleanExtra(EXTRA_OPEN_INVENTORY_POPUP, false) == true) {
            intent.removeExtra(EXTRA_OPEN_INVENTORY_POPUP)
            binding.root.post { openInventoryCustomTab() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_INVENTORY_POPUP, false)) {
            intent.removeExtra(EXTRA_OPEN_INVENTORY_POPUP)
            openInventoryCustomTab()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshLoginStatusUi()
        refreshBsgLinkUi()
        refreshPermissionsUi()
        refreshAutoWakeUi()

        if (openedInventoryTab) {
            openedInventoryTab = false
            if (DropsStateRepository.state.value.isRunning) {
                sendServiceAction(DropsForegroundService.ACTION_CHECK_INVENTORY)
            }
        }

        if (guidedPermFlowActive) {
            if (openedNotifSettings) {
                openedNotifSettings = false
                lastRequestedPerm = null
                if (!isNotificationGranted()) {
                    // User returned without enabling notifications -> stop guided loop cleanly
                    guidedPermFlowActive = false
                    autoStartAfterPerms = false
                    return
                }
                continueGuidedPermissionFlow()
                return
            }
            val prev = lastRequestedPerm
            if (prev != null && prev != RequiredPerm.NOTIFICATIONS) {
                lastRequestedPerm = null
                val stillMissingPrev = when (prev) {
                    RequiredPerm.OVERLAY -> !Settings.canDrawOverlays(this)
                    RequiredPerm.BATTERY -> !isBatteryIgnored()
                    RequiredPerm.NOTIFICATIONS -> !isNotificationGranted()
                }
                if (stillMissingPrev) {
                    guidedPermFlowActive = false
                    autoStartAfterPerms = false
                    return
                }
                continueGuidedPermissionFlow()
                return
            }
        }

        if (!prefs.permissionIntroShown && missingPermissions().isNotEmpty()) {
            prefs.permissionIntroShown = true
            showAllPermissionsRationaleDialog(autoStartWhenDone = false)
            return
        }

        if (TwitchConfig.isLoggedIn() && prefs.bsgLinkState == "unknown" && bsgCheckJob?.isActive != true) {
            runBsgLinkCheck(manual = false)
        }
    }

    override fun onDestroy() {
        bsgCheckJob?.cancel()
        scheduleCheckJob?.cancel()
        updateCheckJob?.cancel()
        super.onDestroy()
    }

    private fun setupInputsAndListeners() {
        val initialBtnId = when (prefs.targetGame) {
            TargetGame.BOTH -> R.id.btnGameBoth
            TargetGame.EFT_ONLY -> R.id.btnGameEft
            TargetGame.ARENA_ONLY -> R.id.btnGameArena
        }
        binding.toggleTargetGame.check(initialBtnId)
        binding.tvStatusCardTitle.text = "실시간 현황 · ${prefs.targetGame.shortBadge}"
        binding.toggleTargetGame.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val chosen = when (checkedId) {
                R.id.btnGameEft -> TargetGame.EFT_ONLY
                R.id.btnGameArena -> TargetGame.ARENA_ONLY
                else -> TargetGame.BOTH
            }
            if (prefs.targetGame != chosen) {
                prefs.targetGame = chosen
                binding.tvStatusCardTitle.text = "실시간 현황 · ${chosen.shortBadge}"
                DropsStateRepository.log("대상 게임 변경: ${chosen.displayName}")
                if (DropsStateRepository.state.value.isRunning) {
                    sendServiceAction(DropsForegroundService.ACTION_UPDATE_TARGET_GAME)
                }
            }
        }

        binding.etPreferredStreamers.setText(prefs.preferredStreamersRaw)
        binding.etPreferredStreamers.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                prefs.preferredStreamersRaw = s?.toString() ?: ""
            }
        })

        binding.switchAutoWake.isChecked = prefs.autoWakeEnabled
        binding.switchAutoWake.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoWakeEnabled = isChecked
            if (isChecked) {
                val wakeMs = AutoWakeScheduler.scheduleSmartNextWake(this)
                val whenStr = CampaignScheduleParser.formatShortDateTime(wakeMs)
                DropsStateRepository.log("꺼져 있어도 자동 기상 ON (예약: $whenStr)")
            } else {
                AutoWakeScheduler.cancel(this)
                DropsStateRepository.log("꺼져 있어도 자동 기상 OFF")
            }
            refreshAutoWakeUi()
        }

        binding.btnCheckSchedule.setOnClickListener {
            if (!ensureLoggedIn()) return@setOnClickListener
            runScheduleCheck()
        }

        binding.switchWifiOnly.isChecked = prefs.wifiOnly
        binding.switchWifiOnly.setOnCheckedChangeListener { _, isChecked ->
            prefs.wifiOnly = isChecked
            DropsStateRepository.log(if (isChecked) "Wi-Fi 전용 ON" else "Wi-Fi 전용 OFF")
            if (DropsStateRepository.state.value.isRunning) {
                sendServiceAction(DropsForegroundService.ACTION_REFRESH_NETWORK)
            }
        }

        binding.switchShowPreview.isChecked = prefs.showPreview
        binding.switchShowPreview.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !Settings.canDrawOverlays(this)) {
                binding.switchShowPreview.isChecked = false
                showSinglePermissionDialog(RequiredPerm.OVERLAY)
                return@setOnCheckedChangeListener
            }
            prefs.showPreview = isChecked
            if (DropsStateRepository.state.value.mode == ServiceMode.WATCHING) {
                sendServiceAction(DropsForegroundService.ACTION_UPDATE_PREVIEW)
            }
        }

        binding.btnTwitchLogin.setOnClickListener {
            startActivity(Intent(this, LoginActivity::class.java))
        }

        binding.btnCheckBsgLink.setOnClickListener {
            if (!ensureLoggedIn()) return@setOnClickListener
            runBsgLinkCheck(manual = true)
        }

        binding.btnOpenBsgProfile.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TwitchConfig.BSG_PROFILE_URL)))
            } catch (_: Exception) {
                Toast.makeText(this, "브라우저를 열 수 없습니다.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnToggleService.setOnClickListener {
            if (DropsStateRepository.state.value.isRunning) {
                sendServiceAction(DropsForegroundService.ACTION_STOP)
            } else {
                if (!ensureLoggedIn()) return@setOnClickListener
                if (missingPermissions().isNotEmpty()) {
                    showAllPermissionsRationaleDialog(autoStartWhenDone = true)
                    return@setOnClickListener
                }
                proceedStartService()
            }
        }

        binding.btnCheckInventoryNow.setOnClickListener {
            if (!DropsStateRepository.state.value.isRunning) {
                Toast.makeText(this, "먼저 자동 실행을 시작해 주세요.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.progressStatusBusy.visibility = View.VISIBLE
            sendServiceAction(DropsForegroundService.ACTION_CHECK_INVENTORY)
        }

        binding.btnSwitchChannelNow.setOnClickListener {
            if (DropsStateRepository.state.value.mode != ServiceMode.WATCHING) {
                Toast.makeText(this, "시청 중일 때만 전환할 수 있습니다.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.progressStatusBusy.visibility = View.VISIBLE
            sendServiceAction(DropsForegroundService.ACTION_SWITCH_CHANNEL)
        }

        binding.btnGrantAllPerms.setOnClickListener {
            showAllPermissionsRationaleDialog(autoStartWhenDone = false)
        }

        binding.btnPermNotif.setOnClickListener {
            showSinglePermissionDialog(RequiredPerm.NOTIFICATIONS)
        }

        binding.btnPermOverlay.setOnClickListener {
            showSinglePermissionDialog(RequiredPerm.OVERLAY)
        }

        binding.btnPermBattery.setOnClickListener {
            showSinglePermissionDialog(RequiredPerm.BATTERY)
        }

        binding.layoutLogHeader.setOnClickListener {
            logsExpanded = !logsExpanded
            binding.layoutLogContent.visibility = if (logsExpanded) View.VISIBLE else View.GONE
            binding.tvLogToggle.text = if (logsExpanded) "접기 ▴" else "펼쳐보기 ▾"
            if (logsExpanded) {
                renderLogText(DropsStateRepository.state.value.logs)
            }
        }

        binding.btnClearLog.setOnClickListener {
            DropsStateRepository.clearLogs()
        }

        binding.layoutReadyCount.setOnClickListener {
            openReadyDropsDialog()
        }

        binding.btnSelectClaim.setOnClickListener {
            openReadyDropsDialog()
        }

        binding.btnOpenInventory.setOnClickListener {
            openInventoryCustomTab()
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkForUpdates(manual = true)
        }

        binding.btnOpenGithub.setOnClickListener {
            openExternalUrl(UpdateChecker.GITHUB_REPO_URL)
        }
    }

    private fun currentAppVersion(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: "3.4.0"
    } catch (_: Exception) {
        "3.4.0"
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "브라우저를 열 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkForUpdates(manual: Boolean) {
        if (updateCheckJob?.isActive == true) return
        if (!manual) {
            val elapsed = System.currentTimeMillis() - prefs.lastAutoUpdateCheckMs
            if (elapsed < 12 * 60 * 60 * 1000L) return
        }
        val currentVer = currentAppVersion()
        if (manual) {
            binding.btnCheckUpdate.isEnabled = false
            binding.progressUpdateCheck.visibility = View.VISIBLE
            binding.tvUpdateStatus.text = "확인 중..."
            binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
        }

        updateCheckJob = lifecycleScope.launch {
            val result = UpdateChecker.checkLatestRelease(currentVer)
            if (isFinishing || isDestroyed) return@launch
            binding.btnCheckUpdate.isEnabled = true
            binding.progressUpdateCheck.visibility = View.GONE

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    prefs.lastAutoUpdateCheckMs = System.currentTimeMillis()
                    val rel = result.release
                    binding.tvUpdateStatus.text = "새 버전 ${rel.tagName}"
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_gold))
                    DropsStateRepository.log("새 버전 발견: ${rel.tagName} (현재 v$currentVer)")
                    showUpdateAvailableDialog(rel, currentVer)
                }
                is UpdateCheckResult.UpToDate -> {
                    prefs.lastAutoUpdateCheckMs = System.currentTimeMillis()
                    binding.tvUpdateStatus.text = "최신 버전"
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_ok))
                    if (manual) {
                        Toast.makeText(
                            this@MainActivity,
                            "현재 최신 버전입니다 (v$currentVer)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is UpdateCheckResult.Error -> {
                    binding.tvUpdateStatus.text = "확인 실패"
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                    if (manual) {
                        Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(release: ReleaseInfo, currentVer: String) {
        val summary = release.notes
            .lineSequence()
            .filter { it.isNotBlank() }
            .take(8)
            .joinToString("\n")
            .take(450)

        val message = buildString {
            append("현재 버전: v$currentVer\n")
            append("최신 버전: ${release.tagName}\n")
            if (summary.isNotBlank()) {
                append("\n").append(summary)
            }
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("새 버전 업데이트 (${release.tagName})")
            .setMessage(message)

        if (!release.apkDownloadUrl.isNullOrBlank()) {
            builder.setPositiveButton("APK 바로 받기") { _, _ ->
                openExternalUrl(release.apkDownloadUrl)
            }
            builder.setNeutralButton("GitHub 릴리스") { _, _ ->
                openExternalUrl(release.releaseUrl)
            }
        } else {
            builder.setPositiveButton("GitHub 릴리스 열기") { _, _ ->
                openExternalUrl(release.releaseUrl)
            }
        }

        builder.setNegativeButton("나중에", null).show()
    }

    private fun proceedStartService() {
        if (prefs.bsgLinkState == "unlinked") {
            Toast.makeText(
                this,
                "타르코프(BSG) 계정이 미연동 상태입니다. 'BSG 설정'에서 연동 후 받으세요.",
                Toast.LENGTH_LONG
            ).show()
        }
        startServiceWithAction(DropsForegroundService.ACTION_START)
    }

    private fun missingPermissions(): List<RequiredPerm> {
        val list = mutableListOf<RequiredPerm>()
        if (!isNotificationGranted()) list.add(RequiredPerm.NOTIFICATIONS)
        if (!Settings.canDrawOverlays(this)) list.add(RequiredPerm.OVERLAY)
        if (!isBatteryIgnored()) list.add(RequiredPerm.BATTERY)
        return list
    }

    private fun isNotificationGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun isBatteryIgnored(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        return pm?.isIgnoringBatteryOptimizations(packageName) == true
    }

    private fun showAllPermissionsRationaleDialog(autoStartWhenDone: Boolean) {
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            if (autoStartWhenDone) proceedStartService()
            return
        }

        val body = buildString {
            append("백그라운드에서 끊김 없이 드롭스를 받으려면 아래 권한(${missing.size}개)이 필요합니다.\n\n")
            missing.forEachIndexed { i, perm ->
                if (i > 0) append("\n\n")
                append("• ").append(perm.title).append("\n")
                append(perm.shortReason)
            }
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("백그라운드 필수 권한 안내")
            .setMessage(body)
            .setPositiveButton("순서대로 허용하기") { _, _ ->
                guidedPermFlowActive = true
                autoStartAfterPerms = autoStartWhenDone
                continueGuidedPermissionFlow()
            }

        if (autoStartWhenDone) {
            builder.setNeutralButton("권한 없이 시작") { _, _ ->
                guidedPermFlowActive = false
                autoStartAfterPerms = false
                Toast.makeText(
                    this,
                    "필수 권한이 꺼져 있어 백그라운드 재생이 중단될 수 있습니다.",
                    Toast.LENGTH_LONG
                ).show()
                proceedStartService()
            }
            builder.setNegativeButton("취소", null)
        } else {
            builder.setNegativeButton("나중에", null)
        }

        builder.show()
    }

    private fun showSinglePermissionDialog(perm: RequiredPerm) {
        MaterialAlertDialogBuilder(this)
            .setTitle(perm.title)
            .setMessage("${perm.shortReason}\n\n[설정 방법]\n${perm.stepGuide}")
            .setPositiveButton("설정으로 이동") { _, _ ->
                guidedPermFlowActive = false
                autoStartAfterPerms = false
                requestPermissionAction(perm)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun continueGuidedPermissionFlow() {
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            val shouldStart = autoStartAfterPerms
            guidedPermFlowActive = false
            autoStartAfterPerms = false
            Toast.makeText(this, "모든 백그라운드 권한이 허용되었습니다.", Toast.LENGTH_SHORT).show()
            DropsStateRepository.log("필수 백그라운드 권한 3/3 허용 완료")
            if (shouldStart && TwitchConfig.isLoggedIn()) {
                proceedStartService()
            }
            return
        }

        val next = missing.first()
        if (next == RequiredPerm.NOTIFICATIONS && !notifSystemPromptTried) {
            requestPermissionAction(next)
        } else {
            // Brief 1-step guide right before opening Android Settings so user can also skip cleanly
            MaterialAlertDialogBuilder(this)
                .setTitle("${next.title} (${3 - missing.size + 1}/3)")
                .setMessage("${next.shortReason}\n\n[설정 방법]\n${next.stepGuide}")
                .setCancelable(false)
                .setPositiveButton("설정 열기") { _, _ ->
                    requestPermissionAction(next)
                }
                .setNegativeButton("건너뛰기") { _, _ ->
                    guidedPermFlowActive = false
                    autoStartAfterPerms = false
                }
                .show()
        }
    }

    private fun requestPermissionAction(perm: RequiredPerm) {
        lastRequestedPerm = perm
        when (perm) {
            RequiredPerm.NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    if (!notifSystemPromptTried) {
                        notifSystemPromptTried = true
                        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        openedNotifSettings = true
                        openAppNotificationSettings()
                    }
                } else {
                    openedNotifSettings = true
                    openAppNotificationSettings()
                }
            }
            RequiredPerm.OVERLAY -> openOverlayPermissionSettings()
            RequiredPerm.BATTERY -> openBatteryOptimizationSettings()
        }
    }

    private fun runBsgLinkCheck(manual: Boolean) {
        if (bsgCheckJob?.isActive == true) return
        binding.btnCheckBsgLink.isEnabled = false
        binding.progressBsgLink.visibility = View.VISIBLE
        binding.tvBsgLinkStatus.text = "확인 중..."
        binding.tvBsgLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
        if (manual) {
            DropsStateRepository.log("트위치-타르코프(BSG) 계정 연동 확인 중")
        }

        bsgCheckJob = lifecycleScope.launch {
            val rootView = findViewById<ViewGroup>(android.R.id.content)
            var tempWv: BackgroundWebView? = null
            try {
                tempWv = withContext(Dispatchers.Main) {
                    BackgroundWebView(this@MainActivity).apply {
                        setStealthImageBlocking(true)
                        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
                        isClickable = false
                        isFocusable = false
                        isFocusableInTouchMode = false
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val req = request ?: return true
                                val uri = req.url ?: return true
                                val scheme = uri.scheme?.lowercase() ?: ""
                                if (scheme == "about") return false
                                if (scheme != "http" && scheme != "https") return true
                                if (!req.isForMainFrame) return false
                                return !TwitchConfig.isTwitchHost(uri.toString())
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? =
                                ResourceBlocker.shouldBlock(request, allowPreviewImages = false)
                        }
                        // Add at index 0 BEHIND the opaque main UI so touches/scrolling are never blocked
                        rootView.addView(this, 0, FrameLayout.LayoutParams(1080, 1920))
                        loadUrl(TwitchConfig.TWITCH_CONNECTIONS_URL)
                    }
                }

                delay(3_000L)
                var result: JSONObject? = null
                repeat(5) { idx ->
                    val r = evalJson(tempWv, TwitchScripts.CHECK_BSG_CONNECTION_JS)
                    if (r != null) result = r
                    val done = r != null && (
                        r.optBoolean("loggedOut", false) ||
                            r.optBoolean("linked", false) ||
                            (r.optBoolean("pageLoaded", false) && idx >= 1)
                        )
                    if (done) return@repeat
                    withContext(Dispatchers.Main) {
                        tempWv.evaluateJavascript(TwitchScripts.scrollTwitchContainersJs(1400), null)
                    }
                    delay(1_400L)
                }

                val res = result
                when {
                    res == null -> {
                        DropsStateRepository.log("BSG 연동 확인 실패 (네트워크 지연)")
                    }
                    res.optBoolean("loggedOut", false) -> {
                        prefs.bsgLinkState = "unknown"
                        DropsStateRepository.log("트위치 로그인 세션 만료 · 재로그인 필요")
                    }
                    res.optBoolean("linked", false) -> {
                        val label = res.optString("matchedLabel", "Escape from Tarkov")
                        prefs.bsgLinkState = "linked"
                        prefs.bsgLinkedLabel = label
                        DropsStateRepository.log("BSG 계정 연동 확인됨 ($label)")
                    }
                    res.optBoolean("pageLoaded", false) -> {
                        prefs.bsgLinkState = "unlinked"
                        prefs.bsgLinkedLabel = ""
                        DropsStateRepository.log("BSG 계정 미연동 · 'BSG 설정'에서 트위치를 연결하세요")
                    }
                    else -> {
                        DropsStateRepository.log("BSG 연동 페이지 로딩 지연 · 다시 시도해 주세요")
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    tempWv?.let { wv ->
                        try {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            rootView.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                    }
                    binding.btnCheckBsgLink.isEnabled = true
                    binding.progressBsgLink.visibility = View.GONE
                    refreshBsgLinkUi()
                }
            }
        }
    }

    private suspend fun evalJson(webView: WebView, script: String): JSONObject? {
        val raw = withTimeoutOrNull(10_000L) {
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
            when (val decoded = JSONTokener(raw).nextValue()) {
                is JSONObject -> decoded
                is String -> JSONObject(decoded)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun runScheduleCheck() {
        if (scheduleCheckJob?.isActive == true) return
        binding.btnCheckSchedule.isEnabled = false
        binding.btnCheckSchedule.text = "확인 중"
        binding.progressScheduleCheck.visibility = View.VISIBLE
        binding.tvAutoWakeSchedule.text = "트위치 공식 캠페인 일정 자동 조회 중..."
        DropsStateRepository.log("트위치 드롭스 일정 자동 확인 중")

        scheduleCheckJob = lifecycleScope.launch {
            val targetGame = prefs.targetGame
            val targetMode = targetGame.jsMode
            val foundDates = mutableListOf<String>()
            val watchableDates = mutableListOf<String>()
            val campaignSummaries = linkedMapOf<String, String>()
            var participantRuleSummary: List<String> = emptyList()
            var totalSeenCampaigns = 0
            var loggedOut = false
            var gqlDiag = ""
            var gqlOk = false
            var pageScanComplete = false

            try {
                // Stage 1 (Instant, ~0.1~0.3s, zero WebView): Direct official Twitch GQL query
                val extraLogins = buildList {
                    addAll(prefs.preferredStreamersList())
                    val curCh = DropsStateRepository.state.value.currentChannel
                        .substringAfter("] ", "")
                        .trim()
                    if (curCh.isNotBlank() && !curCh.contains(" ")) add(curCh)
                }
                val gqlRes = TwitchGqlClient.fetchDropsCampaigns(targetGame, extraLogins = extraLogins)
                gqlDiag = gqlRes.diagnostic
                gqlOk = gqlRes.ok
                if (gqlRes.authExpired) {
                    loggedOut = true
                } else if (gqlRes.ok) {
                    totalSeenCampaigns = maxOf(gqlRes.totalCampaignsOnTwitch, gqlRes.liveChannelsChecked)
                    for (c in gqlRes.campaigns) {
                        val gTag = if (c.gameKey == "arena") "[아레나]" else "[본편]"
                        val statusTag = when {
                            c.status == "UPCOMING" -> " (예정)"
                            !c.hasWatchableDrops && c.watchableDropCount == null -> " (시청 조건 확인 중)"
                            !c.hasWatchableDrops -> " (구독/이벤트)"
                            else -> ""
                        }
                        val dropTag = c.watchableDropCount?.let { " · 시청 보상 ${it}개" }
                            ?: if (c.dropCount > 0) " · 보상 ${c.dropCount}개" else ""
                        val accessTag = when (c.channelAccess) {
                            ChannelAccess.RESTRICTED -> "\n   지정 캠페인 · 참여 안내에 명시된 채널 확인 중"
                            ChannelAccess.ALL -> "\n   전체 참여 가능 방송"
                            ChannelAccess.UNKNOWN -> "\n   참여 채널 미확인"
                        }
                        val rangeText = when {
                            c.startAtMs != null && c.endAtMs != null ->
                                "${CampaignScheduleParser.formatShortDateTime(c.startAtMs)} ~ ${CampaignScheduleParser.formatShortDateTime(c.endAtMs)}"
                            c.endAtMs != null ->
                                "${CampaignScheduleParser.formatShortDateTime(c.endAtMs)}까지"
                            else -> ""
                        }
                        val line = "$gTag ${c.name}$statusTag$dropTag" + (if (rangeText.isNotBlank()) "\n   $rangeText" else "") + accessTag
                        campaignSummaries[c.id] = line
                        if (c.endAtMs != null) {
                            val iso = java.time.Instant.ofEpochMilli(c.endAtMs).toString()
                            foundDates.add(iso)
                            if (c.hasWatchableDrops) watchableDates.add(iso)
                        }
                    }
                }

                // Stage 2: even a single direct campaign may omit a second campaign.
                if (!loggedOut) {
                    val rootView = findViewById<ViewGroup>(android.R.id.content)
                    var tempWv: BackgroundWebView? = null
                    try {
                        tempWv = withContext(Dispatchers.Main) {
                            BackgroundWebView(this@MainActivity).apply {
                                setStealthImageBlocking(false)
                                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
                                isClickable = false
                                isFocusable = false
                                isFocusableInTouchMode = false
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean {
                                        val req = request ?: return true
                                        val uri = req.url ?: return true
                                        val scheme = uri.scheme?.lowercase() ?: ""
                                        if (scheme == "about") return false
                                        if (scheme != "http" && scheme != "https") return true
                                        if (!req.isForMainFrame) return false
                                        return !TwitchConfig.isTwitchHost(uri.toString())
                                    }

                                    override fun onPageStarted(
                                        view: WebView?,
                                        url: String?,
                                        favicon: android.graphics.Bitmap?
                                    ) {
                                        super.onPageStarted(view, url, favicon)
                                        if (TwitchConfig.isTwitchHost(url)) {
                                            view?.evaluateJavascript(TwitchScripts.INSTALL_CAMPAIGN_GQL_TAP_JS, null)
                                        }
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view,url)
                                        if (TwitchConfig.isTwitchHost(url)) view?.evaluateJavascript(TwitchScripts.INSTALL_CAMPAIGN_GQL_TAP_JS,null)
                                    }
                                }
                                // Behind opaque NestedScrollView so touches/scrolling never freeze
                                rootView.addView(this, 0, FrameLayout.LayoutParams(1080, 1920))
                                loadUrl(TwitchConfig.TWITCH_CAMPAIGNS_URL)
                            }
                        }

                        fun absorbCampaignJson(r: JSONObject?) {
                            if (r == null) return
                            val tot = r.optInt("totalCampaigns", 0)
                            if (tot > totalSeenCampaigns) totalSeenCampaigns = tot
                            r.optJSONArray("gqlCampaigns")?.let { arr ->
                                for (i in 0 until arr.length()) {
                                    val obj = arr.optJSONObject(i) ?: continue
                                    val gTag = if (obj.optString("gameKey") == "arena") "[아레나]" else "[본편]"
                                    val name = obj.optString("name", "Drops").trim()
                                    val startIso = obj.optString("startAt", "")
                                    val endIso = obj.optString("endAt", "")
                                    val status = obj.optString("status", "")
                                    if (endIso.isNotBlank() && !foundDates.contains(endIso)) {
                                        foundDates.add(endIso)
                                    }
                                    val startMs = CampaignScheduleParser.parseIsoTimestampMs(startIso)
                                    val endMs = CampaignScheduleParser.parseIsoTimestampMs(endIso)
                                    val rangeText = when {
                                        startMs != null && endMs != null ->
                                            "${CampaignScheduleParser.formatShortDateTime(startMs)} ~ ${CampaignScheduleParser.formatShortDateTime(endMs)}"
                                        endMs != null ->
                                            "${CampaignScheduleParser.formatShortDateTime(endMs)}까지"
                                        else -> ""
                                    }
                                    val id = obj.optString("id", "")
                                    if (id.isBlank()) continue
                                    val c = TwitchGqlClient.parsePageCampaigns(org.json.JSONArray().put(obj), targetGame, System.currentTimeMillis()).firstOrNull()
                                    val statusTag = when {
                                        status.equals("UPCOMING", ignoreCase = true) -> " (예정)"
                                        c?.hasWatchableDrops == false && c.watchableDropCount == null -> " (시청 조건 확인 중)"
                                        c?.hasWatchableDrops == false -> " (구독/이벤트)"
                                        else -> ""
                                    }
                                    if (c?.hasWatchableDrops == true && endIso.isNotBlank() && endIso !in watchableDates) watchableDates.add(endIso)
                                    val accessTag = when (c?.channelAccess) {
                                        ChannelAccess.RESTRICTED -> "\n   지정 캠페인 · 참여 안내에 명시된 채널 확인 중"
                                        ChannelAccess.ALL -> "\n   전체 참여 가능 방송"
                                        else -> "\n   참여 채널 미확인"
                                    }
                                    val dropTag = c?.watchableDropCount?.let { " · 시청 보상 ${it}개" }.orEmpty()
                                    val line = "$gTag $name$statusTag$dropTag" + (if (rangeText.isNotBlank()) " · $rangeText" else "") + accessTag
                                    if (c?.channelAccess != null && c.channelAccess != ChannelAccess.UNKNOWN || id !in campaignSummaries) campaignSummaries[id] = line
                                }
                            }
                            val pageRules = CampaignRouting.parseRules(r.optJSONArray("participantRules"), targetGame)
                            participantRuleSummary = pageRules.map { rule ->
                                val tag = if (rule.gameKey == "arena") "[아레나]" else "[본편]"
                                "$tag " + if (rule.unrestricted) "전체 참여 방송" else "지정 참여 채널: ${rule.logins.joinToString(", ")}"
                            }
                            if (r.optBoolean("participantScopeUnresolved", false)) {
                                participantRuleSummary = participantRuleSummary + "일부 참여 방송인 확인 필요 · 일반 대상 추정하지 않음"
                            }
                            r.optJSONArray("endTimeTexts")?.let { arr ->
                                for (i in 0 until arr.length()) {
                                    val s = arr.optString(i).trim()
                                    if (s.isNotEmpty() && !foundDates.contains(s)) foundDates.add(s)
                                }
                            }
                        }

                        delay(2_800L)
                        val campJs = TwitchScripts.checkTarkovCampaignJs(targetMode, expandMatching = true)
                        var bottomChecks = 0
                        var lastPage: JSONObject? = null
                        for (step in 0 until 24) {
                            val r = evalJson(tempWv, campJs)
                            if (r?.optBoolean("loggedOut", false) == true) {
                                loggedOut = true
                                break
                            }
                            absorbCampaignJson(r)
                            lastPage=r ?: lastPage
                            if (r?.optBoolean("expandedJustNow", false) == true) {
                                delay(1_200L)
                                val rExp = evalJson(
                                    tempWv,
                                    TwitchScripts.checkTarkovCampaignJs(targetMode, expandMatching = false)
                                )
                                absorbCampaignJson(rExp)
                            }
                            // Do not stop on the first campaign; keep existing bounded scroll loop
                            // until the participant sections have been expanded and read.
                            // Continue through the bounded existing scroll passes; another campaign may follow.
                            val position = evalJson(tempWv, TwitchScripts.SCROLL_CAMPAIGN_PAGE_STEP_JS)
                            val settled = CampaignRouting.settledScanStep(position?.optInt("containers", -1) ?: -1,
                                position?.optBoolean("bottom", false) == true, r != null,
                                r?.optBoolean("expandedJustNow", true) != false, r?.optJSONArray("participantRules")?.length() ?: 0)
                            bottomChecks = if (settled) bottomChecks + 1 else 0
                            if (bottomChecks >= 2) break
                            delay(600L)
                        }
                        lastPage?.let { page ->
                            val rows=CampaignRouting.parseRules(page.optJSONArray("participantRules"),targetGame)
                            pageScanComplete=CampaignRouting.scanCanComplete(bottomChecks>=2,page.optString("url").startsWith(TwitchConfig.TWITCH_CAMPAIGNS_URL),
                                page.optBoolean("loggedOut"),page.optBoolean("participantScopeUnresolved")||page.optInt("targetCollapsedCount")>0,page.optBoolean("scanError"),rows.size,page.optInt("domNonWatchCount"))
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        DropsStateRepository.log("참여 채널 상세 조회 실패 · 확인된 일정 유지")
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            tempWv?.let { wv ->
                                try {
                                    wv.stopLoading()
                                    wv.loadUrl("about:blank")
                                    rootView.removeView(wv)
                                    wv.destroy()
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    binding.btnCheckSchedule.isEnabled = true
                    binding.btnCheckSchedule.text = "일정 확인"
                    binding.progressScheduleCheck.visibility = View.GONE
                }
            }

            if (isFinishing || isDestroyed) return@launch

            if (loggedOut) {
                prefs.hasTwitchSession = false
                DropsStateRepository.log("일정 확인 실패 · 트위치 재로그인 필요")
                Toast.makeText(this@MainActivity, "트위치 재로그인이 필요합니다.", Toast.LENGTH_SHORT).show()
                refreshAutoWakeUi()
                return@launch
            }

            // Always ensure :01/:31 auto-wake is freshly aligned right after schedule check
            val wakeMs = if (prefs.autoWakeEnabled) {
                AutoWakeScheduler.scheduleSmartNextWake(this@MainActivity)
            } else {
                0L
            }
            val wakeStr = if (wakeMs > 0L) CampaignScheduleParser.formatShortDateTime(wakeMs) else "꺼짐"

            val earliestEnd = CampaignScheduleParser.findEarliestFutureEndMs(
                if (watchableDates.isNotEmpty()) watchableDates else foundDates
            )
            if (earliestEnd != null || campaignSummaries.isNotEmpty() || participantRuleSummary.isNotEmpty()) {
                if (earliestEnd != null && pageScanComplete) {
                    prefs.knownCampaignEndMs = earliestEnd
                }
                val endStr = if (earliestEnd != null) {
                    CampaignScheduleParser.formatShortDateTime(earliestEnd)
                } else {
                    "확인됨"
                }
                DropsStateRepository.log("일정 자동 확인 완료: ${endStr}까지 (다음 자동 기상: $wakeStr)")
                if (DropsStateRepository.state.value.isRunning) {
                    sendServiceAction(DropsForegroundService.ACTION_REFRESH_NOTIFICATION)
                }
                refreshAutoWakeUi()

                val msg = buildString {
                    if(!pageScanComplete) append("캠페인 목록 일부만 확인됨 · 전체/지정 방송 및 종료 시각 미확인\n")
                    if (earliestEnd != null) {
                        append("가장 가까운 종료 시각: $endStr\n")
                    }
                    append("다음 자동 기상 예약: $wakeStr (매시 :02 / :32)\n")
                    val lines = if (campaignSummaries.isNotEmpty()) campaignSummaries.values.toList() else foundDates
                    if (lines.isNotEmpty()) {
                        append("\n감지된 트위치 공식 일정:\n")
                        for (line in lines) {
                            append("• ").append(line).append("\n")
                        }
                    }
                    if (participantRuleSummary.isNotEmpty()) {
                        append("\n현재 페이지의 참여 조건:\n")
                        participantRuleSummary.forEach { append("• ").append(it).append("\n") }
                    }
                }.trim()
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(if(pageScanComplete) "드롭스 일정 확인 완료" else "드롭스 일정 일부 확인")
                    .setMessage(msg)
                    .setPositiveButton("확인", null)
                    .show()
            } else {
                val diagTag = if (gqlDiag.isNotBlank()) " [$gqlDiag]" else ""
                val info = if (totalSeenCampaigns > 0 || gqlOk) {
                    "현재 진행 중인 [${prefs.targetGame.shortBadge}] 드롭스 없음 · 다음 자동 기상 $wakeStr"
                } else {
                    "트위치 응답 지연$diagTag · 다음 자동 기상($wakeStr)에 다시 확인합니다"
                }
                DropsStateRepository.log("일정 확인: $info")
                Toast.makeText(this@MainActivity, info, Toast.LENGTH_LONG).show()
                refreshAutoWakeUi()
            }
        }
    }

    private fun refreshAutoWakeUi() {
        val summary = AutoWakeScheduler.formatScheduleSummary(prefs)
        val endMs = prefs.knownCampaignEndMs
        val endInfo = if (endMs > System.currentTimeMillis()) {
            " · 현재 캠페인 종료 ${CampaignScheduleParser.formatShortDateTime(endMs)}"
        } else {
            ""
        }
        binding.tvAutoWakeSchedule.text = "$summary$endInfo"
    }

    private fun refreshBsgLinkUi() {
        if (!TwitchConfig.isLoggedIn()) {
            binding.tvBsgLinkStatus.text = "트위치 로그인 후 확인 가능"
            binding.tvBsgLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            return
        }
        when (prefs.bsgLinkState) {
            "linked" -> {
                val label = prefs.bsgLinkedLabel.ifBlank { "Escape from Tarkov" }
                binding.tvBsgLinkStatus.text = "연동됨 ($label)"
                binding.tvBsgLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            }
            "unlinked" -> {
                binding.tvBsgLinkStatus.text = "미연동 · BSG 설정에서 연결 필요"
                binding.tvBsgLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.status_err))
            }
            else -> {
                binding.tvBsgLinkStatus.text = "미확인 ('연동 확인' 클릭)"
                binding.tvBsgLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            }
        }
    }

    private fun ensureLoggedIn(): Boolean {
        if (!TwitchConfig.isLoggedIn()) {
            Toast.makeText(this, "먼저 트위치에 로그인해 주세요.", Toast.LENGTH_SHORT).show()
            startActivity(Intent(this, LoginActivity::class.java))
            return false
        }
        return true
    }

    private fun startServiceWithAction(action: String) {
        val intent = Intent(this, DropsForegroundService::class.java).apply {
            this.action = action
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, DropsForegroundService::class.java).apply {
            this.action = action
        }
        startService(intent)
    }

    private fun observeDropsState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DropsStateRepository.state.collect { status ->
                    renderStatus(status)
                }
            }
        }
    }

    private fun renderStatus(status: DropsStatus) {
        when (status.mode) {
            ServiceMode.WATCHING -> {
                binding.tvServiceBadge.text = "시청 중"
                binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_running)
                binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok))

                binding.btnToggleService.text = "자동 실행 중지"
                binding.btnToggleService.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_err))
                binding.btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
            ServiceMode.CHECKING -> {
                binding.tvServiceBadge.text = "확인 중"
                binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_waiting)
                binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))

                binding.btnToggleService.text = "자동 실행 중지"
                binding.btnToggleService.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_err))
                binding.btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
            ServiceMode.WAITING_FOR_DROPS -> {
                if (status.allDropsCompleted) {
                    binding.tvServiceBadge.text = "달성 완료"
                    binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_running)
                    binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
                } else {
                    binding.tvServiceBadge.text = "대기 중"
                    binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_waiting)
                    binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
                }

                binding.btnToggleService.text = "자동 실행 중지"
                binding.btnToggleService.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_err))
                binding.btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
            ServiceMode.IDLE -> {
                binding.tvServiceBadge.text = "중지됨"
                binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_idle)
                binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))

                binding.btnToggleService.text = "자동 실행 시작"
                binding.btnToggleService.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_gold))
                binding.btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.bg_root))
            }
        }

        binding.btnSwitchChannelNow.isEnabled = status.mode == ServiceMode.WATCHING
        binding.btnSwitchChannelNow.alpha = if (status.mode == ServiceMode.WATCHING) 1.0f else 0.45f

        binding.tvCurrentChannel.text = status.currentChannel
        binding.tvReadyCount.text = when {
            status.totalDropCount > 0 -> "${status.completedDropCount} / ${status.totalDropCount}개"
            status.readyToClaimCount > 0 -> "${status.readyToClaimCount}개"
            else -> "0개"
        }
        binding.tvReadyCount.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    status.allDropsCompleted -> R.color.status_ok
                    status.completedDropCount > 0 || status.readyToClaimCount > 0 -> R.color.accent_gold
                    else -> R.color.text_muted
                }
            )
        )
        val claimedShown = status.claimedDropNames.size
        if (status.readyToClaimCount > 0 && claimedShown > 0) {
            binding.tvReadySubBadge.visibility = View.VISIBLE
            binding.tvReadySubBadge.text = "달성 ${status.readyToClaimCount} · 수령 $claimedShown"
        } else if (status.readyToClaimCount > 0) {
            binding.tvReadySubBadge.visibility = View.VISIBLE
            binding.tvReadySubBadge.text = "수령 대기 ${status.readyToClaimCount}개"
        } else if (status.allDropsCompleted && status.totalDropCount > 0) {
            binding.tvReadySubBadge.visibility = View.VISIBLE
            binding.tvReadySubBadge.text = "전체 달성 · 시청 중단"
        } else if (claimedShown > 0) {
            binding.tvReadySubBadge.visibility = View.VISIBLE
            binding.tvReadySubBadge.text = "수령 완료 ${claimedShown}개"
        } else {
            binding.tvReadySubBadge.visibility = View.GONE
        }

        val isBusyStatus = status.manualBusy ||
            status.mode == ServiceMode.CHECKING ||
            status.playerState.contains("탐색 중") ||
            status.playerState.contains("연결 중") ||
            status.playerState.contains("확인 중")
        binding.progressStatusBusy.visibility = if (isBusyStatus) View.VISIBLE else View.GONE

        binding.tvDropProgress.text = status.dropProgressText
        binding.tvPlayerState.text = status.playerState
        binding.tvPerfStats.text = status.perfStatsText

        binding.tvClaimModeHint.text = when {
            status.allDropsCompleted && status.readyToClaimCount > 0 ->
                "전체 달성 완료 · 시청 중단 · ${status.readyToClaimCount}개 수령 대기"
            status.allDropsCompleted ->
                "전체 달성 완료 · 시청 중단 · 새 드롭스 자동 체크 중"
            status.readyToClaimCount > 0 ->
                "수령 대기 ${status.readyToClaimCount}개 · 트위치에서 바로 수령하세요"
            status.totalDropCount > 0 ->
                "${status.totalDropCount}개 중 ${status.completedDropCount}개 달성 · 남은 ${status.remainingDropCount}개 진행 중"
            else ->
                "100% 달성 시 알림 · 전체 달성 시 자동 시청 중단"
        }
        val listTotal = status.readyDropNames.size + status.inProgressDropNames.size + status.claimedDropNames.size
        binding.btnSelectClaim.text = when {
            status.totalDropCount > 0 -> "달성 목록 (${status.completedDropCount}/${status.totalDropCount})"
            listTotal > 0 -> "달성 목록 ($listTotal)"
            else -> "달성 목록"
        }

        binding.tvLogHeader.text = "실행 로그 (${status.logs.size}건)"
        if (logsExpanded) {
            renderLogText(status.logs)
        }
        refreshAutoWakeUi()

        if (status.needsLogin) {
            refreshLoginStatusUi()
            refreshBsgLinkUi()
        }
    }

    private fun openReadyDropsDialog() {
        val status = DropsStateRepository.state.value
        val ready = status.readyDropNames
        val inProgress = status.inProgressDropNames
        val claimed = status.claimedDropNames

        if (ready.isEmpty() && inProgress.isEmpty() && claimed.isEmpty()) {
            if (status.isRunning) {
                sendServiceAction(DropsForegroundService.ACTION_CHECK_INVENTORY)
                Toast.makeText(this, "인벤토리 목록을 새로 불러오는 중입니다.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "조회된 드롭스 목록이 없습니다. 자동 실행 후 확인해 주세요.", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val summaryTitle = if (status.totalDropCount > 0) {
            "드롭스 목록 (${status.completedDropCount}/${status.totalDropCount} 달성)"
        } else {
            "드롭스 목록"
        }

        val body = buildString {
            append("[달성 완료 · 수령 대기 (${ready.size}개)]\n")
            if (ready.isEmpty()) {
                append("  • 없음\n")
            } else {
                for (item in ready) {
                    append("  ★ ").append(item).append("\n")
                }
            }

            append("\n[받을 수 있는 드롭스 · 진행 중 (${inProgress.size}개)]\n")
            if (inProgress.isEmpty()) {
                append(if (status.allDropsCompleted) "  • 모두 달성 완료!\n" else "  • 없음\n")
            } else {
                for (item in inProgress) {
                    append("  • ").append(item).append("\n")
                }
            }

            append("\n[수령 완료 (${claimed.size}개)]\n")
            if (claimed.isEmpty()) {
                append("  • 없음")
            } else {
                for ((idx, item) in claimed.withIndex()) {
                    if (idx > 0) append("\n")
                    append("  ✓ ").append(item)
                }
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(summaryTitle)
            .setMessage(body)
            .setPositiveButton("트위치에서 바로 받기") { _, _ ->
                openInventoryCustomTab()
            }
            .setNeutralButton("새로고침") { _, _ ->
                if (status.isRunning) {
                    sendServiceAction(DropsForegroundService.ACTION_CHECK_INVENTORY)
                    Toast.makeText(this, "인벤토리를 새로 확인합니다.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun openInventoryCustomTab() {
        openTwitchCustomTab(TwitchConfig.TWITCH_INVENTORY_URL, trackInventoryReturn = true)
    }

    private fun openTwitchCustomTab(url: String, trackInventoryReturn: Boolean) {
        if (trackInventoryReturn) openedInventoryTab = true
        val uri = Uri.parse(url)
        try {
            val sheetHeight = (resources.displayMetrics.heightPixels * 0.84f).toInt()
            val toolbarColor = ContextCompat.getColor(this, R.color.bg_card)
            val darkColors = CustomTabColorSchemeParams.Builder()
                .setToolbarColor(toolbarColor)
                .setNavigationBarColor(toolbarColor)
                .build()
            val customTabsIntent = CustomTabsIntent.Builder()
                .setColorScheme(CustomTabsIntent.COLOR_SCHEME_DARK)
                .setDefaultColorSchemeParams(darkColors)
                .setShowTitle(true)
                .setInitialActivityHeightPx(sheetHeight)
                .build()
            customTabsIntent.launchUrl(this, uri)
        } catch (_: Exception) {
            openExternalUrl(url)
        }
    }

    private fun renderLogText(logs: List<String>) {
        binding.tvLogs.text = if (logs.isEmpty()) {
            "기록된 로그가 없습니다."
        } else {
            logs.asReversed().joinToString("\n")
        }
    }

    private fun refreshLoginStatusUi() {
        val loggedIn = TwitchConfig.isLoggedIn()
        prefs.hasTwitchSession = loggedIn
        if (loggedIn) {
            val user = TwitchConfig.loggedInUsername()
            binding.tvLoginStatus.text = if (user != null) "로그인됨 ($user)" else "로그인됨"
            binding.tvLoginStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            binding.btnTwitchLogin.text = "재로그인"
        } else {
            binding.tvLoginStatus.text = "로그인 필요"
            binding.tvLoginStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            binding.btnTwitchLogin.text = "로그인"
        }
    }

    private fun refreshPermissionsUi() {
        val notifOk = isNotificationGranted()
        val overlayOk = Settings.canDrawOverlays(this)
        val batteryOk = isBatteryIgnored()

        val grantedCount = listOf(notifOk, overlayOk, batteryOk).count { it }
        val missingCount = 3 - grantedCount

        binding.tvPermHeader.text = "백그라운드 필수 권한 ($grantedCount/3)"
        if (missingCount == 0) {
            binding.tvPermSummaryBadge.text = "모두 완료"
            binding.tvPermSummaryBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            binding.tvPermDesc.visibility = View.GONE
            binding.btnGrantAllPerms.visibility = View.GONE
        } else {
            binding.tvPermSummaryBadge.text = "${missingCount}개 미허용"
            binding.tvPermSummaryBadge.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            binding.tvPermDesc.visibility = View.VISIBLE
            binding.btnGrantAllPerms.visibility = View.VISIBLE
            binding.btnGrantAllPerms.text = "남은 필수 권한 순서대로 허용 (${missingCount}개)"
        }

        binding.btnPermNotif.isEnabled = !notifOk
        binding.btnPermNotif.text = if (notifOk) "허용됨" else "허용"

        binding.btnPermOverlay.isEnabled = !overlayOk
        binding.btnPermOverlay.text = if (overlayOk) "허용됨" else "설정"

        binding.btnPermBattery.isEnabled = !batteryOk
        binding.btnPermBattery.text = if (batteryOk) "허용됨" else "설정"
    }

    private fun openAppNotificationSettings() {
        try {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun openOverlayPermissionSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {
                Toast.makeText(this, "설정 화면을 열 수 없습니다.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    companion object {
        const val EXTRA_OPEN_INVENTORY_POPUP = "open_inventory_popup"
    }
}
