package com.xdrop.downloader.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.widget.EditText
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Shared clipboard helper ensuring reliable paste from Samsung Keyboard clipboard history,
 * multi-item clips, plain text, HTML clips, content:// URIs, and Intent clips.
 */
object ClipboardHelper {

    fun readClipboard(context: Context): String {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return ""
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return ""
        return extractTextFromClip(context, clip)
    }

    fun extractTextFromClip(context: Context, clip: ClipData): String {
        if (clip.itemCount == 0) return ""
        val parts = ArrayList<String>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            val text = extractFromClipItem(context, item)
            if (text.isNotBlank()) {
                parts.add(text.trim())
            }
        }
        return parts.joinToString("\n")
    }

    private fun extractFromClipItem(context: Context, item: ClipData.Item): String {
        item.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

        item.htmlText?.takeIf { it.isNotBlank() }?.let { html ->
            val extracted = extractTextFromHtml(html)
            if (extracted.isNotBlank()) return extracted
        }

        item.uri?.let { uri ->
            val fromUri = readTextFromUri(context, uri)
            if (fromUri.isNotBlank()) return fromUri
        }

        item.intent?.let { intent ->
            intent.dataString?.takeIf { it.startsWith("http", ignoreCase = true) }?.let { return it }
            intent.getStringExtra(android.content.Intent.EXTRA_TEXT)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return it }
        }

        return runCatching { item.coerceToText(context)?.toString()?.trim() }
            .getOrNull()
            .orEmpty()
    }

    fun readTextFromUri(context: Context, uri: Uri): String {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "http" || scheme == "https") {
            return uri.toString()
        }
        if (scheme == "content") {
            return runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
                    val sb = StringBuilder()
                    var total = 0
                    val buf = CharArray(1024)
                    while (total < 16_384) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                        total += n
                    }
                    sb.toString().trim()
                }.orEmpty()
            }.getOrDefault("")
        }
        return ""
    }

    internal fun extractTextFromHtml(html: String): String {
        val hrefMatch = HREF_REGEX.find(html)
        if (hrefMatch != null) {
            val href = decodeBasicEntities(hrefMatch.groupValues[1]).trim()
            if (href.startsWith("http://", true) || href.startsWith("https://", true)) {
                return href
            }
        }
        val stripped = TAG_REGEX.replace(html, " ")
            .let { decodeBasicEntities(it) }
            .replace(Regex("""\s+"""), " ")
            .trim()
        return stripped
    }

    @Suppress("DEPRECATION")
    internal fun extractUrlOrTextFromBundle(data: Bundle?): String {
        if (data == null || data.isEmpty) return ""
        for (key in data.keySet()) {
            val value = data.get(key) ?: continue
            val str = when (value) {
                is CharSequence -> value.toString().trim()
                is Uri -> value.toString().trim()
                is Bundle -> extractUrlOrTextFromBundle(value)
                else -> ""
            }
            if (str.isNotBlank() &&
                (str.contains("http://", true) ||
                    str.contains("https://", true) ||
                    str.contains("x.com/", true) ||
                    str.contains("twitter.com/", true))
            ) {
                return str
            }
        }
        return ""
    }

    fun insertWithNewline(editText: EditText, textToInsert: String) {
        val clean = textToInsert.trim()
        if (clean.isEmpty()) return
        val editable = editText.text ?: return
        val start = editText.selectionStart.coerceAtLeast(0).coerceAtMost(editable.length)
        val end = editText.selectionEnd.coerceAtLeast(start).coerceAtMost(editable.length)

        val before = editable.subSequence(0, start)
        val needsLeadingNewline = before.isNotEmpty() && !before.last().isWhitespace()
        val payload = if (needsLeadingNewline) "\n$clean" else clean
        editable.replace(start, end, payload)
        val newCursor = (start + payload.length).coerceAtMost(editable.length)
        editText.setSelection(newCursor)
    }

    private fun decodeBasicEntities(s: String): String {
        return s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
    }

    private val HREF_REGEX = Regex("""href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val TAG_REGEX = Regex("""<[^>]+>""")
}
