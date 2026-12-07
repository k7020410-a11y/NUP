package com.nupmanager

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import com.github.luben.zstd.ZstdInputStream
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.min
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private fun u32(b: ByteArray, p: Int): Long = ByteBuffer.wrap(b, p, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
private fun i64(b: ByteArray, p: Int): Long = ByteBuffer.wrap(b, p, 8).order(ByteOrder.LITTLE_ENDIAN).long
private fun u16(b: ByteArray, p: Int): Int = ByteBuffer.wrap(b, p, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
private fun f32(b: ByteArray, p: Int): Float = ByteBuffer.wrap(b, p, 4).order(ByteOrder.LITTLE_ENDIAN).float
private fun ascii(b: ByteArray, p: Int, n: Int): String = b.copyOfRange(p, min(p + n, b.size)).takeWhile { it.toInt() != 0 }.toByteArray().toString(Charsets.US_ASCII)
private fun FileChannel.readFully(bytes: ByteArray) {
    val buffer = ByteBuffer.wrap(bytes)
    while (buffer.hasRemaining()) {
        if (read(buffer) < 0) throw IllegalArgumentException("Unexpected end of NUP file")
    }
}

class LayoutArchiveSession private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val sourceInput: FileInputStream,
    private val source: FileChannel,
    initialEntries: List<ArchiveEntry>
) {
    private val entries = initialEntries.toMutableList()

    data class ArchiveEntry(
        val path: String,
        val size: Long,
        val extentOffset: Long,
        val extentSize: Long,
        val codec: Int,
        val sha256: ByteArray,
        val backingData: ByteArray? = null,
        val dataStart: Int = 0,
        val dataEnd: Int = 0
    ) {
        val name: String get() = path.substringAfterLast('/')
        val type: String get() = when {
            name.endsWith(".bflyt", true) -> "BFLYT"
            name.endsWith(".bflan", true) -> "BFLAN"
            name.endsWith(".msbt", true) -> "MSBT"
            else -> "Other"
        }
        val priority: Int get() = when {
            path.contains("dialog", true) || path.contains("message", true) || path.contains("text", true) -> 0
            path.contains("window", true) || path.contains("menu", true) -> 1
            else -> 2
        }
        val isArchive: Boolean get() = name.endsWith(".sarc", true) || name.endsWith(".sarc.zs", true)
    }

    @Synchronized fun files(): List<ArchiveEntry> = entries.toList()

    @Synchronized fun read(entry: ArchiveEntry): ByteArray {
        require(entry.size in 0..MAX_PREVIEW_BYTES) { "File is too large for in-memory preview" }
        val out = java.io.ByteArrayOutputStream(entry.size.toInt())
        write(entry, out)
        return out.toByteArray()
    }

    @Synchronized fun write(entry: ArchiveEntry, output: java.io.OutputStream) {
        entry.backingData?.let {
            output.write(it, entry.dataStart, entry.dataEnd - entry.dataStart)
            return
        }
        source.position(entry.extentOffset)
        val bounded = BoundedSourceInputStream(source, entry.extentSize)
        val decoded: InputStream = if (entry.codec == 1) ZstdInputStream(bounded) else bounded
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var written = 0L
        decoded.use { input ->
            while (written < entry.size) {
                val count = input.read(buffer, 0, min(buffer.size.toLong(), entry.size - written).toInt())
                if (count < 0) throw IllegalArgumentException("NUP entry ended early: ${entry.path}")
                if (count == 0) continue
                output.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                written += count
            }
            if (input.read() != -1) throw IllegalArgumentException("NUP entry exceeds its declared size: ${entry.path}")
        }
        require(MessageDigest.isEqual(digest.digest(), entry.sha256)) { "SHA-256 mismatch for ${entry.path}" }
    }

    /** Write one indexed romfs directory as a standard ZIP file. */
    @Synchronized fun writeFolderZip(
        folderPath: String,
        output: java.io.OutputStream,
        onProgress: (completedFiles: Int, totalFiles: Int, path: String) -> Unit = { _, _, _ -> }
    ): Int {
        require(folderPath.split('/').firstOrNull().equals("romfs", ignoreCase = true) && folderPath.contains('/')) {
            "Choose a folder inside romfs"
        }
        val prefix = folderPath.trimEnd('/') + "/"
        val selected = entries.filter { it.path.startsWith(prefix) }
        require(selected.isNotEmpty()) { "The selected romfs folder contains no indexed files" }
        val zip = ZipOutputStream(output.buffered())
        zip.setLevel(Deflater.BEST_SPEED)
        zip.use { archive ->
            archive.putNextEntry(ZipEntry(folderPath.substringAfterLast('/') + "/"))
            archive.closeEntry()
            selected.forEachIndexed { index, entry ->
                val relativePath = entry.path.removePrefix(prefix)
                require(relativePath.isNotBlank() && relativePath.split('/').all {
                    it.isNotBlank() && it != "." && it != ".." && !it.contains('\\') && !it.contains('\u0000')
                }) { "Unsafe ZIP entry path" }
                archive.putNextEntry(ZipEntry("${folderPath.substringAfterLast('/')}/$relativePath"))
                write(entry, archive)
                archive.closeEntry()
                onProgress(index + 1, selected.size, entry.path)
            }
        }
        return selected.size
    }

    /** Open only the requested .sarc/.sarc.zs. The main NUP scan never decompresses every archive. */
    @Synchronized fun expandArchive(entry: ArchiveEntry): List<ArchiveEntry> {
        require(entry.isArchive) { "Selected item is not a SARC archive" }
        val prefix = entry.path.trimEnd('/') + "/"
        if (entries.any { it.path.startsWith(prefix) }) return entries.filter { it.path.startsWith(prefix) }
        require(entry.size <= MAX_SARC_CONTAINER_BYTES) { "SARC container is too large for interactive browsing" }
        val container = read(entry)
        val sarc = if (entry.name.endsWith(".zs", true)) {
            ZstdInputStream(container.inputStream()).use { readLimited(it, MAX_SARC_UNPACKED_BYTES) }
        } else container
        val children = parseSarc(sarc, prefix.trimEnd('/'))
        entries.addAll(children)
        return children
    }

    fun close() {
        try { source.close() } finally {
            try { sourceInput.close() } finally { descriptor.close() }
        }
    }

    private class BoundedSourceInputStream(private val file: FileChannel, length: Long) : InputStream() {
        private var remaining = length
        override fun read(): Int {
            if (remaining <= 0) return -1
            val one = ByteBuffer.allocate(1)
            val count = file.read(one)
            if (count < 0) throw IllegalArgumentException("Unexpected end of NUP extent")
            remaining--
            return one.array()[0].toInt() and 255
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (remaining <= 0) return -1
            val count = file.read(ByteBuffer.wrap(buffer, offset, min(length.toLong(), remaining).toInt()))
            if (count < 0) throw IllegalArgumentException("Unexpected end of NUP extent")
            remaining -= count
            return count
        }
        override fun close() = Unit
    }

    companion object {
        private const val MAX_PREVIEW_BYTES = 64L * 1024L * 1024L
        private const val MAX_SARC_CONTAINER_BYTES = 64L * 1024L * 1024L
        private const val MAX_SARC_UNPACKED_BYTES = 128L * 1024L * 1024L

        fun open(context: Context, uri: Uri): LayoutArchiveSession {
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
                ?: error("Cannot open NUP")
            val sourceInput = try { FileInputStream(descriptor.fileDescriptor) }
                catch (error: Throwable) {
                    descriptor.close()
                    throw IllegalArgumentException("This storage provider does not support direct random access. Move the NUP to device storage and retry.", error)
                }
            val source = sourceInput.channel
            try {
                source.position(0)
                source.size()
                return parse(descriptor, sourceInput, source)
            } catch (error: Throwable) {
                try { source.close() } finally {
                    try { sourceInput.close() } finally { descriptor.close() }
                }
                throw error
            }
        }

        private fun parse(descriptor: ParcelFileDescriptor, sourceInput: FileInputStream, source: FileChannel): LayoutArchiveSession {
            if (source.size() < 0x80) error("NUP is too short")
            val h = ByteArray(0x80)
            source.position(0)
            source.readFully(h)
            require(ascii(h, 0, 4) == "NUP\u0001") { "Invalid NUP magic" }
            val headerSize = u16(h, 4)
            val headerVersion = u16(h, 6)
            val tocOffset = i64(h, 8)
            val tocSize = i64(h, 16)
            val expectedTocHash = h.copyOfRange(24, 56)
            val blobOffset = i64(h, 56)
            val declared = i64(h, 64)
            val packageCount = u32(h, 72)
            val flags = ByteBuffer.wrap(h, 76, 4).order(ByteOrder.LITTLE_ENDIAN).int
            require(headerSize >= 0x80 && headerVersion >= 1 && tocOffset == headerSize.toLong() && flags == 0) { "Unsupported NUP header" }
            require(declared == source.size() && tocSize in 48..(256L * 1024L * 1024L) && tocOffset >= 0 && tocOffset <= source.size() - tocSize) { "Invalid NUP bounds" }
            require(blobOffset >= tocOffset + tocSize && blobOffset % 16L == 0L) { "Invalid NUP blob offset" }
            require(packageCount in 1..10_000) { "Invalid NUP package count" }
            source.position(tocOffset)
            val toc = ByteArray(tocSize.toInt())
            source.readFully(toc)
            require(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(toc), expectedTocHash)) { "NUP table-of-contents SHA-256 verification failed" }
            require(ascii(toc, 0, 4) == "TOC\u0001" && u32(toc, 4) == packageCount && i64(toc, 40) == 0L) { "Invalid NUP TOC header" }

            val packagesLong = u32(toc, 4)
            val dirsLong = i64(toc, 8)
            val filesLong = i64(toc, 16)
            val poolAtLong = i64(toc, 24)
            val poolSizeLong = i64(toc, 32)
            require(packagesLong in 1..10_000 && dirsLong in 1..1_000_000 && filesLong in 0..1_000_000 &&
                poolAtLong >= 48 && poolAtLong <= toc.size && poolSizeLong >= 0 && poolSizeLong <= toc.size - poolAtLong) { "Invalid NUP table-of-contents fields" }
            val packages = packagesLong.toInt()
            val dirs = dirsLong.toInt()
            val files = filesLong.toInt()
            val poolAt = poolAtLong.toInt()
            val dirAtLong = 48L + packagesLong * 0x40L
            val fileAtLong = dirAtLong + dirsLong * 0x18L
            val childAtLong = fileAtLong + filesLong * 0x50L
            require(childAtLong <= poolAtLong && childAtLong <= Int.MAX_VALUE) { "Truncated NUP records" }
            val dirAt = dirAtLong.toInt()
            val fileAt = fileAtLong.toInt()
            val childAt = childAtLong.toInt()
            val dirNames = Array(dirs) { index ->
                val position = dirAt + index * 0x18
                utf8(toc, poolAt + u32(toc, position).toInt(), u32(toc, position + 4).toInt())
            }
            val dirFirst = IntArray(dirs) { index -> u32(toc, dirAt + index * 0x18 + 8).toInt() }
            val dirCount = IntArray(dirs) { index -> u32(toc, dirAt + index * 0x18 + 12).toInt() }
            val childTotalLong = dirCount.fold(0L) { sum, count -> sum + count.toLong() }
            require(dirCount.all { it >= 0 } && childTotalLong <= Int.MAX_VALUE && childAtLong + childTotalLong * 4L == poolAtLong) { "Invalid NUP children array" }
            val children = IntArray(childTotalLong.toInt()) { index -> u32(toc, childAt + index * 4).toInt() }

            data class RawFile(val name: String, val size: Long, val off: Long, val extent: Long, val hash: ByteArray, val codec: Int)
            val raw = Array(files) { index ->
                val position = fileAt + index * 0x50
                RawFile(
                    utf8(toc, poolAt + u32(toc, position).toInt(), u32(toc, position + 4).toInt()),
                    i64(toc, position + 8), i64(toc, position + 16), i64(toc, position + 24),
                    toc.copyOfRange(position + 32, position + 64), toc[position + 64].toInt() and 255
                )
            }
            val result = ArrayList<ArchiveEntry>()
            fun walk(dir: Int, base: String, active: MutableSet<Int>) {
                require(dir in 0 until dirs && active.add(dir)) { "Cyclic or invalid NUP directory" }
                val first = dirFirst[dir]
                val count = dirCount[dir]
                require(first >= 0 && count >= 0 && first <= children.size - count) { "Invalid NUP directory child range" }
                for (slot in first until first + count) {
                    val id = children[slot]
                    if (id in 0 until dirs) {
                        val name = dirNames[id]
                        require(name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')) { "Unsafe NUP directory name" }
                        walk(id, if (base.isEmpty()) name else "$base/$name", active)
                    } else {
                        val fileIndex = id - dirs
                        require(fileIndex in raw.indices) { "Invalid NUP file node" }
                        val file = raw[fileIndex]
                        require(file.size >= 0 && file.codec in 0..1 &&
                            (if (file.size == 0L) file.off == 0L && file.extent == 0L && file.codec == 0
                            else file.off >= blobOffset && file.off % 16L == 0L && file.extent > 0 &&
                                file.off <= source.size() - file.extent && (file.codec != 0 || file.size == file.extent))) {
                            "Invalid NUP file extent"
                        }
                        require(file.name.isNotBlank() && file.name != "." && file.name != ".." && !file.name.contains('/') &&
                            !file.name.contains('\\') && !file.name.contains('\u0000')) { "Unsafe NUP file name" }
                        val path = if (base.isEmpty()) file.name else "$base/${file.name}"
                        result += ArchiveEntry(path, file.size, file.off, file.extent, file.codec, file.hash)
                    }
                }
                active.remove(dir)
            }
            repeat(packages) { index ->
                val rootDir = u32(toc, 48 + index * 0x40 + 8).toInt()
                require(rootDir in 0 until dirs) { "Invalid NUP package root directory" }
                walk(rootDir, "", HashSet())
            }
            val entries = result.distinctBy { it.path }
                .sortedWith(compareBy<ArchiveEntry> { it.priority }.thenBy { it.path.lowercase(Locale.ROOT) })
            return LayoutArchiveSession(descriptor, sourceInput, source, entries)
        }

        private fun parseSarc(data: ByteArray, prefix: String): List<ArchiveEntry> {
            require(data.size >= 0x20 && ascii(data, 0, 4) == "SARC") { "Invalid SARC header" }
            val bom = u16(data, 6)
            val order = when (bom) { 0xFEFF -> ByteOrder.LITTLE_ENDIAN; 0xFFFE -> ByteOrder.BIG_ENDIAN; else -> error("Invalid SARC byte order") }
            fun word16(position: Int) = ByteBuffer.wrap(data, position, 2).order(order).short.toInt() and 0xffff
            fun word32(position: Int): Long = ByteBuffer.wrap(data, position, 4).order(order).int.toLong() and 0xffffffffL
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
            return List(nodeCount) { index ->
                val node = nodesAt + index * 16
                val attributes = word32(node + 4).toInt()
                val start = word32(node + 8).toInt()
                val end = word32(node + 12).toInt()
                require(start <= end && dataOffset.toLong() + end <= data.size) { "Invalid SARC file extent" }
                val name = if ((attributes and 0x01000000) != 0) {
                    val nameAt = nameBase + (attributes and 0x00ffffff) * 4
                    require(nameAt in data.indices) { "Invalid SARC filename offset" }
                    var stop = nameAt
                    while (stop < data.size && data[stop].toInt() != 0) stop++
                    require(stop < data.size) { "Unterminated SARC filename" }
                    data.copyOfRange(nameAt, stop).toString(Charsets.UTF_8)
                } else "file_${word32(node).toString(16)}.bin"
                require(name.isNotBlank() && !name.startsWith('/') && !name.contains('\\') && !name.contains('\u0000') &&
                    name.split('/').all { it.isNotBlank() && it != "." && it != ".." }) { "Unsafe SARC filename" }
                val path = "$prefix/$name"
                val offset = dataOffset + start
                ArchiveEntry(path, (end - start).toLong(), 0, 0, 0, ByteArray(32), data, offset, dataOffset + end)
            }
        }

        private fun readLimited(input: InputStream, limit: Long): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= limit) { "Expanded archive exceeds the interactive browsing limit" }
                out.write(buffer, 0, count)
            }
            return out.toByteArray()
        }

        private fun utf8(bytes: ByteArray, offset: Int, length: Int): String =
            bytes.copyOfRange(offset, offset + length).toString(Charsets.UTF_8)
    }
}

