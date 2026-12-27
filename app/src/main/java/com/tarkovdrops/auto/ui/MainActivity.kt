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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tarkovdrops.auto.R
import com.tarkovdrops.auto.data.AppPrefs
import com.tarkovdrops.auto.data.DropsStateRepository
import com.tarkovdrops.auto.data.DropsStatus
import com.tarkovdrops.auto.data.ReleaseInfo
import com.tarkovdrops.auto.data.ServiceMode
import com.tarkovdrops.auto.data.TargetGame
import com.tarkovdrops.auto.data.UpdateCheckResult
import com.tarkovdrops.auto.data.UpdateChecker
import com.tarkovdrops.auto.databinding.ActivityMainBinding
import com.tarkovdrops.auto.service.DropsForegroundService
import com.tarkovdrops.auto.webview.BackgroundWebView
import com.tarkovdrops.auto.webview.ResourceBlocker
import com.tarkovdrops.auto.webview.TwitchConfig
import com.tarkovdrops.auto.webview.TwitchScripts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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
    private var updateCheckJob: Job? = null

    private var guidedPermFlowActive = false
    private var autoStartAfterPerms = false
    private var lastRequestedPerm: RequiredPerm? = null

    private var notifSystemPromptTried = false
    private var openedNotifSettings = false
    private var logsExpanded = false
    private var inventoryPopupDialog: BottomSheetDialog? = null
    private var inventoryPopupWebView: WebView? = null

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshPermissionsUi()
            lastRequestedPerm = null
            if (!granted && notifSystemPromptTried) {
                openedNotifSettings = true
                openAppNotificationSettings()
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
        observeDropsState()
        binding.tvAppVersion.text = "버전 v${currentAppVersion()}"
        checkForUpdates(manual = false)

        if (intent?.getBooleanExtra(EXTRA_OPEN_INVENTORY_POPUP, false) == true) {
            intent.removeExtra(EXTRA_OPEN_INVENTORY_POPUP)
            binding.root.post { showInventoryMiniPopup() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_INVENTORY_POPUP, false)) {
            intent.removeExtra(EXTRA_OPEN_INVENTORY_POPUP)
            showInventoryMiniPopup()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshLoginStatusUi()
        refreshBsgLinkUi()
        refreshPermissionsUi()

        if (guidedPermFlowActive) {
            if (openedNotifSettings) {
                openedNotifSettings = false
                lastRequestedPerm = null
                continueGuidedPermissionFlow()
                return
            }
            val prev = lastRequestedPerm
            if (prev != null && prev != RequiredPerm.NOTIFICATIONS) {
                lastRequestedPerm = null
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
        updateCheckJob?.cancel()
        dismissInventoryMiniPopup()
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
            sendServiceAction(DropsForegroundService.ACTION_CHECK_INVENTORY)
        }

        binding.btnSwitchChannelNow.setOnClickListener {
            if (DropsStateRepository.state.value.mode != ServiceMode.WATCHING) {
                Toast.makeText(this, "시청 중일 때만 전환할 수 있습니다.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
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
            showInventoryMiniPopup()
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
            prefs.lastAutoUpdateCheckMs = System.currentTimeMillis()
        }
        val currentVer = currentAppVersion()
        if (manual) {
            binding.btnCheckUpdate.isEnabled = false
            binding.tvUpdateStatus.text = "확인 중..."
            binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
        }

        updateCheckJob = lifecycleScope.launch {
            val result = UpdateChecker.checkLatestRelease(currentVer)
            binding.btnCheckUpdate.isEnabled = true

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    val rel = result.release
                    binding.tvUpdateStatus.text = "새 버전 ${rel.tagName}"
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_gold))
                    DropsStateRepository.log("새 버전 발견: ${rel.tagName} (현재 v$currentVer)")
                    showUpdateAvailableDialog(rel, currentVer)
                }
                is UpdateCheckResult.UpToDate -> {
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
        if (next == RequiredPerm.NOTIFICATIONS) {
            requestPermissionAction(next)
        } else {
            // Brief 1-step guide right before opening Android Settings so user knows what to toggle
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
                        alpha = 0f
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? =
                                ResourceBlocker.shouldBlock(request, allowPreviewImages = false)
                        }
                        rootView.addView(this, FrameLayout.LayoutParams(1080, 1920))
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
                withContext(Dispatchers.Main) {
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
                    refreshBsgLinkUi()
                }
            }
        }
    }

    private suspend fun evalJson(webView: WebView, script: String): JSONObject? =
        withContext(Dispatchers.Main) {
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
                when (val decoded = JSONTokener(raw).nextValue()) {
                    is JSONObject -> decoded
                    is String -> JSONObject(decoded)
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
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
                binding.tvServiceBadge.text = "대기 중"
                binding.tvServiceBadge.setBackgroundResource(R.drawable.bg_badge_waiting)
                binding.tvServiceBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))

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
        binding.tvReadyCount.text = "${status.readyToClaimCount}개"
        binding.tvReadyCount.setTextColor(
            ContextCompat.getColor(
                this,
                if (status.readyToClaimCount > 0) R.color.accent_gold else R.color.text_muted
            )
        )
        binding.tvDropProgress.text = status.dropProgressText
        binding.tvPlayerState.text = status.playerState
        binding.tvPerfStats.text = status.perfStatsText

        binding.tvClaimModeHint.text = if (status.readyToClaimCount > 0) {
            "달성 ${status.readyToClaimCount}개 대기 중 · 트위치에서 바로 수령하세요"
        } else {
            "100% 달성 시 알림 · 트위치에서 바로 수령"
        }
        binding.btnSelectClaim.text = if (status.readyToClaimCount > 0) {
            "달성 목록 (${status.readyToClaimCount})"
        } else {
            "달성 목록"
        }

        binding.tvLogHeader.text = "실행 로그 (${status.logs.size}건)"
        if (logsExpanded) {
            renderLogText(status.logs)
        }

        if (status.needsLogin) {
            refreshLoginStatusUi()
            refreshBsgLinkUi()
        }
    }

    private fun openReadyDropsDialog() {
        val status = DropsStateRepository.state.value
        val items = status.readyDropNames
        if (items.isEmpty()) {
            if (status.isRunning) {
                sendServiceAction(DropsForegroundService.ACTION_CHECK_INVENTORY)
                Toast.makeText(this, "달성된 드롭스가 없어 인벤토리를 새로 확인합니다.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "현재 수령 가능한 달성 드롭스가 없습니다.", Toast.LENGTH_SHORT).show()
            }
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("달성 완료 드롭스 (${items.size}개)")
            .setItems(items.toTypedArray(), null)
            .setPositiveButton("트위치에서 바로 받기") { _, _ ->
                showInventoryMiniPopup()
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showInventoryMiniPopup() {
        if (!ensureLoggedIn()) return
        dismissInventoryMiniPopup()

        val density = resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val sheetHeight = (resources.displayMetrics.heightPixels * 0.82f).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_card))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                sheetHeight
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(8))
        }

        val titleTv = TextView(this).apply {
            text = "트위치 드롭스 인벤토리"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_gold))
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
        }

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val scheme = request?.url?.scheme?.lowercase() ?: ""
                return scheme != "http" && scheme != "https"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
            }
        }

        val btnRefresh = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "새로고침"
            textSize = 11f
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { webView.reload() }
        }

        val btnBrowser = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "브라우저"
            textSize = 11f
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_gold))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                dismissInventoryMiniPopup()
                openExternalUrl(TwitchConfig.TWITCH_INVENTORY_URL)
            }
        }

        val btnClose = MaterialButton(this).apply {
            text = "닫기"
            textSize = 11f
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), 0, dp(10), 0)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.bg_root))
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.accent_gold))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
            setOnClickListener { dismissInventoryMiniPopup() }
        }

        header.addView(titleTv)
        header.addView(btnRefresh)
        header.addView(btnBrowser)
        header.addView(btnClose)

        root.addView(header)
        root.addView(progressBar)
        root.addView(webView)

        val dialog = BottomSheetDialog(this)
        dialog.setContentView(root)
        dialog.behavior.apply {
            peekHeight = sheetHeight
            state = BottomSheetBehavior.STATE_EXPANDED
            isDraggable = false
        }
        dialog.setOnDismissListener {
            cleanupPopupWebView()
            if (DropsStateRepository.state.value.isRunning) {
                sendServiceAction(DropsForegroundService.ACTION_CHECK_INVENTORY)
            }
        }

        inventoryPopupDialog = dialog
        inventoryPopupWebView = webView
        webView.loadUrl(TwitchConfig.TWITCH_INVENTORY_URL)
        dialog.show()
    }

    private fun dismissInventoryMiniPopup() {
        try {
            inventoryPopupDialog?.dismiss()
        } catch (_: Exception) {
        }
        inventoryPopupDialog = null
        cleanupPopupWebView()
    }

    private fun cleanupPopupWebView() {
        inventoryPopupWebView?.let { wv ->
            try {
                CookieManager.getInstance().flush()
                wv.stopLoading()
                wv.loadUrl("about:blank")
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            } catch (_: Exception) {
            }
        }
        inventoryPopupWebView = null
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
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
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
