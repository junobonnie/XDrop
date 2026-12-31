package com.xdrop.downloader.ui

import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.xdrop.downloader.R
import com.xdrop.downloader.core.ClipboardHelper
import com.xdrop.downloader.core.DownloadEngine
import com.xdrop.downloader.core.LinkParser
import com.xdrop.downloader.data.LinkType
import com.xdrop.downloader.databinding.ActivityQuickLinkInputBinding

/**
 * Translucent floating link-input dialog launched directly from the native PiP window
 * so users can paste or type multiple X links without leaving their current app or exiting PiP.
 */
class QuickLinkInputActivity : AppCompatActivity() {

    private lateinit var b: ActivityQuickLinkInputBinding
    private lateinit var engine: DownloadEngine

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityQuickLinkInputBinding.inflate(layoutInflater)
        setContentView(b.root)
        engine = DownloadEngine.get(this)

        b.quickInputBackdrop.setOnClickListener { closeQuietly() }
        b.btnQuickClose.setOnClickListener { closeQuietly() }

        b.etQuickLinks.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateDetected(s?.toString().orEmpty())
            }
        })

        b.btnQuickPaste.setOnClickListener {
            val clip = readClipboard()
            if (clip.isBlank()) {
                Toast.makeText(this, "클립보드가 비어 있습니다.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ClipboardHelper.insertWithNewline(b.etQuickLinks, clip)
        }

        b.btnQuickClear.setOnClickListener {
            b.etQuickLinks.setText("")
        }

        b.btnQuickDownload.setOnClickListener {
            val raw = b.etQuickLinks.text?.toString().orEmpty()
            if (raw.isBlank()) {
                val clip = readClipboard()
                if (clip.isNotBlank() && LinkParser.extractLinks(clip).isNotEmpty()) {
                    startDownloadAndClose(clip)
                    return@setOnClickListener
                }
                Toast.makeText(this, "링크를 입력하거나 붙여넣어 주세요.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startDownloadAndClose(raw)
        }

        // Open keyboard right away so user can type or paste from keyboard bar immediately
        b.etQuickLinks.requestFocus()
        b.etQuickLinks.postDelayed({
            getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(b.etQuickLinks, InputMethodManager.SHOW_IMPLICIT)
        }, 120L)
    }

    private fun startDownloadAndClose(raw: String) {
        val parsed = engine.enqueueFromText(raw)
        if (parsed.isEmpty()) {
            Toast.makeText(this, "유효한 X 링크를 찾지 못했습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "${parsed.size}개 링크 최고화질 다운로드 시작!", Toast.LENGTH_SHORT).show()
        closeQuietly()
    }

    private fun updateDetected(text: String) {
        val links = LinkParser.extractLinks(text)
        if (links.isEmpty()) {
            b.tvQuickDetected.text = "여러 링크를 줄바꿈·공백으로 한 번에 넣을 수 있습니다"
            b.tvQuickDetected.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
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
        b.tvQuickDetected.text = "감지됨 ${links.size}개 · ${parts.joinToString(" · ")}"
        b.tvQuickDetected.setTextColor(ContextCompat.getColor(this, R.color.accent_blue))
    }

    private fun readClipboard(): String = ClipboardHelper.readClipboard(this)

    private fun closeQuietly() {
        getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(b.etQuickLinks.windowToken, 0)
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
