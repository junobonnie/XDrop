package com.xdrop.downloader.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.xdrop.downloader.R
import com.xdrop.downloader.core.ClipboardHelper
import com.xdrop.downloader.core.DownloadEngine
import com.xdrop.downloader.core.LinkParser
import com.xdrop.downloader.core.MediaStoreSaver
import com.xdrop.downloader.core.UpdateChecker
import com.xdrop.downloader.core.XAuthManager
import com.xdrop.downloader.data.DownloadStatus
import com.xdrop.downloader.data.EngineSnapshot
import com.xdrop.downloader.data.LinkType
import com.xdrop.downloader.data.MediaKind
import com.xdrop.downloader.data.SaveTargetMode
import com.xdrop.downloader.data.UserSettings
import com.xdrop.downloader.databinding.ActivityMainBinding
import com.xdrop.downloader.databinding.DialogGalleryPickerBinding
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
    private enum class PathPickerTarget { GENERAL, USER_PHOTO, USER_VIDEO }

    private var suppressAutoFloatOnce = false
    private var autoOpenedFloating = false
    private var activeSettingsBinding: DialogSettingsBinding? = null
    private var pendingPathTarget = PathPickerTarget.GENERAL
    private var activeUserPathIsPhoto = true

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    private val storagePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "저장소 권한 필요", Toast.LENGTH_SHORT).show()
        }
    }

    private val mediaReadPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result.values.any { it }
        if (granted) {
            showGalleryAlbumPicker()
        } else {
            Toast.makeText(this, "갤러리 접근 권한 필요", Toast.LENGTH_SHORT).show()
        }
    }

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "권한 허용됨", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "권한 거부됨", Toast.LENGTH_SHORT).show()
        }
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { contentResolver.takePersistableUriPermission(treeUri, flags) }
            val label = MediaStoreSaver.formatTreeUriLabel(treeUri)
            when (pendingPathTarget) {
                PathPickerTarget.GENERAL -> {
                    engine.settingsStore.updateSettings {
                        it.copy(
                            saveTargetMode = SaveTargetMode.FOLDER,
                            customFolderUri = treeUri.toString(),
                            customFolderPath = label
                        )
                    }
                    activeSettingsBinding?.let { bindSaveLocationUi(it, engine.settingsStore.settings.value) }
                    Toast.makeText(this, "폴더 설정됨: $label", Toast.LENGTH_SHORT).show()
                }
                PathPickerTarget.USER_PHOTO -> {
                    applyUserSafFolder(treeUri, isImage = true)
                }
                PathPickerTarget.USER_VIDEO -> {
                    applyUserSafFolder(treeUri, isImage = false)
                }
            }
        }
    }

    private val xLoginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK || XAuthManager.refreshState()) {
            if (latestSnapshot.failedCount > 0) {
                Toast.makeText(this, "연동 완료 · 재시도 중", Toast.LENGTH_SHORT).show()
                engine.retryFailed()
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
        observeState()
        handleIncomingIntent(intent)
        if (!checkedUpdateThisProcess && engine.settingsStore.settings.value.autoCheckUpdates) {
            checkedUpdateThisProcess = true
            checkForUpdates(manual = false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        suppressAutoFloatOnce = false
        if (autoOpenedFloating) {
            autoOpenedFloating = false
            FloatingPipService.stop(this)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (suppressAutoFloatOnce) {
            suppressAutoFloatOnce = false
            return
        }
        val shouldAutoFloat = engine.settingsStore.settings.value.autoFloatOnHome
        if (shouldAutoFloat && Settings.canDrawOverlays(this)) {
            autoOpenedFloating = true
            FloatingPipService.start(this, expand = true)
        }
    }

    private fun setupRecycler() {
        taskAdapter = TaskAdapter { task ->
            if (!task.savedUri.isNullOrBlank()) {
                openSavedMedia(task.savedUri, task.media.mimeType)
            } else if (task.status == DownloadStatus.FAILED && task.needsLogin) {
                suppressAutoFloatOnce = true
                xLoginLauncher.launch(Intent(this, XLoginActivity::class.java))
            } else if (task.status == DownloadStatus.FAILED) {
                Toast.makeText(this, task.errorMessage ?: "다운로드 실패", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this, "클립보드 비어 있음", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this, "링크를 입력하세요", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            enqueueAndNotify(raw)
        }

        b.btnFloatInput.setOnClickListener {
            launchFloatingWindow(moveToBack = true)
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
            Toast.makeText(this, "유효한 X 링크 없음", Toast.LENGTH_SHORT).show()
            return
        }
        b.etLinks.setText("")
        switchTab(showHistory = false)
        Toast.makeText(this, "${parsed.size}개 시작", Toast.LENGTH_SHORT).show()
    }

    private fun updateDetectedSummary(text: String) {
        val links = LinkParser.extractLinks(text)
        if (links.isEmpty()) {
            b.tvDetectedSummary.visibility = View.GONE
            return
        }
        val counts = links.groupingBy { it.type }.eachCount()
        val parts = buildList {
            counts[LinkType.POST]?.let { add("게시물 $it") }
            counts[LinkType.USER_MEDIA]?.let { add("유저 $it") }
            counts[LinkType.DIRECT_IMAGE]?.let { add("사진 $it") }
            counts[LinkType.DIRECT_VIDEO]?.let { add("동영상 $it") }
            counts[LinkType.DIRECT_GIF]?.let { add("GIF $it") }
            counts[LinkType.SHORT_LINK]?.let { add("단축 $it") }
        }
        b.tvDetectedSummary.visibility = View.VISIBLE
        b.tvDetectedSummary.text = "${links.size}개 · ${parts.joinToString(" · ")}"
    }

    private fun observeState() {
        lifecycleScope.launch {
            engine.settingsStore.settings.collectLatest { s ->
                if (b.chipImages.isChecked != s.includeImages) b.chipImages.isChecked = s.includeImages
                if (b.chipVideos.isChecked != s.includeVideos) b.chipVideos.isChecked = s.includeVideos
                if (b.chipGifs.isChecked != s.includeGifs) b.chipGifs.isChecked = s.includeGifs
                if (b.chipFolder.isChecked != s.groupByUserFolder) b.chipFolder.isChecked = s.groupByUserFolder
            }
        }

        lifecycleScope.launch {
            FloatingPipService.isRunningFlow.collectLatest { active ->
                b.btnFloatInput.alpha = if (active) 1f else 0.9f
            }
        }

        lifecycleScope.launch {
            engine.snapshot.collectLatest { snap ->
                latestSnapshot = snap
                renderSnapshot(snap)
            }
        }
    }

    private fun renderSnapshot(snap: EngineSnapshot) {
        b.activeBanner.visibility = if (snap.isRunning) View.VISIBLE else View.GONE
        if (snap.isRunning) {
            val total = snap.totalFound
            val done = snap.completedCount + snap.skippedCount + snap.failedCount
            b.tvBannerTitle.text = snap.statusText.ifBlank { "다운로드 중" }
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

        b.tabQueue.text = if (snap.totalFound == 0) "대기열" else "대기열 (${snap.totalFound})"
        b.tabHistory.text = if (snap.history.isEmpty()) "기록" else "기록 (${snap.history.size})"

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
    }

    private fun launchFloatingWindow(moveToBack: Boolean) {
        if (FloatingPipService.isRunningFlow.value) {
            autoOpenedFloating = false
            FloatingPipService.stop(this)
            Toast.makeText(this, "플로팅 창 종료", Toast.LENGTH_SHORT).show()
            return
        }
        if (Settings.canDrawOverlays(this)) {
            autoOpenedFloating = false
            FloatingPipService.start(this, expand = true)
            if (moveToBack) {
                suppressAutoFloatOnce = true
                moveTaskToBack(true)
            }
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle("플로팅 권한 필요")
                .setMessage("다른 앱 위에 표시 권한을 허용하세요.")
                .setPositiveButton("설정") { _, _ -> requestOverlayPermission() }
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
        suppressAutoFloatOnce = true
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayPermLauncher.launch(intent)
    }

    private fun showSettingsSheet() {
        val dialog = BottomSheetDialog(this)
        val sb = DialogSettingsBinding.inflate(layoutInflater)
        activeSettingsBinding = sb
        dialog.setOnDismissListener {
            if (activeSettingsBinding === sb) activeSettingsBinding = null
        }
        dialog.setContentView(sb.root)

        val loggedIn = XAuthManager.refreshState()
        if (loggedIn) {
            sb.tvXLoginStatus.text = "연동됨"
            sb.tvXLoginStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            sb.btnXLoginAction.text = "해제"
            sb.btnXLoginAction.setBackgroundResource(R.drawable.bg_btn_secondary)
            sb.btnXLoginAction.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
        } else {
            sb.tvXLoginStatus.text = "미연동"
            sb.tvXLoginStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            sb.btnXLoginAction.text = "연동"
            sb.btnXLoginAction.setBackgroundResource(R.drawable.bg_btn_blue)
            sb.btnXLoginAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
        sb.btnXLoginAction.setOnClickListener {
            if (XAuthManager.isLoggedIn.value) {
                XAuthManager.clearSession()
                Toast.makeText(this, "연동 해제됨", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } else {
                dialog.dismiss()
                suppressAutoFloatOnce = true
                xLoginLauncher.launch(Intent(this, XLoginActivity::class.java))
            }
        }

        val current = engine.settingsStore.settings.value
        bindSaveLocationUi(sb, current)

        sb.cgSaveMode.setOnCheckedStateChangeListener { _, ids ->
            val mode = when (ids.firstOrNull()) {
                R.id.chipSaveFolder -> SaveTargetMode.FOLDER
                else -> SaveTargetMode.DEFAULT
            }
            engine.settingsStore.updateSettings { it.copy(saveTargetMode = mode) }
            bindSaveLocationUi(sb, engine.settingsStore.settings.value)
        }

        sb.btnPickGallery.setOnClickListener {
            pendingPathTarget = PathPickerTarget.GENERAL
            requestGalleryAlbumPicker()
        }

        sb.btnPickFolder.setOnClickListener {
            pendingPathTarget = PathPickerTarget.GENERAL
            suppressAutoFloatOnce = true
            runCatching { folderPickerLauncher.launch(null) }
                .onFailure { Toast.makeText(this, "폴더 선택기를 열 수 없음", Toast.LENGTH_SHORT).show() }
        }

        sb.btnEditFolderPath.setOnClickListener {
            showTextInputDialog(
                title = "저장 폴더 경로",
                hint = "예: Download/XDrop, Pictures/X",
                initial = engine.settingsStore.settings.value.customFolderPath
            ) { input ->
                val cleaned = MediaStoreSaver.normalizeRelativeFolderPath(input, isImage = true)
                engine.settingsStore.updateSettings {
                    it.copy(
                        saveTargetMode = SaveTargetMode.FOLDER,
                        customFolderUri = "",
                        customFolderPath = cleaned
                    )
                }
                bindSaveLocationUi(sb, engine.settingsStore.settings.value)
            }
        }

        sb.cgUserPathTarget.setOnCheckedStateChangeListener { _, ids ->
            activeUserPathIsPhoto = ids.firstOrNull() != R.id.chipUserVideo
            bindSaveLocationUi(sb, engine.settingsStore.settings.value)
        }

        sb.tvUserPhotoPath.setOnClickListener {
            activeUserPathIsPhoto = true
            if (!sb.chipUserPhoto.isChecked) sb.chipUserPhoto.isChecked = true
            bindSaveLocationUi(sb, engine.settingsStore.settings.value)
        }

        sb.tvUserVideoPath.setOnClickListener {
            activeUserPathIsPhoto = false
            if (!sb.chipUserVideo.isChecked) sb.chipUserVideo.isChecked = true
            bindSaveLocationUi(sb, engine.settingsStore.settings.value)
        }

        sb.btnUserPickGallery.setOnClickListener {
            pendingPathTarget = if (activeUserPathIsPhoto) {
                PathPickerTarget.USER_PHOTO
            } else {
                PathPickerTarget.USER_VIDEO
            }
            requestGalleryAlbumPicker()
        }

        sb.btnUserPickFolder.setOnClickListener {
            pendingPathTarget = if (activeUserPathIsPhoto) {
                PathPickerTarget.USER_PHOTO
            } else {
                PathPickerTarget.USER_VIDEO
            }
            suppressAutoFloatOnce = true
            runCatching { folderPickerLauncher.launch(null) }
                .onFailure { Toast.makeText(this, "폴더 선택기를 열 수 없음", Toast.LENGTH_SHORT).show() }
        }

        sb.btnUserEditPath.setOnClickListener {
            val s = engine.settingsStore.settings.value
            val isPhoto = activeUserPathIsPhoto
            showUserPathInputDialog(
                title = if (isPhoto) "유저 사진 저장 경로" else "유저 동영상 저장 경로",
                hint = if (isPhoto) "예: DCIM/<@user>, SD/XDrop/<@user>" else "예: DCIM/<@user>, SD/XDrop/<@user>",
                initial = if (isPhoto) {
                    s.userPhotoFolderPath.ifBlank { "Pictures/XDrop/${MediaStoreSaver.USER_TAG}" }
                } else {
                    s.userVideoFolderPath.ifBlank { "Movies/XDrop/${MediaStoreSaver.USER_TAG}" }
                },
                initialUri = if (isPhoto) s.userPhotoFolderUri else s.userVideoFolderUri,
                isImage = isPhoto
            ) { newTemplate, newUri ->
                engine.settingsStore.updateSettings {
                    if (isPhoto) it.copy(userPhotoFolderPath = newTemplate, userPhotoFolderUri = newUri)
                    else it.copy(userVideoFolderPath = newTemplate, userVideoFolderUri = newUri)
                }
                bindSaveLocationUi(sb, engine.settingsStore.settings.value)
            }
        }

        sb.btnResetUserPaths.setOnClickListener {
            engine.settingsStore.updateSettings {
                it.copy(
                    userPhotoFolderPath = "",
                    userVideoFolderPath = "",
                    userPhotoFolderUri = "",
                    userVideoFolderUri = ""
                )
            }
            bindSaveLocationUi(sb, engine.settingsStore.settings.value)
            Toast.makeText(this, "유저 경로 초기화됨", Toast.LENGTH_SHORT).show()
        }

        sb.swGroupFolder.isChecked = current.groupByUserFolder
        sb.swSkipDup.isChecked = current.skipDuplicates
        sb.swIncludeQuote.isChecked = current.includeQuotedMedia
        sb.swAutoFloat.isChecked = current.autoFloatOnHome
        sb.swConvertGif.isChecked = current.convertGifToGif
        sb.swCompatVideo.isChecked = current.compatVideoCodec
        sb.swAutoCheckUpdates.isChecked = current.autoCheckUpdates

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
        sb.swAutoFloat.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(autoFloatOnHome = checked) }
            if (checked && !Settings.canDrawOverlays(this)) {
                requestOverlayPermission()
            }
        }
        sb.swConvertGif.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(convertGifToGif = checked) }
        }
        sb.swCompatVideo.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(compatVideoCodec = checked) }
        }
        sb.swAutoCheckUpdates.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(autoCheckUpdates = checked) }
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
            Toast.makeText(this, "기록 삭제됨", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        sb.btnCheckUpdate.text = "v${currentAppVersion()} · 업데이트 확인"
        sb.btnCheckUpdate.setOnClickListener {
            Toast.makeText(this, "업데이트 확인 중...", Toast.LENGTH_SHORT).show()
            checkForUpdates(manual = true)
        }

        dialog.show()
    }

    private fun bindSaveLocationUi(sb: DialogSettingsBinding, s: UserSettings) {
        when (s.saveTargetMode) {
            SaveTargetMode.DEFAULT -> {
                if (!sb.chipSaveDefault.isChecked) sb.chipSaveDefault.isChecked = true
                sb.saveFolderActions.visibility = View.GONE
                sb.tvSavePathValue.text = "유저: Pictures·Movies/XDrop · 그 외: Download"
            }
            SaveTargetMode.FOLDER -> {
                if (!sb.chipSaveFolder.isChecked) sb.chipSaveFolder.isChecked = true
                sb.saveFolderActions.visibility = View.VISIBLE
                val pathLabel = s.customFolderPath.ifBlank { "Download/XDrop" }
                sb.tvSavePathValue.text = pathLabel
            }
        }

        val hasCustomUserPath = s.userPhotoFolderPath.isNotBlank() ||
            s.userVideoFolderPath.isNotBlank() ||
            s.userPhotoFolderUri.isNotBlank() ||
            s.userVideoFolderUri.isNotBlank()
        sb.btnResetUserPaths.visibility = if (hasCustomUserPath) View.VISIBLE else View.GONE
        if (activeUserPathIsPhoto) {
            if (!sb.chipUserPhoto.isChecked) sb.chipUserPhoto.isChecked = true
        } else {
            if (!sb.chipUserVideo.isChecked) sb.chipUserVideo.isChecked = true
        }

        val photoLabel = s.userPhotoFolderPath.ifBlank { "기본 (Pictures/XDrop/${MediaStoreSaver.USER_TAG})" }
        val videoLabel = s.userVideoFolderPath.ifBlank { "기본 (Movies/XDrop/${MediaStoreSaver.USER_TAG})" }
        sb.tvUserPhotoPath.text = "사진 · $photoLabel"
        sb.tvUserVideoPath.text = "동영상 · $videoLabel"

        val activeColor = ContextCompat.getColor(this, R.color.text_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        sb.tvUserPhotoPath.setTextColor(if (activeUserPathIsPhoto) activeColor else inactiveColor)
        sb.tvUserVideoPath.setTextColor(if (!activeUserPathIsPhoto) activeColor else inactiveColor)
        sb.tvUserPhotoPath.setTypeface(null, if (activeUserPathIsPhoto) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        sb.tvUserVideoPath.setTypeface(null, if (!activeUserPathIsPhoto) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun isPrimaryStorageTreeUri(treeUri: Uri): Boolean {
        val docId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(treeUri) }
            .getOrNull()
            .orEmpty()
        return docId.startsWith("primary:", ignoreCase = true)
    }

    private fun applyUserSafFolder(treeUri: Uri, isImage: Boolean) {
        val label = MediaStoreSaver.formatTreeUriLabel(treeUri)
        if (isPrimaryStorageTreeUri(treeUri)) {
            // Internal storage uses MediaStore directly for instant Gallery indexing & root rules
            applyUserPathFromPicker(label, isImage)
            return
        }
        val currentSettings = engine.settingsStore.settings.value
        val withTag = if (currentSettings.groupByUserFolder &&
            !label.contains(MediaStoreSaver.USER_TAG, ignoreCase = true)
        ) {
            "${label.trimEnd('/')}/${MediaStoreSaver.USER_TAG}"
        } else {
            label
        }
        val normalized = MediaStoreSaver.normalizeSafTemplatePath(withTag)
        val uriStr = treeUri.toString()
        engine.settingsStore.updateSettings {
            if (isImage) it.copy(userPhotoFolderPath = normalized, userPhotoFolderUri = uriStr)
            else it.copy(userVideoFolderPath = normalized, userVideoFolderUri = uriStr)
        }
        val kindLabel = if (isImage) "유저 사진 (SD)" else "유저 동영상 (SD)"
        Toast.makeText(this, "$kindLabel: $normalized", Toast.LENGTH_SHORT).show()
        activeSettingsBinding?.let { bindSaveLocationUi(it, engine.settingsStore.settings.value) }
    }

    private fun applyUserPathFromPicker(rawBasePath: String, isImage: Boolean) {
        val currentSettings = engine.settingsStore.settings.value
        val withTag = if (currentSettings.groupByUserFolder &&
            !rawBasePath.contains(MediaStoreSaver.USER_TAG, ignoreCase = true)
        ) {
            "${rawBasePath.trimEnd('/')}/${MediaStoreSaver.USER_TAG}"
        } else {
            rawBasePath
        }
        val normalized = MediaStoreSaver.normalizeUserTemplatePath(withTag, isImage)
        if (!isImage && rawBasePath.trimStart('/').startsWith("pictures", ignoreCase = true) &&
            normalized.startsWith("Movies", ignoreCase = true)
        ) {
            Toast.makeText(this, "안드로이드 정책상 동영상 경로가 Movies/로 조정됨", Toast.LENGTH_SHORT).show()
        } else if (isImage && rawBasePath.trimStart('/').startsWith("movies", ignoreCase = true) &&
            normalized.startsWith("Pictures", ignoreCase = true)
        ) {
            Toast.makeText(this, "안드로이드 정책상 사진 경로가 Pictures/로 조정됨", Toast.LENGTH_SHORT).show()
        } else {
            val label = if (isImage) "유저 사진" else "유저 동영상"
            Toast.makeText(this, "$label: $normalized", Toast.LENGTH_SHORT).show()
        }
        engine.settingsStore.updateSettings {
            if (isImage) it.copy(userPhotoFolderPath = normalized, userPhotoFolderUri = "")
            else it.copy(userVideoFolderPath = normalized, userVideoFolderUri = "")
        }
        activeSettingsBinding?.let { bindSaveLocationUi(it, engine.settingsStore.settings.value) }
    }

    private fun requestGalleryAlbumPicker() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val alreadyGranted = perms.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (alreadyGranted) {
            showGalleryAlbumPicker()
        } else {
            suppressAutoFloatOnce = true
            mediaReadPermLauncher.launch(perms)
        }
    }

    private fun showGalleryAlbumPicker() {
        lifecycleScope.launch {
            val albums = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                MediaStoreSaver.loadGalleryAlbums(this@MainActivity)
            }
            if (isFinishing || isDestroyed) return@launch
            if (albums.isEmpty()) {
                Toast.makeText(this@MainActivity, "갤러리 앨범 없음", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val pickerDialog = BottomSheetDialog(this@MainActivity)
            val gb = DialogGalleryPickerBinding.inflate(layoutInflater)
            pickerDialog.setContentView(gb.root)
            pickerDialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            pickerDialog.behavior.skipCollapsed = true

            val targetHeight = (resources.displayMetrics.heightPixels * 0.68f).toInt()
            gb.rvGalleryAlbums.layoutParams = gb.rvGalleryAlbums.layoutParams.apply {
                height = targetHeight
            }

            gb.btnCloseGallery.setOnClickListener { pickerDialog.dismiss() }

            val settings = engine.settingsStore.settings.value
            val currentPath = when (pendingPathTarget) {
                PathPickerTarget.GENERAL -> settings.customFolderPath
                PathPickerTarget.USER_PHOTO -> settings.userPhotoFolderPath
                    .replace("/${MediaStoreSaver.USER_TAG}", "", ignoreCase = true)
                    .trimEnd('/')
                PathPickerTarget.USER_VIDEO -> settings.userVideoFolderPath
                    .replace("/${MediaStoreSaver.USER_TAG}", "", ignoreCase = true)
                    .trimEnd('/')
            }
            gb.rvGalleryAlbums.layoutManager = GridLayoutManager(this@MainActivity, 2)
            gb.rvGalleryAlbums.adapter = GalleryAlbumAdapter(
                albums = albums,
                selectedPath = currentPath
            ) { chosen ->
                when (pendingPathTarget) {
                    PathPickerTarget.GENERAL -> {
                        engine.settingsStore.updateSettings {
                            it.copy(
                                saveTargetMode = SaveTargetMode.FOLDER,
                                customFolderUri = "",
                                customFolderPath = chosen.relativePath
                            )
                        }
                        activeSettingsBinding?.let { bindSaveLocationUi(it, engine.settingsStore.settings.value) }
                        Toast.makeText(this@MainActivity, "저장 폴더: ${chosen.relativePath}", Toast.LENGTH_SHORT).show()
                    }
                    PathPickerTarget.USER_PHOTO -> {
                        applyUserPathFromPicker(chosen.relativePath, isImage = true)
                    }
                    PathPickerTarget.USER_VIDEO -> {
                        applyUserPathFromPicker(chosen.relativePath, isImage = false)
                    }
                }
                pickerDialog.dismiss()
            }

            pickerDialog.show()
        }
    }

    private fun showTextInputDialog(
        title: String,
        hint: String,
        initial: String,
        onConfirm: (String) -> Unit
    ) {
        val pad = (18 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            this.hint = hint
            setText(initial)
            setSelection(text.length)
            setSingleLine(true)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val value = input.text?.toString().orEmpty().trim()
                if (value.isNotBlank()) onConfirm(value)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showUserPathInputDialog(
        title: String,
        hint: String,
        initial: String,
        initialUri: String,
        isImage: Boolean,
        onConfirm: (String, String) -> Unit
    ) {
        val density = resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val smallPad = (10 * density).toInt()

        var pendingUri = initialUri

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, smallPad, pad, smallPad / 2)
        }

        val input = EditText(this).apply {
            this.hint = hint
            setText(initial)
            setSelection(text.length)
            setSingleLine(true)
        }
        container.addView(input)

        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * density).toInt(), 0, 0)
        }

        val tagBtn = TextView(this).apply {
            text = "${MediaStoreSaver.USER_TAG} 삽입"
            setBackgroundResource(R.drawable.bg_btn_secondary)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_blue))
            textSize = 11.5f
            setPadding(smallPad, (6 * density).toInt(), smallPad, (6 * density).toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val start = input.selectionStart.coerceAtLeast(0)
                val end = input.selectionEnd.coerceAtLeast(0)
                val min = minOf(start, end)
                val max = maxOf(start, end)
                input.text.replace(min, max, MediaStoreSaver.USER_TAG)
            }
        }
        chipRow.addView(tagBtn)

        val curSettings = engine.settingsStore.settings.value
        val otherPath = if (isImage) curSettings.userVideoFolderPath else curSettings.userPhotoFolderPath
        val otherUri = if (isImage) curSettings.userVideoFolderUri else curSettings.userPhotoFolderUri
        if (otherPath.isNotBlank()) {
            val copyOtherBtn = TextView(this).apply {
                text = if (isImage) "동영상과 동일" else "사진과 동일"
                setBackgroundResource(R.drawable.bg_btn_secondary)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 11.5f
                setPadding(smallPad, (6 * density).toInt(), smallPad, (6 * density).toInt())
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = (8 * density).toInt()
                }
                setOnClickListener {
                    input.setText(otherPath)
                    input.setSelection(input.text.length)
                    pendingUri = otherUri
                }
            }
            chipRow.addView(copyOtherBtn)
        }

        container.addView(chipRow)

        val helper = TextView(this).apply {
            text = "같은 폴더: DCIM/, Download/ 또는 폴더 선택으로 SD카드 지정"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            textSize = 11.5f
            setPadding(0, (8 * density).toInt(), 0, 0)
        }
        container.addView(helper)

        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(container)
            .setPositiveButton("저장") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                if (raw.isBlank()) {
                    onConfirm("", "")
                    return@setPositiveButton
                }
                val parsedPendingUri = pendingUri.takeIf { it.isNotBlank() }
                    ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                val pendingRootLabel = parsedPendingUri?.let { MediaStoreSaver.formatTreeUriLabel(it) }.orEmpty()
                val safNormalized = MediaStoreSaver.normalizeSafTemplatePath(raw)
                val matchesPendingSafRoot = parsedPendingUri != null && pendingRootLabel.isNotBlank() && (
                    safNormalized.equals(pendingRootLabel, ignoreCase = true) ||
                        safNormalized.startsWith("$pendingRootLabel/", ignoreCase = true)
                    )
                if (matchesPendingSafRoot) {
                    onConfirm(safNormalized, pendingUri)
                    return@setPositiveButton
                }

                val normalized = MediaStoreSaver.normalizeUserTemplatePath(raw, isImage)
                if (!isImage && raw.trimStart('/').startsWith("pictures", ignoreCase = true) &&
                    normalized.startsWith("Movies", ignoreCase = true)
                ) {
                    Toast.makeText(
                        this,
                        "안드로이드 정책상 동영상 경로가 Movies/로 조정됨",
                        Toast.LENGTH_SHORT
                    ).show()
                } else if (isImage && raw.trimStart('/').startsWith("movies", ignoreCase = true) &&
                    normalized.startsWith("Pictures", ignoreCase = true)
                ) {
                    Toast.makeText(
                        this,
                        "안드로이드 정책상 사진 경로가 Pictures/로 조정됨",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                onConfirm(normalized, "")
            }
            .setNeutralButton("기본값") { _, _ ->
                onConfirm("", "")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_REQUEST_OVERLAY, false)) {
            intent.removeExtra(EXTRA_REQUEST_OVERLAY)
            launchFloatingWindow(moveToBack = false)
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
        suppressAutoFloatOnce = true
        runCatching {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriStr), mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(viewIntent)
        }.onFailure {
            suppressAutoFloatOnce = false
            Toast.makeText(this, "열 수 있는 앱 없음", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestInitialPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                suppressAutoFloatOnce = true
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                suppressAutoFloatOnce = true
                storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    private fun currentAppVersion(): String {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            info.versionName.orEmpty().ifBlank { "1.0.0" }
        }.getOrDefault("1.0.0")
    }

    private fun checkForUpdates(manual: Boolean) {
        val currentVersion = currentAppVersion()
        lifecycleScope.launch {
            when (val result = UpdateChecker.checkLatest(currentVersion)) {
                is UpdateChecker.CheckResult.UpdateAvailable -> {
                    if (isFinishing || isDestroyed) return@launch
                    val rel = result.release
                    if (!manual && rel.tagName == engine.settingsStore.getSkippedUpdateTag()) {
                        return@launch
                    }
                    showUpdateDialog(rel, currentVersion, manual)
                }
                is UpdateChecker.CheckResult.UpToDate -> {
                    if (manual && !isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MainActivity,
                            "최신 버전입니다 (v$currentVersion)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is UpdateChecker.CheckResult.Failed -> {
                    if (manual && !isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MainActivity,
                            "업데이트 확인 실패",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(
        release: UpdateChecker.ReleaseInfo,
        currentVersion: String,
        manual: Boolean
    ) {
        val notes = release.releaseNotes
            .lineSequence()
            .filter { it.isNotBlank() }
            .take(8)
            .joinToString("\n")
            .take(400)
        val message = buildString {
            append("현재 v$currentVersion → ${release.tagName}")
            if (notes.isNotBlank()) {
                append("\n\n")
                append(notes)
            }
        }
        val targetUrl = release.apkDownloadUrl ?: release.htmlUrl

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("새 업데이트 (${release.tagName})")
            .setMessage(message)
            .setPositiveButton("다운로드") { _, _ ->
                suppressAutoFloatOnce = true
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                }.onFailure {
                    suppressAutoFloatOnce = false
                    Toast.makeText(this, "브라우저를 열 수 없음", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("닫기", null)

        if (!manual) {
            builder.setNeutralButton("이 버전 건너뛰기") { _, _ ->
                engine.settingsStore.setSkippedUpdateTag(release.tagName)
            }
        }
        builder.show()
    }

    private fun readClipboard(): String = ClipboardHelper.readClipboard(this)

    companion object {
        const val EXTRA_REQUEST_OVERLAY = "extra_request_overlay"
        private var checkedUpdateThisProcess = false
    }
}
