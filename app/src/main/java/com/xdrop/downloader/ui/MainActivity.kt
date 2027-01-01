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
import android.view.View
import android.widget.EditText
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
    private var suppressAutoFloatOnce = false
    private var autoOpenedFloating = false
    private var activeSettingsBinding: DialogSettingsBinding? = null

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
            requestGalleryAlbumPicker()
        }

        sb.btnPickFolder.setOnClickListener {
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

        sb.swGroupFolder.isChecked = current.groupByUserFolder
        sb.swSkipDup.isChecked = current.skipDuplicates
        sb.swIncludeQuote.isChecked = current.includeQuotedMedia
        sb.swAutoFloat.isChecked = current.autoFloatOnHome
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
        sb.swAutoFloat.setOnCheckedChangeListener { _, checked ->
            engine.settingsStore.updateSettings { it.copy(autoFloatOnHome = checked) }
            if (checked && !Settings.canDrawOverlays(this)) {
                requestOverlayPermission()
            }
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
            Toast.makeText(this, "기록 삭제됨", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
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

            val currentPath = engine.settingsStore.settings.value.customFolderPath
            gb.rvGalleryAlbums.layoutManager = GridLayoutManager(this@MainActivity, 2)
            gb.rvGalleryAlbums.adapter = GalleryAlbumAdapter(
                albums = albums,
                selectedPath = currentPath
            ) { chosen ->
                engine.settingsStore.updateSettings {
                    it.copy(
                        saveTargetMode = SaveTargetMode.FOLDER,
                        customFolderUri = "",
                        customFolderPath = chosen.relativePath
                    )
                }
                activeSettingsBinding?.let { bindSaveLocationUi(it, engine.settingsStore.settings.value) }
                Toast.makeText(this@MainActivity, "저장 폴더: ${chosen.relativePath}", Toast.LENGTH_SHORT).show()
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

    private fun readClipboard(): String = ClipboardHelper.readClipboard(this)

    companion object {
        const val EXTRA_REQUEST_OVERLAY = "extra_request_overlay"
    }
}
