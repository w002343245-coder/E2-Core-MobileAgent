package com.agent.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

enum class AttachmentKind {
    IMAGE,
    DOCUMENT
}

data class ChatAttachment(
    val id: String = UUID.randomUUID().toString(),
    val kind: AttachmentKind,
    val displayName: String,
    val mimeType: String,
    val localPath: String = "",
    val extractedText: String = ""
)

/**
 * Zero-bloat multimodal attachment processor:
 * - Image / Camera Exif rotation + downscaling (max 1280px, JPEG 80%) stored on disk (never Base64 in SQLite)
 * - Native Android `PdfRenderer` PDF page rasterization for Vision models (0 KB third-party SDK)
 * - Plain-text / Markdown / Code / CSV / JSON streaming extraction
 */
object AttachmentHelper {

    private const val MAX_IMAGE_DIM = 1280
    private const val JPEG_QUALITY = 80
    private const val MAX_DOC_CHARS = 20_000
    private const val MAX_PDF_PAGES = 4

    fun serializeList(items: List<ChatAttachment>): String {
        if (items.isEmpty()) return ""
        val arr = JSONArray()
        for (a in items) {
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("kind", a.kind.name)
                    .put("displayName", a.displayName)
                    .put("mimeType", a.mimeType)
                    .put("localPath", a.localPath)
                    .put("extractedText", a.extractedText)
            )
        }
        return arr.toString()
    }

    fun deserializeList(rawJson: String): List<ChatAttachment> {
        if (rawJson.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(rawJson)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val kind = runCatching { AttachmentKind.valueOf(o.optString("kind", "DOCUMENT")) }
                    .getOrDefault(AttachmentKind.DOCUMENT)
                ChatAttachment(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    kind = kind,
                    displayName = o.optString("displayName", "attachment"),
                    mimeType = o.optString("mimeType", "application/octet-stream"),
                    localPath = o.optString("localPath", ""),
                    extractedText = o.optString("extractedText", "")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun importCapturedBitmap(context: Context, bitmap: Bitmap): ChatAttachment {
        val scaled = scaleDownBitmap(bitmap, MAX_IMAGE_DIM)
        val outFile = createAttachmentFile(context, "cam", "jpg")
        FileOutputStream(outFile).use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        }
        if (scaled !== bitmap) scaled.recycle()
        return ChatAttachment(
            kind = AttachmentKind.IMAGE,
            displayName = outFile.name,
            mimeType = "image/jpeg",
            localPath = outFile.absolutePath
        )
    }

    fun importFromUri(context: Context, uri: Uri): List<ChatAttachment> {
        val resolver = context.contentResolver
        val fileName = resolveDisplayName(context, uri)
        val mime = resolver.getType(uri)?.lowercase().orEmpty()
        val lowerName = fileName.lowercase()

        // 1. Image attachment
        if (mime.startsWith("image/") ||
            lowerName.endsWith(".jpg") ||
            lowerName.endsWith(".jpeg") ||
            lowerName.endsWith(".png") ||
            lowerName.endsWith(".webp") ||
            lowerName.endsWith(".bmp")
        ) {
            return listOf(importImageUri(context, uri, fileName))
        }

        // 2. PDF attachment -> render up to 4 crisp pages via Android native PdfRenderer
        if (mime == "application/pdf" || lowerName.endsWith(".pdf")) {
            return importPdfAsVisionPages(context, uri, fileName)
        }

        // 3. Text / Code / Data document
        val rawText = resolver.openInputStream(uri)?.use { input ->
            val reader = input.bufferedReader(Charsets.UTF_8)
            val buf = CharArray(MAX_DOC_CHARS + 1)
            val readCount = reader.read(buf)
            if (readCount <= 0) "" else String(buf, 0, readCount)
        } ?: throw IllegalArgumentException("无法读取所选文档")

        if (rawText.isBlank()) {
            throw IllegalArgumentException("文档内容为空或为不支持的二进制格式")
        }

        val finalExtract = if (rawText.length > MAX_DOC_CHARS) {
            rawText.take(MAX_DOC_CHARS) + "\n...(文档较长，已自动截取前 $MAX_DOC_CHARS 字)"
        } else {
            rawText
        }

        return listOf(
            ChatAttachment(
                kind = AttachmentKind.DOCUMENT,
                displayName = fileName,
                mimeType = mime.ifBlank { "text/plain" },
                extractedText = finalExtract
            )
        )
    }

    private fun importImageUri(context: Context, uri: Uri, displayName: String): ChatAttachment {
        val resolver = context.contentResolver
        val rotationDeg = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        }.getOrDefault(0f)

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, boundsOpts) }
        val srcW = boundsOpts.outWidth.coerceAtLeast(1)
        val srcH = boundsOpts.outHeight.coerceAtLeast(1)

        var sampleSize = 1
        while (max(srcW / sampleSize, srcH / sampleSize) > MAX_IMAGE_DIM * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: throw IllegalArgumentException("无法解码图片: $displayName")

        val rotated = if (rotationDeg != 0f) {
            val m = Matrix().apply { postRotate(rotationDeg) }
            val r = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            if (r !== decoded) decoded.recycle()
            r
        } else {
            decoded
        }

        val scaled = scaleDownBitmap(rotated, MAX_IMAGE_DIM)
        if (scaled !== rotated) rotated.recycle()

        val outFile = createAttachmentFile(context, "img", "jpg")
        FileOutputStream(outFile).use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        }
        scaled.recycle()

        return ChatAttachment(
            kind = AttachmentKind.IMAGE,
            displayName = displayName,
            mimeType = "image/jpeg",
            localPath = outFile.absolutePath
        )
    }

    private fun importPdfAsVisionPages(context: Context, uri: Uri, fileName: String): List<ChatAttachment> {
        val tmpPdf = File(context.cacheDir, "tmp_${System.nanoTime()}.pdf")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmpPdf).use { out -> input.copyTo(out) }
            } ?: throw IllegalArgumentException("无法打开 PDF 文件")

            val results = ArrayList<ChatAttachment>()
            ParcelFileDescriptor.open(tmpPdf, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val totalPages = renderer.pageCount
                    if (totalPages <= 0) throw IllegalArgumentException("PDF 页数为 0")
                    val renderCount = minOf(totalPages, MAX_PDF_PAGES)
                    for (pIdx in 0 until renderCount) {
                        renderer.openPage(pIdx).use { page ->
                            val ratio = minOf(
                                MAX_IMAGE_DIM.toFloat() / page.width.coerceAtLeast(1),
                                MAX_IMAGE_DIM.toFloat() / page.height.coerceAtLeast(1),
                                2.0f
                            )
                            val w = (page.width * ratio).roundToInt().coerceAtLeast(1)
                            val h = (page.height * ratio).roundToInt().coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            Canvas(bmp).drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                            val outFile = createAttachmentFile(context, "pdf_p${pIdx + 1}", "jpg")
                            FileOutputStream(outFile).use { out ->
                                bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
                            }
                            bmp.recycle()

                            results.add(
                                ChatAttachment(
                                    kind = AttachmentKind.IMAGE,
                                    displayName = "$fileName (P${pIdx + 1}/$totalPages)",
                                    mimeType = "image/jpeg",
                                    localPath = outFile.absolutePath
                                )
                            )
                        }
                    }
                }
            }
            return results
        } finally {
            runCatching { tmpPdf.delete() }
        }
    }

    fun encodeImageToDataUrl(localPath: String): String? {
        if (localPath.isBlank()) return null
        val f = File(localPath)
        if (!f.exists() || !f.isFile) return null
        return runCatching {
            val bytes = f.readBytes()
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            "data:image/jpeg;base64,$b64"
        }.getOrNull()
    }

    fun loadThumbnailBitmap(localPath: String, maxDim: Int = 360): Bitmap? {
        if (localPath.isBlank()) return null
        val f = File(localPath)
        if (!f.exists()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, bounds)
            var sample = 1
            while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(f.absolutePath, opts)
        }.getOrNull()
    }

    private fun scaleDownBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = max(w, h)
        if (longest <= maxDim) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        val nw = (w * ratio).roundToInt().coerceAtLeast(1)
        val nh = (h * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    private fun createAttachmentFile(context: Context, prefix: String, ext: String): File {
        val dir = File(context.filesDir, "attachments")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "${prefix}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$ext")
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "attachment"
    }
}