data class RomfsFolderInfo(
    val path: String,
    val name: String,
    val parentPath: String,
    val fileCount: Int,
    val sizeBytes: Long
)

fun buildRomfsFolderIndex(entries: List<LayoutArchiveSession.ArchiveEntry>): List<RomfsFolderInfo> {
    data class MutableFolder(val path: String, val name: String, val parentPath: String, var files: Int = 0, var bytes: Long = 0)
    val folders = LinkedHashMap<String, MutableFolder>()
    for (entry in entries) {
        val parts = entry.path.split('/')
        if (parts.size < 3 || !parts.first().equals("romfs", ignoreCase = true)) continue
        var current = parts.first()
        for (component in parts.drop(1).dropLast(1)) {
            val parent = current
            current = "$current/$component"
            val folder = folders.getOrPut(current) {
                MutableFolder(current, component, parent)
            }
            folder.files++
            folder.bytes += entry.size
        }
    }
    return folders.values
        .map { RomfsFolderInfo(it.path, it.name, it.parentPath, it.files, it.bytes) }
        .sortedWith(compareBy<RomfsFolderInfo> { it.parentPath }.thenBy { it.name.lowercase(Locale.ROOT) })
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

fun extractSelectedFiles(
    context: Context,
    session: LayoutArchiveSession,
    selected: List<LayoutArchiveSession.ArchiveEntry>,
    destinationTreeUri: Uri,
    onProgress: (completedFiles: Int, totalFiles: Int, path: String) -> Unit = { _, _, _ -> }
): Pair<String, Int> {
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
        chosen.forEachIndexed { index, entry ->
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
                context.contentResolver.openOutputStream(file.uri, "w")?.buffered(128 * 1024)?.use { session.write(entry, it) }
                    ?: throw IllegalStateException("Cannot write output file: ${entry.name}")
                onProgress(index + 1, chosen.size, entry.path)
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
