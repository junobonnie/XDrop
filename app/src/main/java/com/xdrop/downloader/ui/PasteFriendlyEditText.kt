package com.xdrop.downloader.ui

import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.view.ContentInfoCompat
import androidx.core.view.ViewCompat
import com.xdrop.downloader.core.ClipboardHelper

/**
 * EditText hardened for Samsung Keyboard / One UI clipboard history pasting.
 * Handles all known Android paste delivery mechanisms:
 *  - InputConnection.commitText / setComposingText
 *  - onTextContextMenuItem(paste / pasteAsPlainText)
 *  - InputConnection.performContextMenuAction(paste / pasteAsPlainText)
 *  - InputConnection.commitContent (linkUri & content:// text streams)
 *  - InputConnection.performPrivateCommand (Samsung-specific URL bundles)
 *  - ViewCompat.OnReceiveContentListener (wildcard MIME types)
 *  - Focused ClipboardManager.OnPrimaryClipChangedListener fallback when IME updates
 *    the primary clip during a clipboard-history tap without delivering text.
 */
class PasteFriendlyEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var clipboardManager: ClipboardManager? = null
    private var listenerRegistered = false

    private var lastTextChangeAt = 0L
    private var lastCopyOrCutAt = 0L
    private var pendingClipRunnable: Runnable? = null

    private val clipChangedListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!isAttachedToWindow || !isFocused || !hasWindowFocus()) return@OnPrimaryClipChangedListener
        val now = SystemClock.uptimeMillis()
        if (now - lastCopyOrCutAt < 900L) return@OnPrimaryClipChangedListener

        val eventTime = now
        pendingClipRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (!isAttachedToWindow || !isFocused || !hasWindowFocus()) return@Runnable
            // If text arrived via any normal IME path right after the clip changed, do not double-insert.
            if (lastTextChangeAt >= eventTime - 80L) return@Runnable
            if (SystemClock.uptimeMillis() - lastCopyOrCutAt < 900L) return@Runnable

            val clipText = ClipboardHelper.readClipboard(context)
            if (clipText.isNotBlank()) {
                markTextInserted()
                ClipboardHelper.insertWithNewline(this, clipText)
            }
        }
        pendingClipRunnable = r
        mainHandler.postDelayed(r, 180L)
    }

    init {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (count > 0) {
                    lastTextChangeAt = SystemClock.uptimeMillis()
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        // Android's OnReceiveContentListener forbids MIME types starting with "*/" (e.g. "*/*"),
        // so list explicit type prefixes covering plain text, HTML, URIs, and custom app payloads.
        ViewCompat.setOnReceiveContentListener(
            this,
            ACCEPTED_MIME_TYPES
        ) { _, payload ->
            val split = payload.partition { item ->
                item.text != null || item.uri != null || item.htmlText != null || item.intent != null
            }
            val accepted: ContentInfoCompat? = split.first
            val remaining: ContentInfoCompat? = split.second

            if (accepted != null) {
                val incoming = ClipboardHelper.extractTextFromClip(context, accepted.clip)
                if (incoming.isNotBlank()) {
                    markTextInserted()
                    ClipboardHelper.insertWithNewline(this, incoming)
                    return@setOnReceiveContentListener remaining
                }
            }
            payload
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!listenerRegistered) {
            clipboardManager = context.getSystemService(ClipboardManager::class.java)
            runCatching {
                clipboardManager?.addPrimaryClipChangedListener(clipChangedListener)
                listenerRegistered = true
            }
        }
    }

    override fun onDetachedFromWindow() {
        pendingClipRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingClipRunnable = null
        if (listenerRegistered) {
            runCatching {
                clipboardManager?.removePrimaryClipChangedListener(clipChangedListener)
            }
            listenerRegistered = false
        }
        super.onDetachedFromWindow()
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        when (id) {
            android.R.id.copy, android.R.id.cut -> {
                lastCopyOrCutAt = SystemClock.uptimeMillis()
                return super.onTextContextMenuItem(id)
            }
            android.R.id.paste, android.R.id.pasteAsPlainText -> {
                val clipText = ClipboardHelper.readClipboard(context)
                if (clipText.isNotBlank()) {
                    markTextInserted()
                    ClipboardHelper.insertWithNewline(this, clipText)
                    return true
                }
            }
        }
        return super.onTextContextMenuItem(id)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, true) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) markTextInserted()
                return super.commitText(text, newCursorPosition)
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) markTextInserted()
                return super.setComposingText(text, newCursorPosition)
            }

            override fun performContextMenuAction(id: Int): Boolean {
                if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                    val clipText = ClipboardHelper.readClipboard(context)
                    if (clipText.isNotBlank()) {
                        markTextInserted()
                        post { ClipboardHelper.insertWithNewline(this@PasteFriendlyEditText, clipText) }
                        return true
                    }
                }
                return super.performContextMenuAction(id)
            }

            override fun commitContent(
                inputContentInfo: InputContentInfo,
                flags: Int,
                opts: Bundle?
            ): Boolean {
                val needsPermission =
                    (flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0
                if (needsPermission) {
                    runCatching { inputContentInfo.requestPermission() }
                }
                val fromLink = inputContentInfo.linkUri?.toString()
                    ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                val fromStream = ClipboardHelper.readTextFromUri(context, inputContentInfo.contentUri)
                val resolved = fromLink ?: fromStream.takeIf { it.isNotBlank() }
                if (needsPermission) {
                    runCatching { inputContentInfo.releasePermission() }
                }
                if (!resolved.isNullOrBlank()) {
                    markTextInserted()
                    post { ClipboardHelper.insertWithNewline(this@PasteFriendlyEditText, resolved) }
                    return true
                }
                return super.commitContent(inputContentInfo, flags, opts)
            }

            override fun performPrivateCommand(action: String?, data: Bundle?): Boolean {
                val extracted = ClipboardHelper.extractUrlOrTextFromBundle(data)
                if (extracted.isNotBlank()) {
                    markTextInserted()
                    post { ClipboardHelper.insertWithNewline(this@PasteFriendlyEditText, extracted) }
                    return true
                }
                return super.performPrivateCommand(action, data)
            }
        }
    }

    private fun markTextInserted() {
        lastTextChangeAt = SystemClock.uptimeMillis()
    }

    companion object {
        val ACCEPTED_MIME_TYPES = arrayOf(
            "text/*",
            "text/plain",
            "text/html",
            "text/uri-list",
            "application/*"
        )
    }
}
