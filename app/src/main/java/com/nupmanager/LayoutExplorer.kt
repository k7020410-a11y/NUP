package com.nupmanager

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.github.luben.zstd.ZstdInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.min

private fun u32(b: ByteArray, p: Int): Long = ByteBuffer.wrap(b, p, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
private fun i64(b: ByteArray, p: Int): Long = ByteBuffer.wrap(b, p, 8).order(ByteOrder.LITTLE_ENDIAN).long
private fun u16(b: ByteArray, p: Int): Int = ByteBuffer.wrap(b, p, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
private fun f32(b: ByteArray, p: Int): Float = ByteBuffer.wrap(b, p, 4).order(ByteOrder.LITTLE_ENDIAN).float
private fun ascii(b: ByteArray, p: Int, n: Int): String = b.copyOfRange(p, min(p + n, b.size)).takeWhile { it.toInt() != 0 }.toByteArray().toString(Charsets.US_ASCII)

class LayoutArchiveSession private constructor(private val temp: File, private val entries: List<ArchiveEntry>) {
    data class ArchiveEntry(val path: String, val size: Long, val extentOffset: Long, val extentSize: Long, val codec: Int, val sha256: ByteArray, val inlineData: ByteArray? = null) {
        val name: String get() = path.substringAfterLast('/')
        val type: String get() = when { name.endsWith(".bflyt", true) -> "BFLYT"; name.endsWith(".bflan", true) -> "BFLAN"; name.endsWith(".msbt", true) -> "MSBT"; else -> "Other" }
        val priority: Int get() = when { path.contains("dialog", true) || path.contains("message", true) || path.contains("text", true) -> 0; path.contains("window", true) || path.contains("menu", true) -> 1; else -> 2 }
    }
    fun files(): List<ArchiveEntry> = entries
    fun read(entry: ArchiveEntry): ByteArray {
        entry.inlineData?.let { return it }
        return RandomAccessFile(temp, "r").use { raf ->
        if (entry.size > Int.MAX_VALUE) throw IllegalArgumentException("File too large for preview")
        raf.seek(entry.extentOffset)
        val bounded = object : InputStream() { var remaining = entry.extentSize; override fun read(): Int { if (remaining <= 0) return -1; val v = raf.read(); if (v >= 0) remaining--; return v }; override fun read(b: ByteArray, o: Int, l: Int): Int { if (remaining <= 0) return -1; val n = raf.read(b, o, min(l.toLong(), remaining).toInt()); if (n > 0) remaining -= n; return n } }
        val input: InputStream = if (entry.codec == 1) ZstdInputStream(bounded) else bounded
        input.use { it.readBytes() }
        }
    }
    fun close() { temp.delete() }
    companion object {
        fun open(context: Context, uri: Uri): LayoutArchiveSession {
            val temp = File.createTempFile("nup-layout-", ".nup", context.cacheDir)
            try { context.contentResolver.openInputStream(uri)?.use { input -> temp.outputStream().use { input.copyTo(it, 128 * 1024) } } ?: error("Cannot open NUP")
                return parse(temp)
            } catch (t: Throwable) { temp.delete(); throw t }
        }
        private fun parse(temp: File): LayoutArchiveSession {
            RandomAccessFile(temp, "r").use { raf ->
                if (raf.length() < 0x80) error("NUP is too short")
                val h = ByteArray(0x80); raf.readFully(h)
                require(ascii(h, 0, 4) == "NUP\u0001") { "Invalid NUP magic" }
                val tocOffset = i64(h, 8); val tocSize = i64(h, 16); val blobOffset = i64(h, 56); val declared = i64(h, 64)
                require(declared == raf.length() && tocSize in 48..Int.MAX_VALUE && tocOffset >= 0 && tocOffset + tocSize <= raf.length()) { "Invalid NUP bounds" }
                require(blobOffset >= tocOffset + tocSize && blobOffset % 16L == 0L) { "Invalid NUP blob offset" }
                raf.seek(tocOffset); val toc = ByteArray(tocSize.toInt()); raf.readFully(toc)
                val packagesLong = u32(toc, 4)
                val dirsLong = i64(toc, 8)
                val filesLong = i64(toc, 16)
                val poolAtLong = i64(toc, 24)
                val poolSizeLong = i64(toc, 32)
                require(packagesLong in 1..10_000 && dirsLong in 1..1_000_000 && filesLong in 0..1_000_000 &&
                    poolAtLong >= 48 && poolAtLong <= toc.size && poolSizeLong >= 0 && poolSizeLong <= toc.size - poolAtLong) { "Invalid NUP table-of-contents fields" }
                val packages = packagesLong.toInt(); val dirs = dirsLong.toInt(); val files = filesLong.toInt()
                val poolAt = poolAtLong.toInt(); val poolSize = poolSizeLong.toInt()
                val dirAtLong = 48L + packagesLong * 0x40L
                val fileAtLong = dirAtLong + dirsLong * 0x18L
                val childAtLong = fileAtLong + filesLong * 0x50L
                require(childAtLong <= poolAtLong && dirAtLong <= Int.MAX_VALUE && fileAtLong <= Int.MAX_VALUE && childAtLong <= Int.MAX_VALUE) { "Truncated NUP records" }
                val dirAt = dirAtLong.toInt(); val fileAt = fileAtLong.toInt(); val childAt = childAtLong.toInt()
                val dirNames = Array(dirs) { i -> val p = dirAt + i * 0x18; utf8(toc, poolAt + u32(toc, p).toInt(), u32(toc, p + 4).toInt()) }
                val dirFirst = IntArray(dirs) { i -> u32(toc, dirAt + i * 0x18 + 8).toInt() }
                val dirCount = IntArray(dirs) { i -> u32(toc, dirAt + i * 0x18 + 12).toInt() }
                val childTotalLong = dirCount.fold(0L) { sum, count -> sum + count.toLong() }
                require(dirCount.all { it >= 0 } && childTotalLong <= Int.MAX_VALUE && childAtLong + childTotalLong * 4L == poolAtLong) { "Invalid NUP children array" }
                val childTotal = childTotalLong.toInt(); val children = IntArray(childTotal) { i -> u32(toc, childAt + i * 4).toInt() }
                data class RawFile(val name: String, val size: Long, val off: Long, val extent: Long, val hash: ByteArray, val codec: Int)
                val raw = Array(files) { i -> val p = fileAt + i * 0x50; RawFile(utf8(toc, poolAt + u32(toc, p).toInt(), u32(toc, p + 4).toInt()), i64(toc, p + 8), i64(toc, p + 16), i64(toc, p + 24), toc.copyOfRange(p + 32, p + 64), toc[p + 64].toInt() and 255) }
                val result = ArrayList<ArchiveEntry>()
                fun unpackZstd(data: ByteArray): ByteArray = ZstdInputStream(data.inputStream()).use { it.readBytes() }
                fun scanSarc(data: ByteArray, prefix: String, depth: Int) {
                    require(depth <= 6) { "Nested SARC depth limit exceeded" }
                    require(data.size >= 0x20 && ascii(data, 0, 4) == "SARC") { "Invalid SARC header" }
                    val bom = u16(data, 6)
                    val order = when (bom) { 0xFEFF -> ByteOrder.LITTLE_ENDIAN; 0xFFFE -> ByteOrder.BIG_ENDIAN; else -> error("Invalid SARC byte order") }
                    fun word16(at: Int) = ByteBuffer.wrap(data, at, 2).order(order).short.toInt() and 0xffff
                    fun word32(at: Int): Long = ByteBuffer.wrap(data, at, 4).order(order).int.toLong() and 0xffffffffL
                    val headerSize = word16(4)
                    val dataOffset = word32(12).toInt()
                    require(headerSize >= 0x14 && dataOffset in 0x20..data.size) { "Invalid SARC bounds" }
                    val sfat = headerSize
                    require(sfat + 12 <= data.size && ascii(data, sfat, 4) == "SFAT") { "SARC SFAT section is missing" }
                    val nodeCount = word16(sfat + 6)
                    val nodesAt = sfat + word16(sfat + 4)
                    require(nodesAt >= sfat + 12 && nodesAt.toLong() + nodeCount * 16L <= data.size) { "Invalid SARC node table" }
                    val sfnt = nodesAt + nodeCount * 16
                    require(sfnt + 8 <= data.size && ascii(data, sfnt, 4) == "SFNT") { "SARC SFNT section is missing" }
                    val nameBase = sfnt + word16(sfnt + 4)
                    repeat(nodeCount) { index ->
                        val node = nodesAt + index * 16
                        val attributes = word32(node + 4).toInt()
                        val start = word32(node + 8).toInt()
                        val end = word32(node + 12).toInt()
                        require(start <= end && dataOffset.toLong() + end <= data.size) { "Invalid SARC file extent" }
                        val hasName = (attributes and 0x01000000) != 0
                        val name = if (hasName) {
                            val nameAt = nameBase + (attributes and 0x00ffffff) * 4
                            require(nameAt in data.indices) { "Invalid SARC filename offset" }
                            var stop = nameAt
                            while (stop < data.size && data[stop].toInt() != 0) stop++
                            require(stop < data.size) { "Unterminated SARC filename" }
                            data.copyOfRange(nameAt, stop).toString(Charsets.UTF_8)
                        } else "file_${word32(node).toString(16)}.bin"
                        require(name.isNotBlank() && !name.contains('/') && !name.contains('\\') && name != "." && name != "..") { "Unsafe SARC filename" }
                        val path = if (prefix.isEmpty()) name else "$prefix/$name"
                        val content = data.copyOfRange(dataOffset + start, dataOffset + end)
                        val child = ArchiveEntry(path, content.size.toLong(), 0, 0, 0, ByteArray(32), content)
                        result += child
                        if (name.endsWith(".sarc", true) || name.endsWith(".sarc.zs", true)) {
                            runCatching {
                                val sarcBytes = if (name.endsWith(".zs", true)) unpackZstd(content) else content
                                scanSarc(sarcBytes, path, depth + 1)
                            }
                        }
                    }
                }
                fun walk(dir: Int, base: String, active: MutableSet<Int>) {
                    require(dir in 0 until dirs && active.add(dir)) { "Cyclic or invalid NUP directory" }
                    for (slot in dirFirst[dir] until dirFirst[dir] + dirCount[dir]) {
                        val id = children[slot]
                        if (id < dirs) walk(id, if (base.isEmpty()) dirNames[id] else "$base/${dirNames[id]}", active)
                        else {
                            val r = raw[id - dirs]
                            val p = if (base.isEmpty()) r.name else "$base/${r.name}"
                            val entry = ArchiveEntry(p, r.size, r.off, r.extent, r.codec, r.hash)
                            result += entry
                            if (r.name.endsWith(".sarc.zs", true) || r.name.endsWith(".sarc", true)) {
                                runCatching {
                                    val archive = readEntry(temp, entry)
                                    val sarc = if (r.name.endsWith(".zs", true)) unpackZstd(archive) else archive
                                    scanSarc(sarc, p, 1)
                                }
                            }
                        }
                    }
                    active.remove(dir)
                }
                repeat(packages) { packageIndex ->
                    val rootDir = u32(toc, 48 + packageIndex * 0x40 + 8).toInt()
                    if (rootDir in 0 until dirs) walk(rootDir, "", HashSet())
                }
                return LayoutArchiveSession(temp, result.distinctBy { it.path }.sortedWith(compareBy<ArchiveEntry> { it.priority }.thenBy { it.path.lowercase(Locale.ROOT) }))
            }
        }
        private fun readEntry(temp: File, entry: ArchiveEntry): ByteArray = RandomAccessFile(temp, "r").use { raf ->
            require(entry.size <= Int.MAX_VALUE) { "Archive file is too large to inspect" }
            raf.seek(entry.extentOffset)
            val bounded = object : InputStream() { var remaining = entry.extentSize; override fun read(): Int { if (remaining <= 0) return -1; val v = raf.read(); if (v >= 0) remaining--; return v }; override fun read(b: ByteArray, o: Int, l: Int): Int { if (remaining <= 0) return -1; val n = raf.read(b, o, min(l.toLong(), remaining).toInt()); if (n > 0) remaining -= n; return n } }
            val stream = if (entry.codec == 1) ZstdInputStream(bounded) else bounded
            stream.use { it.readBytes() }
        }
        private fun utf8(b: ByteArray, p: Int, n: Int): String = b.copyOfRange(p, p + n).toString(Charsets.UTF_8)
    }
}

data class PaneInfo(val kind: String, val name: String, val x: Float?, val y: Float?, val width: Float?, val height: Float?, val alignment: String?, val parent: String?)
data class AnalysisResult(val type: String, val valid: Boolean, val summary: String, val sections: List<String> = emptyList(), val panes: List<PaneInfo> = emptyList(), val animationTargets: List<String> = emptyList(), val messages: List<Pair<String, String>> = emptyList())

object LayoutAnalyzers {
    fun analyze(type: String, b: ByteArray): AnalysisResult {
        return try {
            when (type) { "BFLYT" -> bflyt(b); "BFLAN" -> bflan(b); "MSBT" -> msbt(b); else -> AnalysisResult(type, false, "Unsupported") }
        } catch (e: Throwable) { AnalysisResult(type, false, "Unreadable: ${e.message ?: "invalid structure"}") }
    }
    private fun bflyt(b: ByteArray): AnalysisResult { require(b.size >= 0x14 && ascii(b, 0, 4) == "FLYT") { "Not a BFLYT file" }; val count = u16(b, 0x10); var p = u16(b, 6); val sections = ArrayList<String>(); val panes = ArrayList<PaneInfo>(); val stack = ArrayDeque<String>(); repeat(count) { require(p + 8 <= b.size); val magic = ascii(b, p, 4); val size = u32(b, p + 4).toInt(); require(size >= 8 && p + size <= b.size); sections += "$magic ($size bytes)"; if (magic == "pas1") { } else if (magic == "pae1") { if (stack.isNotEmpty()) stack.removeLast() } else if (magic in setOf("pan1", "pic1", "txt1", "wnd1", "bnd1", "prt1", "scr1", "ali1") && size >= 0x2C + 40) { val name = ascii(b, p + 0x0C, 32); val x = f32(b, p + 0x2C); val y = f32(b, p + 0x30); val w = f32(b, p + 0x4C); val h = f32(b, p + 0x50); var align: String? = null; if (magic == "txt1" && size >= 0x5E) align = when (b[p + 0x5C].toInt() and 3) { 1 -> "Left"; 2 -> "Center"; 3 -> "Right"; else -> "Unknown" }; panes += PaneInfo(magic, name.ifBlank { "(unnamed)" }, x, y, w, h, align, stack.lastOrNull()); if (magic == "pan1" || magic == "prt1") stack.addLast(name) }; p += size }; return AnalysisResult("BFLYT", true, "Validated BFLYT: ${sections.size} sections, ${panes.size} panes", sections, panes) }
    private fun bflan(b: ByteArray): AnalysisResult { require(b.size >= 0x14 && ascii(b, 0, 4) == "FLAN") { "Not a BFLAN file" }; val count = u16(b, 0x10); var p = u16(b, 6); val sections = ArrayList<String>(); val targets = ArrayList<String>(); repeat(count) { require(p + 8 <= b.size); val m = ascii(b, p, 4); val size = u32(b, p + 4).toInt(); require(size >= 8 && p + size <= b.size); sections += "$m ($size bytes)"; if (m == "pai1" && size >= 0x14) { val entries = u16(b, p + 14); val off = u32(b, p + 16).toInt(); if (off + entries * 4 <= size) repeat(entries) { val e = p + off + u32(b, p + off + it * 4).toInt(); if (e + 32 <= p + size) targets += ascii(b, e, 28).ifBlank { "(unnamed)" } } }; p += size }; return AnalysisResult("BFLAN", true, "Validated BFLAN: ${sections.size} sections", sections, animationTargets = targets.distinct()) }
    private fun msbt(b: ByteArray): AnalysisResult {
        require(b.size >= 0x20 && ascii(b, 0, 8) == "MsgStdBn") { "Not an MSBT file" }
        val little = (b[8].toInt() and 255) == 0xFF
        fun i(p: Int): Int = ByteBuffer.wrap(b, p, 4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).int
        val n = ByteBuffer.wrap(b, 0x0E, 2).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).short.toInt() and 0xffff
        var p = 0x20
        var labels: List<String> = emptyList()
        var texts: List<String> = emptyList()
        val sections = ArrayList<String>()
        repeat(n) {
            require(p + 16 <= b.size)
            val magic = ascii(b, p, 4)
            val size = i(p + 4)
            require(size >= 4 && p + 16 + size <= b.size)
            sections += "$magic ($size bytes)"
            val body = b.copyOfRange(p + 16, p + 16 + size)
            if (magic == "LBL1") {
                val groups = i4(body, 0, little)
                val found = ArrayList<String>()
                repeat(groups) { g ->
                    var at = i4(body, 8 + g * 8, little)
                    val count = i4(body, 4 + g * 8, little)
                    repeat(count) {
                        require(at in body.indices)
                        val len = body[at].toInt() and 255
                        require(at + 1 + len + 4 <= body.size)
                        found += body.copyOfRange(at + 1, at + 1 + len).toString(Charsets.UTF_8)
                        at += 5 + len
                    }
                }
                labels = found
            } else if (magic == "TXT2") {
                val count = i4(body, 0, little)
                val found = ArrayList<String>()
                repeat(count) { index ->
                    val a = i4(body, 4 + index * 4, little)
                    val e = if (index + 1 < count) i4(body, 8 + index * 4, little) else body.size
                    require(a in 0..e && e <= body.size)
                    found += body.copyOfRange(a, e).toString(if (little) Charsets.UTF_16LE else Charsets.UTF_16BE).trimEnd('\u0000')
                }
                texts = found
            }
            p = (p + 16 + size + 15) and -16
        }
        val pairs = labels.mapIndexed { index, label -> label to texts.getOrElse(index) { "" } }.take(200)
        return AnalysisResult("MSBT", true, "Validated MSBT: ${labels.size} labels, ${texts.size} messages", sections, messages = pairs)
    }
    private fun i4(b: ByteArray, p: Int, little: Boolean): Int = ByteBuffer.wrap(b, p, 4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).int
}

fun extractSelectedFiles(context: Context, session: LayoutArchiveSession, selected: List<LayoutArchiveSession.ArchiveEntry>, destinationTreeUri: Uri): Pair<String, Int> {
    val destination = DocumentFile.fromTreeUri(context, destinationTreeUri)
        ?: throw IllegalArgumentException("Cannot open the selected destination folder")
    require(destination.isDirectory && destination.canWrite()) { "The selected destination folder is not writable" }
    var folderName = "NUP_selected"
    var suffix = 2
    while (destination.findFile(folderName) != null) folderName = "NUP_selected_${suffix++}"
    val outputRoot = destination.createDirectory(folderName)
        ?: throw IllegalStateException("Cannot create output folder")
    val unique = selected.distinctBy { it.path }
    // If both an archive and files inside it are selected, export the expanded contents only;
    // a regular file and a directory cannot share the same path on Android storage.
    val chosen = unique.filterNot { file -> unique.any { it.path.startsWith(file.path.trimEnd('/') + "/") } }
    try {
        chosen.forEach { entry ->
            val parts = entry.path.split('/')
            require(parts.isNotEmpty() && parts.all { it.isNotBlank() && it != "." && it != ".." && !it.contains('\\') && !it.contains('\u0000') }) { "Unsafe path in NUP" }
            var parent = outputRoot
            parts.dropLast(1).forEach { component ->
                parent = parent.findFile(component)?.takeIf { it.isDirectory }
                    ?: parent.createDirectory(component)
                    ?: throw IllegalStateException("Cannot create output folder: $component")
            }
            val file = parent.createFile("application/octet-stream", parts.last())
                ?: throw IllegalStateException("Cannot create output file: ${entry.name}")
            try {
                context.contentResolver.openOutputStream(file.uri, "w")?.use { it.write(session.read(entry)) }
                    ?: throw IllegalStateException("Cannot write output file: ${entry.name}")
            } catch (error: Throwable) {
                file.delete()
                throw error
            }
        }
        return folderName to chosen.size
    } catch (error: Throwable) {
        fun removeTree(file: DocumentFile) { if (file.isDirectory) file.listFiles().forEach(::removeTree); file.delete() }
        removeTree(outputRoot)
        throw error
    }
}
