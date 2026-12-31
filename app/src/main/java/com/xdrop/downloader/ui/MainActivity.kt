package com.xdrop.downloader.ui

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Rational
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.xdrop.downloader.R
import com.xdrop.downloader.core.ClipboardHelper
import com.xdrop.downloader.core.DownloadEngine
import com.xdrop.downloader.core.LinkParser
import com.xdrop.downloader.core.XAuthManager
import com.xdrop.downloader.data.DownloadStatus
import com.xdrop.downloader.data.EngineSnapshot
import com.xdrop.downloader.data.LinkType
import com.xdrop.downloader.data.MediaKind
import com.xdrop.downloader.databinding.ActivityMainBinding
import com.xdrop.downloader.databinding.DialogSettingsBinding
import com.xdrop.downloader.service.FloatingPipService
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var engine: DownloadEngine
    private lateinit var taskAdapter: TaskAdapter
    private lateinit var historyAdapter: HistoryAdapter

    private var showingHistory = false
    private var latestSnapshot = EngineSnapshot()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    private val storagePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "저장을 위해 저장소 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            FloatingPipService.start(this, expand = true)
            Toast.makeText(this, "플로팅 입력창이 열렸습니다!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "권한이 허용되지 않았습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private val xLoginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK || XAuthManager.refreshState()) {
            if (latestSnapshot.failedCount > 0) {
                Toast.makeText(
                    this,
                    "X 연동 완료! 실패한 항목을 자동으로 다시 받습니다.",
                    Toast.LENGTH_SHORT
                ).show()
                engine.retryFailed()
            }
        }
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PIP_PASTE_DL -> downloadFromClipboard()
                ACTION_PIP_STOP -> engine.cancelAll()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        engine = DownloadEngine.get(this)

        setupRecycler()
        setupControls()
        requestInitialPermissions()
        registerPipReceiver()
        observeState()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(pipActionReceiver) }
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            latestSnapshot.isRunning &&
            engine.settingsStore.settings.value.autoPipOnDownload &&
            !isInPictureInPictureMode
        ) {
            enterNativePip()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        b.headerBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        b.normalContent.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        b.nativePipContainer.visibility = if (isInPictureInPictureMode) View.VISIBLE else View.GONE
        val pad = if (isInPictureInPictureMode) 0 else (16 * resources.displayMetrics.density).toInt()
        val topPad = if (isInPictureInPictureMode) 0 else (12 * resources.displayMetrics.density).toInt()
        (b.headerBar.parent as? View)?.setPadding(pad, topPad, pad, 0)
        if (isInPictureInPictureMode) {
            renderNativePip(latestSnapshot)
        }
    }

    private fun setupRecycler() {
        taskAdapter = TaskAdapter { task ->
            if (!task.savedUri.isNullOrBlank()) {
                openSavedMedia(task.savedUri, task.media.mimeType)
            } else if (task.status == DownloadStatus.FAILED && task.needsLogin) {
                xLoginLauncher.launch(Intent(this, XLoginActivity::class.java))
            } else if (task.status == DownloadStatus.FAILED) {
                Toast.makeText(this, task.errorMessage ?: "다운로드 실패", Toast.LENGTH_LONG).show()
            }
        }
        historyAdapter = HistoryAdapter { entry ->
            val mime = when {
                entry.fileName.endsWith(".gif", ignoreCase = true) -> "image/gif"
                entry.kind == MediaKind.IMAGE -> "image/*"
                else -> "video/*"
            }
            openSavedMedia(entry.savedUri, mime)
        }
        b.recyclerView.layoutManager = LinearLayoutManager(this)
        b.recyclerView.adapter = taskAdapter
        b.recyclerView.itemAnimator = null
    }

    private fun setupControls() {
        b.etLinks.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateDetectedSummary(s?.toString().orEmpty())
            }
        })

        b.btnPaste.setOnClickListener {
            val clip = readClipboard()
            if (clip.isBlank()) {
                Toast.makeText(this, "클립보드가 비어 있습니다.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ClipboardHelper.insertWithNewline(b.etLinks, clip)
        }

        b.btnClear.setOnClickListener {
            b.etLinks.setText("")
        }

        b.btnDownload.setOnClickListener {
            val raw = b.etLinks.text?.toString().orEmpty()
            if (raw.isBlank()) {
                val clip = readClipboard()
                if (clip.isNotBlank() && LinkParser.extractLinks(clip).isNotEmpty()) {
                    b.etLinks.setText(clip)
                    enqueueAndNotify(clip)
                    return@setOnClickListener
                }
                Toast.makeText(this, "X 링크나 @유저명을 붙여넣어 주세요.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            enqueueAndNotify(raw)
        }

        // Primary PiP button -> OS-native resizable & edge-stashable PiP (matches KSP style)
        b.btnOpenPip.setOnClickListener {
            enterNativePip()
        }

        // Secondary floating input button -> sleek resizable & edge-stashable overlay with EditText
        b.btnFloatInput.setOnClickListener {
            launchFloatingInputWindow()
        }

        b.btnSettings.setOnClickListener {
            showSettingsSheet()
        }

        b.btnStopAll.setOnClickListener {
            engine.cancelAll()
        }

        b.tabQueue.setOnClickListener { switchTab(showHistory = false) }
        b.tabHistory.setOnClickListener { switchTab(showHistory = true) }

        b.btnRetryFailed.setOnClickListener {
            engine.retryFailed()
        }

        b.btnListClear.setOnClickListener {
            if (showingHistory) {
                engine.settingsStore.clearHistory()
            } else {
                engine.clearFinished()
            }
        }

        b.chipImages.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(includeImages = checked) }
        }
        b.chipVideos.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(includeVideos = checked) }
        }
        b.chipGifs.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(includeGifs = checked) }
        }
        b.chipFolder.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(groupByUserFolder = checked) }
        }
    }

    private fun enqueueAndNotify(raw: String) {
        val parsed = engine.enqueueFromText(raw)
        if (parsed.isEmpty()) {
            Toast.makeText(this, "유효한 X 링크를 찾지 못했습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        b.etLinks.setText("")
        switchTab(showHistory = false)
        val userCount = parsed.count { it.type == LinkType.USER_MEDIA }
        val msg = if (userCount > 0) {
            "${parsed.size}개 링크 스캔 및 최고화질 다운로드 시작!"
        } else {
            "${parsed.size}개 링크 최고화질 다운로드 시작!"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun downloadFromClipboard() {
        val clip = readClipboard()
        if (clip.isBlank()) {
            Toast.makeText(this, "클립보드가 비어 있습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val parsed = engine.enqueueFromText(clip)
        if (parsed.isEmpty()) {
            Toast.makeText(this, "클립보드에서 X 링크를 찾지 못했습니다.", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "${parsed.size}개 링크 다운로드 시작!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateDetectedSummary(text: String) {
        val links = LinkParser.extractLinks(text)
        if (links.isEmpty()) {
            b.tvDetectedSummary.text = "게시물 · 유저(@handle) · 이미지 · 동영상 · GIF · t.co 지원"
            b.tvDetectedSummary.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            return
        }
        val counts = links.groupingBy { it.type }.eachCount()
        val parts = buildList {
            counts[LinkType.POST]?.let { add("게시물 $it") }
            counts[LinkType.USER_MEDIA]?.let { add("유저 전체 $it") }
            counts[LinkType.DIRECT_IMAGE]?.let { add("이미지 $it") }
            counts[LinkType.DIRECT_VIDEO]?.let { add("동영상 $it") }
            counts[LinkType.DIRECT_GIF]?.let { add("GIF $it") }
            counts[LinkType.SHORT_LINK]?.let { add("단축 링크 $it") }
        }
        b.tvDetectedSummary.text = "감지됨 ${links.size}개 · ${parts.joinToString(" · ")}"
        b.tvDetectedSummary.setTextColor(ContextCompat.getColor(this, R.color.accent_blue))
    }

    private fun observeState() {
        lifecycleScope.launch {
            engine.settingsStore.settings.collectLatest { s ->
                if (b.chipImages.isChecked != s.includeImages) b.chipImages.isChecked = s.includeImages
                if (b.chipVideos.isChecked != s.includeVideos) b.chipVideos.isChecked = s.includeVideos
                if (b.chipGifs.isChecked != s.includeGifs) b.chipGifs.isChecked = s.includeGifs
                if (b.chipFolder.isChecked != s.groupByUserFolder) b.chipFolder.isChecked = s.groupByUserFolder
                syncNativePipParams(latestSnapshot)
            }
        }

        lifecycleScope.launch {
            FloatingPipService.isRunningFlow.collectLatest { active ->
                b.btnFloatInput.alpha = if (active) 1f else 0.85f
            }
        }

        lifecycleScope.launch {
            engine.snapshot.collectLatest { snap ->
                latestSnapshot = snap
                renderSnapshot(snap)
                syncNativePipParams(snap)
            }
        }
    }

    private fun renderSnapshot(snap: EngineSnapshot) {
        b.activeBanner.visibility = if (snap.isRunning) View.VISIBLE else View.GONE
        if (snap.isRunning) {
            val total = snap.totalFound
            val done = snap.completedCount + snap.skippedCount + snap.failedCount
            b.tvBannerTitle.text = snap.statusText.ifBlank { "다운로드 중..." }
            b.tvBannerSub.text = buildString {
                if (snap.activeDetail.isNotBlank()) {
                    append(snap.activeDetail)
                    append(" · ")
                }
                append("완료 ${snap.completedCount}")
                if (snap.skippedCount > 0) append(" · 중복 ${snap.skippedCount}")
                if (snap.failedCount > 0) append(" · 실패 ${snap.failedCount}")
            }
            b.bannerProgress.isIndeterminate = snap.isScanning || total <= 0
            if (!b.bannerProgress.isIndeterminate) {
                b.bannerProgress.max = total
                b.bannerProgress.progress = done
            }
        }

        b.tabQueue.text = if (snap.totalFound == 0) "다운로드 대기열" else "대기열 (${snap.totalFound})"
        b.tabHistory.text = if (snap.history.isEmpty()) "완료 기록" else "기록 (${snap.history.size})"

        b.btnRetryFailed.visibility =
            if (!showingHistory && snap.failedCount > 0) View.VISIBLE else View.GONE
        b.btnListClear.visibility = if (
            (showingHistory && snap.history.isNotEmpty()) ||
            (!showingHistory && snap.totalFound > 0)
        ) View.VISIBLE else View.GONE

        if (showingHistory) {
            historyAdapter.submitList(snap.history)
            b.emptyState.visibility = if (snap.history.isEmpty()) View.VISIBLE else View.GONE
            b.tvEmptyTitle.text = getString(R.string.empty_history_title)
            b.tvEmptyDesc.text = getString(R.string.empty_history_desc)
        } else {
            taskAdapter.submitList(snap.tasks)
            b.emptyState.visibility = if (snap.tasks.isEmpty()) View.VISIBLE else View.GONE
            b.tvEmptyTitle.text = getString(R.string.empty_queue_title)
            b.tvEmptyDesc.text = getString(R.string.empty_queue_desc)
        }

        if (isInPictureInPictureMode) {
            renderNativePip(snap)
        }
    }

    private fun renderNativePip(snap: EngineSnapshot) {
        val total = snap.totalFound
        val done = snap.completedCount + snap.skippedCount + snap.failedCount
        val pct = if (total > 0) ((done * 100) / total).coerceIn(0, 100) else 0

        b.tvNativePipPercent.text = when {
            snap.isScanning && total <= 0 -> "스캔"
            snap.isRunning -> "$pct%"
            total > 0 -> "100%"
            else -> "대기"
        }

        b.nativePipProgress.isIndeterminate = snap.isScanning && total <= 0
        if (!b.nativePipProgress.isIndeterminate) {
            b.nativePipProgress.max = 100
            b.nativePipProgress.progress = when {
                snap.isRunning -> pct
                total > 0 -> 100
                else -> 0
            }
        }

        b.tvNativePipStatus.text = when {
            snap.isScanning && total <= 0 -> snap.statusText.ifBlank { "링크 스캔 중…" }
            snap.isRunning -> "$done / $total 개 다운로드 중"
            total > 0 -> "완료 ${snap.completedCount}" +
                (if (snap.skippedCount > 0) " · 중복 ${snap.skippedCount}" else "") +
                (if (snap.failedCount > 0) " · 실패 ${snap.failedCount}" else "")
            else -> "PiP 탭 → 링크 입력 / 클립보드 받기"
        }
    }

    private fun buildNativePipParams(snap: EngineSnapshot): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null

        val inputPending = PendingIntent.getActivity(
            this,
            41,
            Intent(this, QuickLinkInputActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pastePending = PendingIntent.getActivity(
            this,
            42,
            Intent(this, ClipboardPasteActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val actions = mutableListOf(
            RemoteAction(
                Icon.createWithResource(this, R.drawable.ic_action_edit),
                "링크 입력",
                "PiP 위에서 링크를 직접 붙여넣거나 입력",
                inputPending
            ),
            RemoteAction(
                Icon.createWithResource(this, R.drawable.ic_action_download),
                "클립보드 받기",
                "클립보드에 복사한 X 링크를 최고화질로 다운로드",
                pastePending
            )
        )
        if (snap.isRunning) {
            val stopPending = PendingIntent.getBroadcast(
                this,
                43,
                Intent(ACTION_PIP_STOP).setPackage(packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            actions.add(
                RemoteAction(
                    Icon.createWithResource(this, R.drawable.ic_action_stop),
                    "중지",
                    "진행 중인 다운로드 중지",
                    stopPending
                )
            )
        }

        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(20, 9))
            .setActions(actions)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val autoEnter = snap.isRunning && engine.settingsStore.settings.value.autoPipOnDownload
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private var lastPipParamsKey: Pair<Boolean, Boolean>? = null

    private fun syncNativePipParams(snap: EngineSnapshot) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            val key = snap.isRunning to engine.settingsStore.settings.value.autoPipOnDownload
            if (key == lastPipParamsKey) return
            lastPipParamsKey = key
            runCatching {
                buildNativePipParams(snap)?.let { setPictureInPictureParams(it) }
            }
        }
    }

    private fun enterNativePip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            launchFloatingInputWindow()
            return
        }
        val params = buildNativePipParams(latestSnapshot) ?: return
        runCatching {
            enterPictureInPictureMode(params)
            Toast.makeText(this, "PiP 탭 → [링크 입력] 또는 [클립보드 받기]", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "이 기기에서 기본 PiP 모드를 열 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchFloatingInputWindow() {
        if (FloatingPipService.isRunningFlow.value) {
            FloatingPipService.stop(this)
            Toast.makeText(this, "플로팅 입력창을 닫았습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        if (Settings.canDrawOverlays(this)) {
            FloatingPipService.start(this, expand = true)
            Toast.makeText(this, "크기 조절·옆으로 치우기가 가능한 입력창이 열렸습니다!", Toast.LENGTH_SHORT).show()
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle("플로팅 입력창 권한 필요")
                .setMessage(
                    "다른 앱 위에서 직접 링크를 타이핑·붙여넣기 하려면 " +
                        "'다른 앱 위에 표시' 권한을 허용해 주세요.\n\n" +
                        "진행률 확인과 클립보드 받기만 하실 때는 상단 'PiP' 버튼으로 권한 없이 바로 쓸 수 있습니다."
                )
                .setPositiveButton("권한 허용하러 가기") { _, _ ->
                    requestOverlayPermission()
                }
                .setNegativeButton("취소", null)
                .show()
        }
    }

    private fun switchTab(showHistory: Boolean) {
        showingHistory = showHistory
        if (showHistory) {
            b.tabHistory.setBackgroundResource(R.drawable.bg_pill)
            b.tabHistory.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            b.tabQueue.background = null
            b.tabQueue.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            b.recyclerView.adapter = historyAdapter
        } else {
            b.tabQueue.setBackgroundResource(R.drawable.bg_pill)
            b.tabQueue.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            b.tabHistory.background = null
            b.tabHistory.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            b.recyclerView.adapter = taskAdapter
        }
        renderSnapshot(latestSnapshot)
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayPermLauncher.launch(intent)
    }

    private fun showSettingsSheet() {
        val dialog = BottomSheetDialog(this)
        val sb = DialogSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sb.root)

        val loggedIn = XAuthManager.refreshState()
        if (loggedIn) {
            sb.tvXLoginStatus.text = "연동됨 · 쿠키 자동 관리 중"
            sb.tvXLoginStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            sb.btnXLoginAction.text = "해제"
            sb.btnXLoginAction.setBackgroundResource(R.drawable.bg_btn_secondary)
            sb.btnXLoginAction.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
        } else {
            sb.tvXLoginStatus.text = "미연동 · 1회 로그인 시 쿠키 자동 관리"
            sb.tvXLoginStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            sb.btnXLoginAction.text = "연동"
            sb.btnXLoginAction.setBackgroundResource(R.drawable.bg_btn_blue)
            sb.btnXLoginAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
        sb.btnXLoginAction.setOnClickListener {
            if (XAuthManager.isLoggedIn.value) {
                XAuthManager.clearSession()
                Toast.makeText(this, "X 계정 연동을 해제했습니다.", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } else {
                dialog.dismiss()
                xLoginLauncher.launch(Intent(this, XLoginActivity::class.java))
            }
        }

        val current = engine.settingsStore.settings.value
        sb.swGroupFolder.isChecked = current.groupByUserFolder
        sb.swSkipDup.isChecked = current.skipDuplicates
        sb.swIncludeQuote.isChecked = current.includeQuotedMedia
        sb.swAutoPip.isChecked = current.autoPipOnDownload
        sb.swConvertGif.isChecked = current.convertGifToGif

        when (current.maxConcurrency) {
            1 -> sb.chipConc1.isChecked = true
            2 -> sb.chipConc2.isChecked = true
            4 -> sb.chipConc4.isChecked = true
            else -> sb.chipConc3.isChecked = true
        }

        when (current.maxUserPosts) {
            50 -> sb.chipMax50.isChecked = true
            100 -> sb.chipMax100.isChecked = true
            250 -> sb.chipMax250.isChecked = true
            500 -> sb.chipMax500.isChecked = true
            else -> sb.chipMaxAll.isChecked = true
        }

        sb.swGroupFolder.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(groupByUserFolder = checked) }
        }
        sb.swSkipDup.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(skipDuplicates = checked) }
        }
        sb.swIncludeQuote.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(includeQuotedMedia = checked) }
        }
        sb.swAutoPip.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(autoPipOnDownload = checked) }
        }
        sb.swConvertGif.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(convertGifToGif = checked) }
        }

        sb.cgConcurrency.setOnCheckedStateChangeListener { _, ids ->
            val value = when (ids.firstOrNull()) {
                R.id.chipConc1 -> 1
                R.id.chipConc2 -> 2
                R.id.chipConc4 -> 4
                else -> 3
            }
            engine.settingsStore.updateSettings { it.copy(maxConcurrency = value) }
        }

        sb.cgMaxPosts.setOnCheckedStateChangeListener { _, ids ->
            val value = when (ids.firstOrNull()) {
                R.id.chipMax50 -> 50
                R.id.chipMax100 -> 100
                R.id.chipMax250 -> 250
                R.id.chipMax500 -> 500
                else -> 0
            }
            engine.settingsStore.updateSettings { it.copy(maxUserPosts = value) }
        }

        sb.btnOverlayPerm.setOnClickListener {
            dialog.dismiss()
            requestOverlayPermission()
        }

        sb.btnClearHistory.setOnClickListener {
            engine.settingsStore.clearHistory()
            Toast.makeText(this, "다운로드 기록을 비웠습니다.", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_REQUEST_OVERLAY, false)) {
            intent.removeExtra(EXTRA_REQUEST_OVERLAY)
            launchFloatingInputWindow()
            return
        }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                if (text.isNotBlank()) enqueueAndNotify(text)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = intent.getStringArrayListExtra(Intent.EXTRA_TEXT)
                    ?: arrayListOf()
                val joined = list.joinToString("\n")
                if (joined.isNotBlank()) enqueueAndNotify(joined)
            }
            Intent.ACTION_VIEW -> {
                val url = intent.dataString.orEmpty()
                if (url.isNotBlank()) enqueueAndNotify(url)
            }
        }
    }

    private fun openSavedMedia(uriStr: String, mimeType: String) {
        runCatching {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriStr), mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(viewIntent)
        }.onFailure {
            Toast.makeText(this, "파일을 열 수 있는 앱이 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestInitialPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    private fun registerPipReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_PIP_PASTE_DL)
            addAction(ACTION_PIP_STOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pipActionReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(pipActionReceiver, filter)
        }
    }

    private fun readClipboard(): String = ClipboardHelper.readClipboard(this)

    companion object {
        const val EXTRA_REQUEST_OVERLAY = "extra_request_overlay"
        private const val ACTION_PIP_PASTE_DL = "com.xdrop.downloader.action.PIP_PASTE_DL"
        private const val ACTION_PIP_STOP = "com.xdrop.downloader.action.PIP_STOP"
    }
}
