package com.xdrop.downloader.ui

import android.app.Activity
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.xdrop.downloader.core.DownloadEngine

/**
 * Tiny translucent activity launched solely when the user taps the
 * "클립보드 받기" RemoteAction inside Android's native PiP window,
 * so Android 10-15 grants temporary window focus to read the clipboard.
 */
class ClipboardPasteActivity : Activity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        val clipText = com.xdrop.downloader.core.ClipboardHelper.readClipboard(this)

        if (clipText.isBlank()) {
            Toast.makeText(this, "클립보드가 비어 있습니다.", Toast.LENGTH_SHORT).show()
        } else {
            val parsed = DownloadEngine.get(this).enqueueFromText(clipText)
            if (parsed.isEmpty()) {
                Toast.makeText(this, "클립보드에서 X 링크를 찾지 못했습니다.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "${parsed.size}개 링크 최고화질 다운로드 시작!", Toast.LENGTH_SHORT).show()
            }
        }
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
