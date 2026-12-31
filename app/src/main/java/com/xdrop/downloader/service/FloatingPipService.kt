package com.xdrop.downloader.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.xdrop.downloader.R
import com.xdrop.downloader.XDropApp
import com.xdrop.downloader.core.ClipboardHelper
import com.xdrop.downloader.core.DownloadEngine
import com.xdrop.downloader.data.EngineSnapshot
import com.xdrop.downloader.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

class FloatingPipService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var engine: DownloadEngine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var rootView: View? = null
    private var panelView: View? = null
    private var edgeTabView: View? = null
    private var inputSection: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var isStashed = false
    private var stashedOnLeft = false
    private var isInputOpen = true
    private var isFocusable = false

    private var panelX = 24
    private var panelY = 220
    private var panelWidthPx = 0

    private var etInput: EditText? = null
    private var tvPercent: TextView? = null
    private var tvStatus: TextView? = null
    private var progressBar: ProgressBar? = null
    private var btnStop: TextView? = null
    private var btnToggleInput: TextView? = null
    private var tvEdgeArrow: TextView? = null
    private var tvEdgeBadge: TextView? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WindowManager::class.java)
        engine = DownloadEngine.get(this)
        isRunningFlow.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "다른 앱 위에 표시 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        promoteForeground()

        if (rootView == null) {
            createOverlay()
            observeEngine()
        } else {
            val expand = intent?.getBooleanExtra(EXTRA_EXPAND, true) ?: true
            if (expand) unstash() else stashToNearestEdge()
        }
        return START_STICKY
    }

    private fun promoteForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val closeIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, FloatingPipService::class.java).apply { action = ACTION_CLOSE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif: Notification = NotificationCompat.Builder(this, XDropApp.CHANNEL_PIP)
            .setSmallIcon(R.drawable.ic_stat_xdrop)
            .setContentTitle("XDrop 플로팅 입력창 실행 중")
            .setContentText("크기 조절·화면 가장자리로 치우기가 가능합니다.")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "닫기", closeIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    @SuppressLint("InflateParams")
    private fun createOverlay() {
        val themed = ContextThemeWrapper(this, R.style.Theme_XDrop)
        val view = LayoutInflater.from(themed).inflate(R.layout.overlay_pip, null)
        rootView = view

        panelView = view.findViewById(R.id.pipPanel)
        edgeTabView = view.findViewById(R.id.pipEdgeTab)
        inputSection = view.findViewById(R.id.pipInputSection)
        etInput = view.findViewById(R.id.pipEtLinks)
        tvPercent = view.findViewById(R.id.pipTvPercent)
        tvStatus = view.findViewById(R.id.pipTvStatus)
        progressBar = view.findViewById(R.id.pipProgress)
        btnStop = view.findViewById(R.id.pipBtnStop)
        btnToggleInput = view.findViewById(R.id.pipBtnToggleInput)
        tvEdgeArrow = view.findViewById(R.id.tvEdgeArrow)
        tvEdgeBadge = view.findViewById(R.id.tvEdgeBadge)

        val dm = resources.displayMetrics
        panelWidthPx = (272 * dm.density).toInt().coerceAtMost((dm.widthPixels * 0.88f).toInt())
        panelX = (dm.widthPixels - panelWidthPx) / 2
        panelY = (dm.heightPixels * 0.16f).toInt()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            panelWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = panelX
            y = panelY
        }

        setupInteractions(view)
        windowManager.addView(view, layoutParams)
        updateInputToggleUi()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupInteractions(root: View) {
        val dragHandle = root.findViewById<View>(R.id.pipDragHandle)
        val resizeHandle = root.findViewById<View>(R.id.pipResizeHandle)
        val edgeTab = root.findViewById<View>(R.id.pipEdgeTab)
        val btnStash = root.findViewById<ImageButton>(R.id.pipBtnStash)
        val btnOpenApp = root.findViewById<ImageButton>(R.id.pipBtnOpenApp)
        val btnClose = root.findViewById<ImageButton>(R.id.pipBtnClose)
        val btnPasteGo = root.findViewById<TextView>(R.id.pipBtnPasteGo)
        val btnDownload = root.findViewById<TextView>(R.id.pipBtnDownload)

        // Drag card by header; release near left/right edge auto-stashes it like Samsung PiP!
        attachPanelDragListener(dragHandle)

        // Drag corner grip to freely resize width
        attachResizeListener(resizeHandle)

        // Tap or drag peeking edge tab to bring card back out
        attachEdgeTabListener(edgeTab)

        btnStash.setOnClickListener {
            hideKeyboardAndUnfocus()
            stashToNearestEdge()
        }

        btnOpenApp.setOnClickListener {
            hideKeyboardAndUnfocus()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
        }

        btnClose.setOnClickListener {
            hideKeyboardAndUnfocus()
            stopSelf()
        }

        btnToggleInput?.setOnClickListener {
            isInputOpen = !isInputOpen
            if (!isInputOpen) hideKeyboardAndUnfocus()
            updateInputToggleUi()
        }

        // Enable keyboard focus only when tapping EditText
        etInput?.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                setWindowFocusable(true)
                v.post {
                    v.requestFocus()
                    getSystemService(InputMethodManager::class.java)
                        ?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            false
        }

        btnPasteGo.setOnClickListener {
            val clip = readClipboardText()
            if (clip.isBlank()) {
                Toast.makeText(this, "클립보드가 비어 있습니다.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val parsed = engine.enqueueFromText(clip)
            if (parsed.isEmpty()) {
                etInput?.setText(clip)
                Toast.makeText(this, "X 링크를 찾지 못했습니다.", Toast.LENGTH_SHORT).show()
            } else {
                etInput?.setText("")
                hideKeyboardAndUnfocus()
                Toast.makeText(this, "${parsed.size}개 링크 다운로드 시작!", Toast.LENGTH_SHORT).show()
            }
        }

        btnDownload.setOnClickListener {
            val raw = etInput?.text?.toString().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(this, "링크를 입력하거나 붙여넣으세요.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val parsed = engine.enqueueFromText(raw)
            if (parsed.isEmpty()) {
                Toast.makeText(this, "유효한 X 링크를 찾지 못했습니다.", Toast.LENGTH_SHORT).show()
            } else {
                etInput?.setText("")
                hideKeyboardAndUnfocus()
                Toast.makeText(this, "${parsed.size}개 링크 다운로드 시작!", Toast.LENGTH_SHORT).show()
            }
        }

        btnStop?.setOnClickListener {
            engine.cancelAll()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPanelDragListener(target: View) {
        var initX = 0
        var initY = 0
        var downRawX = 0f
        var downRawY = 0f

        target.setOnTouchListener { _, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            val dm = resources.displayMetrics
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    hideKeyboardAndUnfocus()
                    initX = lp.x
                    initY = lp.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    lp.x = initX + dx
                    lp.y = (initY + dy).coerceIn(
                        (24 * dm.density).toInt(),
                        (dm.heightPixels - 120 * dm.density).toInt()
                    )
                    panelY = lp.y
                    runCatching { windowManager.updateViewLayout(rootView, lp) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val stashThreshold = (48 * dm.density).toInt()
                    when {
                        // Dragged off left edge -> stash to left side
                        lp.x < -stashThreshold -> stashToEdge(left = true)
                        // Dragged off right edge -> stash to right side
                        lp.x + panelWidthPx > dm.widthPixels + stashThreshold -> stashToEdge(left = false)
                        else -> {
                            // Keep safely on screen
                            val maxX = (dm.widthPixels - panelWidthPx).coerceAtLeast(0)
                            lp.x = lp.x.coerceIn(0, maxX)
                            panelX = lp.x
                            runCatching { windowManager.updateViewLayout(rootView, lp) }
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachResizeListener(handle: View) {
        var startWidth = 0
        var startRawX = 0f

        handle.setOnTouchListener { _, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            val dm = resources.displayMetrics
            val minW = (205 * dm.density).toInt()
            val maxW = (dm.widthPixels * 0.96f).toInt()
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    hideKeyboardAndUnfocus()
                    startWidth = panelWidthPx
                    startRawX = event.rawX
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startRawX).toInt()
                    val nextW = (startWidth + dx).coerceIn(minW, maxW)
                    panelWidthPx = nextW
                    lp.width = nextW
                    // Keep right edge inside screen
                    if (lp.x + nextW > dm.widthPixels) {
                        lp.x = (dm.widthPixels - nextW).coerceAtLeast(0)
                        panelX = lp.x
                    }
                    runCatching { windowManager.updateViewLayout(rootView, lp) }
                    true
                }
                else -> true
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachEdgeTabListener(tab: View) {
        var initY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false

        tab.setOnTouchListener { _, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            val dm = resources.displayMetrics
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initY = lp.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    lp.y = (initY + dy.toInt()).coerceIn(
                        (48 * dm.density).toInt(),
                        (dm.heightPixels - 140 * dm.density).toInt()
                    )
                    panelY = lp.y
                    runCatching { windowManager.updateViewLayout(rootView, lp) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val draggedIn = (stashedOnLeft && (event.rawX - downRawX) > 36 * dm.density) ||
                        (!stashedOnLeft && (downRawX - event.rawX) > 36 * dm.density)
                    if (!moved || draggedIn) {
                        unstash()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun stashToNearestEdge() {
        val lp = layoutParams ?: return
        val dm = resources.displayMetrics
        val centerX = lp.x + panelWidthPx / 2
        stashToEdge(left = centerX < dm.widthPixels / 2)
    }

    private fun stashToEdge(left: Boolean) {
        val lp = layoutParams ?: return
        val dm = resources.displayMetrics
        val tabW = (28 * dm.density).toInt()
        isStashed = true
        stashedOnLeft = left

        panelView?.visibility = View.GONE
        edgeTabView?.visibility = View.VISIBLE
        edgeTabView?.setBackgroundResource(
            if (left) R.drawable.bg_pip_tab_left else R.drawable.bg_pip_tab_right
        )
        tvEdgeArrow?.text = if (left) "›" else "‹"

        lp.width = tabW
        lp.x = if (left) 0 else (dm.widthPixels - tabW).coerceAtLeast(0)
        lp.y = panelY
        runCatching { windowManager.updateViewLayout(rootView, lp) }
    }

    private fun unstash() {
        val lp = layoutParams ?: return
        val dm = resources.displayMetrics
        isStashed = false

        edgeTabView?.visibility = View.GONE
        panelView?.visibility = View.VISIBLE

        lp.width = panelWidthPx
        val maxX = (dm.widthPixels - panelWidthPx).coerceAtLeast(0)
        lp.x = panelX.coerceIn(0, maxX)
        lp.y = panelY
        runCatching { windowManager.updateViewLayout(rootView, lp) }
    }

    private fun updateInputToggleUi() {
        inputSection?.visibility = if (isInputOpen) View.VISIBLE else View.GONE
        btnToggleInput?.text = if (isInputOpen) "접기" else "입력"
    }

    private fun setWindowFocusable(focusable: Boolean) {
        if (isFocusable == focusable) return
        val lp = layoutParams ?: return
        isFocusable = focusable
        lp.flags = if (focusable) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        runCatching { windowManager.updateViewLayout(rootView, lp) }
    }

    private fun hideKeyboardAndUnfocus() {
        etInput?.let { et ->
            getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(et.windowToken, 0)
            et.clearFocus()
        }
        setWindowFocusable(false)
    }

    private fun readClipboardText(): String = ClipboardHelper.readClipboard(this)

    private fun observeEngine() {
        scope.launch {
            engine.snapshot.collectLatest { snap ->
                renderSnapshot(snap)
            }
        }
    }

    private fun renderSnapshot(snap: EngineSnapshot) {
        val total = snap.totalFound
        val done = snap.completedCount + snap.skippedCount + snap.failedCount
        val pct = if (total > 0) ((done * 100) / total).coerceIn(0, 100) else 0

        tvPercent?.text = when {
            snap.isScanning && total <= 0 -> "스캔"
            snap.isRunning -> "$pct%"
            total > 0 -> "100%"
            else -> "대기"
        }

        tvEdgeBadge?.text = if (snap.isRunning && total > 0) "$pct%" else "X"

        tvStatus?.text = when {
            snap.isScanning && total <= 0 -> snap.statusText.ifBlank { "스캔 중…" }
            snap.isRunning -> "$done / $total 개 다운로드 중"
            total > 0 -> "완료 ${snap.completedCount} · 중복 ${snap.skippedCount}" +
                (if (snap.failedCount > 0) " · 실패 ${snap.failedCount}" else "")
            else -> "링크 붙여넣기로 바로 시작"
        }

        progressBar?.apply {
            isIndeterminate = snap.isScanning && total <= 0
            if (!isIndeterminate) {
                max = 100
                progress = when {
                    snap.isRunning -> pct
                    total > 0 -> 100
                    else -> 0
                }
            }
        }
        btnStop?.visibility = if (snap.isRunning) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        isRunningFlow.value = false
        scope.cancel()
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_OPEN = "com.xdrop.downloader.pip.OPEN"
        const val ACTION_CLOSE = "com.xdrop.downloader.pip.CLOSE"
        const val EXTRA_EXPAND = "extra_expand"
        private const val NOTIF_ID = 2001

        val isRunningFlow = MutableStateFlow(false)

        fun start(context: Context, expand: Boolean = true) {
            val intent = Intent(context, FloatingPipService::class.java).apply {
                action = ACTION_OPEN
                putExtra(EXTRA_EXPAND, expand)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingPipService::class.java))
        }
    }
}
