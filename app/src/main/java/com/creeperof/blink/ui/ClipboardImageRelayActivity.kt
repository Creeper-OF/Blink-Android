package com.creeperof.blink.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.widget.Toast
import androidx.core.content.FileProvider
import com.creeperof.blink.service.ClipboardSyncManager
import java.io.File

/**
 * Zero-UI translucent trampoline-safe Activity (compliant with Android 12–15 notification
 * trampoline rules) launched directly from incoming clipboard notifications via
 * `PendingIntent.getActivity(...)`. Immediately pops the system "Share to / Open with" chooser
 * sheet on top of the current foreground app without bringing Blink's main window forward.
 */
class ClipboardImageRelayActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleAction(intent)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun handleAction(incoming: Intent?) {
        if (incoming == null) return
        when (incoming.getStringExtra(EXTRA_MODE)) {
            MODE_IMAGE_SAVE_GALLERY -> {
                val path = incoming.getStringExtra(EXTRA_IMAGE_PATH).orEmpty()
                val saved = if (path.isNotBlank()) {
                    ClipboardSyncManager.saveClipboardImageToGallery(this, File(path))
                } else {
                    null
                }
                Toast.makeText(
                    this,
                    if (saved != null) "已保存至相册 Pictures/Blink/${saved.name}" else "暂存图片已过期或不存在",
                    Toast.LENGTH_SHORT
                ).show()
            }

            MODE_IMAGE_OPEN_ONLY -> {
                val file = incoming.getStringExtra(EXTRA_IMAGE_PATH)?.let { File(it) }?.takeIf { it.isFile }
                if (file == null) {
                    Toast.makeText(this, "暂存图片已过期或不存在", Toast.LENGTH_SHORT).show()
                    return
                }
                val uri = runCatching {
                    FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                }.getOrNull() ?: return
                val mime = incoming.getStringExtra(EXTRA_IMAGE_MIME)?.takeIf { it.startsWith("image/") }
                    ?: mimeForExt(file.extension)
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    clipData = ClipData.newRawUri("Blink Image", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val chooser = Intent.createChooser(viewIntent, "选择打开图片的软件").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { startActivity(chooser) }.onFailure {
                    Toast.makeText(this, "未找到可打开图片的应用", Toast.LENGTH_SHORT).show()
                }
            }

            MODE_TEXT_CHOOSER -> {
                val text = incoming.getStringExtra(EXTRA_TEXT_CONTENT).orEmpty()
                if (text.isNotEmpty()) {
                    runCatching {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Blink Clipboard", text))
                    }
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    val chooser = Intent.createChooser(sendIntent, "已写入剪贴板 · 选择要发送到的应用").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { startActivity(chooser) }
                }
            }

            else -> {
                // Default MODE_IMAGE_SHARE_OR_OPEN: combined Share To + Open With system sheet
                val file = incoming.getStringExtra(EXTRA_IMAGE_PATH)?.let { File(it) }?.takeIf { it.isFile }
                if (file == null) {
                    Toast.makeText(this, "暂存图片已过期或不存在", Toast.LENGTH_SHORT).show()
                    return
                }
                val uri = runCatching {
                    FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                }.getOrNull() ?: return
                val mime = incoming.getStringExtra(EXTRA_IMAGE_MIME)?.takeIf { it.startsWith("image/") }
                    ?: mimeForExt(file.extension)

                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("Blink Image", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    clipData = ClipData.newRawUri("Blink Image", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(sendIntent, "选择分享到或使用什么软件打开").apply {
                    putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf<Parcelable>(viewIntent))
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { startActivity(chooser) }.onFailure {
                    Toast.makeText(this, "无法调起分享面板", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun mimeForExt(ext: String): String = when (ext.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "image/png"
    }

    companion object {
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_IMAGE_PATH = "extra_image_path"
        const val EXTRA_IMAGE_MIME = "extra_image_mime"
        const val EXTRA_TEXT_CONTENT = "extra_text_content"

        const val MODE_IMAGE_SHARE_OR_OPEN = "image_share_or_open"
        const val MODE_IMAGE_OPEN_ONLY = "image_open_only"
        const val MODE_IMAGE_SAVE_GALLERY = "image_save_gallery"
        const val MODE_TEXT_CHOOSER = "text_chooser"
    }
}
