// GPT-6.3 ASTRA [E2-V2-WORKSPACE]
// Module: Workspace
// Purpose: WorkspaceV2 task artifact support
// Change: Added
package com.agent.lite

import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.webkit.MimeTypeMap
import com.e2core.workspace.*
import kotlinx.coroutines.*
import org.json.*
import java.io.*
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

internal fun artifactMime(path: String) = when(val ext = path.substringAfterLast('.').lowercase()) {
    "md" -> "text/markdown"
    "csv" -> "text/csv"
    "json" -> "application/json"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

object WorkspaceV2 {
    fun scopeName(taskId: Long): String = if (taskId >= 0L) taskId.toString() else "session_${-taskId}"

    fun hasFiles(context: Context, taskId: Long): Boolean =
        runCatching { Workspace(context.filesDir, scopeName(taskId)).list().isNotEmpty() }.getOrDefault(false)

    val tools = mapOf(
        "file_write" to "New output/name.ext path, content string. txt/md/json/csv/html/pdf/docx/xlsx (tab separated rows). Optional JSON schema (type,required,properties,items,minItems,enum).",
        "generate_pdf" to "Generate formatted PDF report (supports Markdown headings, bullets & pagination) at path (e.g. output/report.pdf) with content and optional title.",
        "generate_spreadsheet" to "Generate formatted Excel .xlsx spreadsheet (bold header & auto column widths) at path (e.g. output/data.xlsx) from TSV or CSV content and optional title.",
        "generate_document" to "Generate formatted Word .docx document (supports Markdown headings, bold & bullets) at path (e.g. output/doc.docx) with content and optional title.",
        "file_append" to "path, content (UTF-8 text)",
        "file_read" to "path, optional offset and size in bytes (max 65536)",
        "file_list" to "List task paths",
        "file_search" to "query substring in filename",
        "file_info" to "path metadata and SHA256",
        "file_exists" to "path",
        "file_copy" to "path, to (new task path)",
        "file_move" to "path, to (both under output/, new destination only)",
        "file_delete" to "path; requires user action in Files",
        "file_export" to "path; requires user action in Files",
        "file_share" to "path; requires user action in Files",
        "workspace_list_artifacts" to "List task outputs",
        "file_zip" to "paths array, to (output/archive.zip)",
        "file_unzip" to "path, to (output/folder)"
    )

    private fun normalizeOutputPath(rawPath: String, requiredExt: String): String {
        val clean = rawPath.trim().removePrefix("/")
        val withFolder = if (clean.startsWith("output/")) clean else "output/$clean"
        return if (withFolder.lowercase().endsWith(".$requiredExt")) withFolder else "$withFolder.$requiredExt"
    }

    private fun normalizeTsv(content: String): String {
        if ('\t' in content) return content
        // Parse standard CSV rows (respecting quoted commas) into tab-separated cells
        return content.lines().filter { it.isNotEmpty() }.joinToString("\n") { line ->
            val cells = ArrayList<String>()
            val cur = StringBuilder()
            var inQuotes = false
            var i = 0
            while (i < line.length) {
                val ch = line[i]
                when {
                    ch == '"' -> {
                        if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                            cur.append('"')
                            i++
                        } else {
                            inQuotes = !inQuotes
                        }
                    }
                    ch == ',' && !inQuotes -> {
                        cells.add(cur.toString().trim())
                        cur.setLength(0)
                    }
                    else -> cur.append(ch)
                }
                i++
            }
            cells.add(cur.toString().trim())
            cells.joinToString("\t")
        }
    }

    suspend fun run(context: Context,taskId: Long,name: String,args: JSONObject): String = runInterruptible(Dispatchers.IO) {
        try {
            val w = Workspace(context.filesDir, scopeName(taskId))
            val path = args.optString("path")
            when(name) {
                "file_list","workspace_list_artifacts","file_search" -> JSONArray(w.list().filter {
                    when(name) {
                        "file_search" -> it.contains(args.getString("query"),true)
                        "workspace_list_artifacts" -> it.startsWith("output/")
                        else -> true
                    }
                }).toString()
                "file_exists" -> (path in w.list()).toString()
                "file_info" -> {
                    val file = w.existing(path)
                    JSONObject().put("path",path).put("taskId",taskId).put("mime",artifactMime(path))
                        .put("created",Files.readAttributes(file.toPath(),BasicFileAttributes::class.java).creationTime().toMillis())
                        .put("modified",file.lastModified()).put("bytes",file.length()).put("sha256",w.hash(path)).toString()
                }
                "file_read" -> JSONObject().put("untrusted_file",w.read(path,args.optLong("offset",0L),args.optInt("size",16384))).toString()
                "file_copy","file_move" -> {
                    val to = args.getString("to")
                    w.transfer(path,to,name == "file_move")
                    to
                }
                "generate_pdf" -> {
                    val target = normalizeOutputPath(args.optString("path", "output/report.pdf"), "pdf")
                    val content = args.getString("content")
                    val title = args.optString("title").trim()
                    w.write(target, false) { out -> pdf(out, content, title) }
                    target
                }
                "generate_spreadsheet" -> {
                    val target = normalizeOutputPath(args.optString("path", "output/table.xlsx"), "xlsx")
                    val content = normalizeTsv(args.getString("content"))
                    val title = args.optString("title", "Data").trim().ifBlank { "Data" }
                    w.write(target, false) { out -> office(out, content, sheet = true, title = title) }
                    target
                }
                "generate_document" -> {
                    val target = normalizeOutputPath(args.optString("path", "output/document.docx"), "docx")
                    val content = args.getString("content")
                    val title = args.optString("title").trim()
                    w.write(target, false) { out -> office(out, content, sheet = false, title = title) }
                    target
                }
                "file_write","file_append" -> {
                    val content = args.getString("content")
                    val ext = path.substringAfterLast('.').lowercase()
                    val append = name == "file_append"
                    if(ext=="json") require(com.e2core.verification.api.JsonAcceptance.validate(content,args.optJSONObject("schema"))) {
                        "Invalid JSON or schema mismatch"
                    }
                    if (append) require(!path.startsWith("input/") && ext in setOf("txt","md","csv","html","log","jsonl"))
                    w.write(path,append) { out ->
                        when (ext) {
                            "pdf" -> pdf(out, content, args.optString("title").trim())
                            "docx","xlsx" -> office(
                                out,
                                if (ext == "xlsx") normalizeTsv(content) else content,
                                ext == "xlsx",
                                args.optString("title", "Data").trim().ifBlank { "Data" }
                            )
                            "txt","md","csv","html","log","jsonl","json" -> out.write(content.toByteArray())
                            else -> error("Unsupported text format")
                        }
                    }
                    path
                }
                "file_zip" -> {
                    val paths = args.getJSONArray("paths")
                    val to = args.getString("to")
                    w.compress(List(paths.length()) { paths.getString(it) },to)
                    to
                }
                "file_unzip" -> w.unpack(path,args.getString("to")).toString()
                "file_export","file_share","file_delete" -> {
                    w.existing(path)
                    V2Store(context).put("file_request",taskId,path,name)
                    "Error: User action required in task Files: $name $path"
                }
                else -> error("Unknown workspace tool")
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { "Error: ${e.javaClass.simpleName} ${e.message?.replace(context.filesDir.path,"private")}" }
    }

    private data class PdfRow(val text: String, val size: Float, val bold: Boolean, val indent: Float, val topGap: Float, val isRule: Boolean = false)

    private fun pdf(out: OutputStream, text: String, title: String = "") {
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11.5f; color = android.graphics.Color.rgb(30, 35, 42) }
        val boldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true; color = android.graphics.Color.rgb(18, 22, 28) }
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(210, 215, 222); strokeWidth = 1f }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9.5f; color = android.graphics.Color.rgb(130, 136, 145) }

        val rows = ArrayList<PdfRow>()
        fun wrapAndAdd(raw: String, size: Float, bold: Boolean, indent: Float = 0f, firstGap: Float = 0f) {
            val clean = raw.replace("**", "")
            val p = (if (bold) boldPaint else basePaint).apply { textSize = size }
            val maxW = (515f - indent).coerceAtLeast(200f)
            if (clean.isEmpty()) {
                rows.add(PdfRow("", size, false, 0f, 6f))
                return
            }
            var i = 0
            var first = true
            while (i < clean.length) {
                val count = p.breakText(clean, i, clean.length, true, maxW, null).coerceAtLeast(1)
                val end = minOf(i + count, clean.length)
                rows.add(PdfRow(clean.substring(i, end), size, bold, indent, if (first) firstGap else 0f))
                first = false
                i = end
            }
        }

        if (title.isNotBlank() && !text.trimStart().startsWith("#")) {
            wrapAndAdd(title, 18f, true, 0f, 4f)
            rows.add(PdfRow("", 10f, false, 0f, 4f, isRule = true))
        }
        for (line in text.lines()) {
            val trimmed = line.trimStart()
            when {
                trimmed == "---" || trimmed == "***" -> rows.add(PdfRow("", 10f, false, 0f, 6f, isRule = true))
                trimmed.startsWith("### ") -> wrapAndAdd(trimmed.removePrefix("### "), 13.5f, true, 0f, 8f)
                trimmed.startsWith("## ") -> wrapAndAdd(trimmed.removePrefix("## "), 15f, true, 0f, 10f)
                trimmed.startsWith("# ") -> wrapAndAdd(trimmed.removePrefix("# "), 17.5f, true, 0f, 12f)
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> wrapAndAdd("• " + trimmed.drop(2), 11.5f, false, 12f, 2f)
                else -> wrapAndAdd(line, 11.5f, false, 0f, 0f)
            }
        }
        if (rows.isEmpty()) rows.add(PdfRow("", 11.5f, false, 0f, 0f))

        // Paginate dynamically based on vertical height (page height 842pt, content y in 48..790)
        val pages = ArrayList<List<PdfRow>>()
        var current = ArrayList<PdfRow>()
        var y = 48f
        for (r in rows) {
            val rowH = if (r.isRule) 12f else (r.size * 1.48f + r.topGap)
            if (y + rowH > 786f && current.isNotEmpty()) {
                pages.add(current)
                current = ArrayList()
                y = 48f
            }
            current.add(r)
            y += rowH
        }
        if (current.isNotEmpty()) pages.add(current)

        val nativeBytes = runCatching {
            val buf = ByteArrayOutputStream()
            val doc = PdfDocument()
            try {
                val totalPages = pages.size
                pages.forEachIndexed { pageIdx, pageRows ->
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, pageIdx + 1).create())
                    var finished = false
                    try {
                        var curY = 48f
                        for (r in pageRows) {
                            curY += r.topGap
                            if (r.isRule) {
                                curY += 6f
                                page.canvas.drawLine(40f, curY, 555f, curY, rulePaint)
                                curY += 6f
                            } else {
                                val p = (if (r.bold) boldPaint else basePaint).apply { textSize = r.size }
                                curY += r.size
                                if (r.text.isNotEmpty()) {
                                    page.canvas.drawText(r.text, 40f + r.indent, curY, p)
                                }
                                curY += r.size * 0.48f
                            }
                        }
                        val footer = "${pageIdx + 1} / $totalPages"
                        val fw = footerPaint.measureText(footer)
                        page.canvas.drawText(footer, (595f - fw) / 2f, 816f, footerPaint)
                        doc.finishPage(page)
                        finished = true
                    } finally {
                        if (!finished) runCatching { doc.finishPage(page) }
                    }
                }
                doc.writeTo(buf)
            } finally {
                runCatching { doc.close() }
            }
            buf.toByteArray()
        }.getOrNull()

        if (nativeBytes != null && nativeBytes.size > 64) {
            out.write(nativeBytes)
        } else {
            writeFallbackPdf14(out, rows)
        }
    }

    /** Pure-Kotlin PDF 1.4 fallback when native Android Skia PDF engine is unavailable (e.g. headless JVM / Robolectric). */
    private fun writeFallbackPdf14(out: OutputStream, rows: List<PdfRow>) {
        fun pdfEscape(s: String) = buildString {
            for (ch in s) {
                when {
                    ch == '\\' -> append("\\\\")
                    ch == '(' -> append("\\(")
                    ch == ')' -> append("\\)")
                    ch.code in 32..126 -> append(ch)
                    else -> append("\\u%04x".format(ch.code))
                }
            }
        }
        val streamBody = buildString {
            append("BT\n/F1 12 Tf\n40 790 Td\n16 TL\n")
            for (r in rows.take(45)) {
                if (r.isRule) {
                    append("(----------------------------------------) Tj T*\n")
                } else {
                    append("(${pdfEscape(r.text)}) Tj T*\n")
                }
            }
            append("ET\n")
        }
        val streamBytes = streamBody.toByteArray(Charsets.ISO_8859_1)
        val objs = listOf(
            "1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n",
            "2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n",
            "3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >> endobj\n",
            "4 0 obj << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> endobj\n",
            "5 0 obj << /Length ${streamBytes.size} >>\nstream\n${String(streamBytes, Charsets.ISO_8859_1)}endstream\nendobj\n"
        )
        val pdf = ByteArrayOutputStream()
        val header = "%PDF-1.4\n".toByteArray(Charsets.ISO_8859_1)
        pdf.write(header)
        val offsets = IntArray(objs.size)
        objs.forEachIndexed { idx, obj ->
            offsets[idx] = pdf.size()
            pdf.write(obj.toByteArray(Charsets.ISO_8859_1))
        }
        val xrefPos = pdf.size()
        val trailer = buildString {
            append("xref\n0 ${objs.size + 1}\n0000000000 65535 f \n")
            for (off in offsets) append("%010d 00000 n \n".format(java.util.Locale.US, off))
            append("trailer << /Size ${objs.size + 1} /Root 1 0 R >>\nstartxref\n$xrefPos\n%%EOF\n")
        }
        pdf.write(trailer.toByteArray(Charsets.ISO_8859_1))
        out.write(pdf.toByteArray())
    }
}
