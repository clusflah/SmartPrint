package com.smartprint.app.document

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlin.math.min

/**
 * Pure-Kotlin reader for Microsoft Compound File Binary Format (OLE2 / [MS-CFB] v3 & v4).
 *
 * Supports:
 * - Both 512-byte sectors (v3) and 4096-byte sectors (v4)
 * - External DIFAT sector chains for large files (> 6.8 MB, e.g., 10+ MB homework .doc files)
 * - MiniFAT & MiniStream for small streams (< miniStreamCutoffSize, usually 4096 bytes)
 * - Directory tree traversal from Root Entry so top-level Word streams are never shadowed by
 *   nested storages (such as ObjectPool embedded OLE objects)
 */
internal class Ole2CompoundFile private constructor(
    private val topLevelStreams: Map<String, ByteArray>,
    private val allStreamsByPath: Map<String, ByteArray>
) {

    fun getTopLevelStream(name: String): ByteArray? {
        topLevelStreams[name]?.let { return it }
        return topLevelStreams.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    fun getAllStreams(): Map<String, ByteArray> = allStreamsByPath

    companion object {
        val MAGIC = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )

        private const val ENDOFCHAIN = 0xFFFFFFFE.toInt()
        private const val FREESECT = 0xFFFFFFFF.toInt()
        private const val MAXREGSECT = 0xFFFFFFFA.toInt()
        private const val NOSTREAM = 0xFFFFFFFF.toInt()

        fun isOle2(bytes: ByteArray): Boolean {
            if (bytes.size < 512) return false
            for (i in MAGIC.indices) {
                if (bytes[i] != MAGIC[i]) return false
            }
            return true
        }

        fun parse(bytes: ByteArray): Ole2CompoundFile {
            if (!isOle2(bytes)) {
                throw IOException("无效的 OLE2 / Compound File 文档头")
            }

            val majorVersion = readUInt16LE(bytes, 0x1A)
            val sectorShift = readUInt16LE(bytes, 0x1E)
            val miniSectorShift = readUInt16LE(bytes, 0x20)

            val sectorSize = when {
                sectorShift in 9..16 -> 1 shl sectorShift
                majorVersion >= 4 -> 4096
                else -> 512
            }
            val miniSectorSize = if (miniSectorShift in 4..12) 1 shl miniSectorShift else 64

            val numFatSectors = readUInt32LE(bytes, 0x2C).toInt().coerceAtLeast(0)
            val firstDirSector = readInt32LE(bytes, 0x30)
            val miniStreamCutoff = readUInt32LE(bytes, 0x38).coerceAtLeast(64L)
            val firstMiniFatSector = readInt32LE(bytes, 0x3C)
            val numMiniFatSectors = readUInt32LE(bytes, 0x40).toInt().coerceAtLeast(0)
            val firstDifatSector = readInt32LE(bytes, 0x44)
            val numDifatSectors = readUInt32LE(bytes, 0x48).toInt().coerceAtLeast(0)

            fun sectorOffset(sectorId: Int): Long {
                // In both v3 (512B) and v4 (4096B), sector 0 starts at offset sectorSize.
                return (sectorId.toLong() + 1L) * sectorSize.toLong()
            }

            // 1. Collect FAT sector IDs from header DIFAT (109 entries) + external DIFAT chain
            val fatSectorIds = ArrayList<Int>(numFatSectors.coerceIn(1, 65536))
            for (i in 0 until 109) {
                val sid = readInt32LE(bytes, 0x4C + i * 4)
                if (isRegularSector(sid)) {
                    fatSectorIds.add(sid)
                }
            }

            if (isRegularSector(firstDifatSector) && numDifatSectors > 0) {
                val entriesPerDifat = (sectorSize / 4) - 1
                var curDifat = firstDifatSector
                val visitedDifat = HashSet<Int>()
                var steps = 0
                val maxDifatSteps = numDifatSectors.coerceAtMost(4096)
                while (isRegularSector(curDifat) && steps < maxDifatSteps && visitedDifat.add(curDifat)) {
                    val off = sectorOffset(curDifat)
                    if (off < 0L || off + sectorSize > bytes.size.toLong()) break
                    val offInt = off.toInt()
                    for (i in 0 until entriesPerDifat) {
                        val sid = readInt32LE(bytes, offInt + i * 4)
                        if (isRegularSector(sid)) {
                            fatSectorIds.add(sid)
                        }
                    }
                    curDifat = readInt32LE(bytes, offInt + entriesPerDifat * 4)
                    steps++
                }
            }

            if (fatSectorIds.isEmpty()) {
                throw IOException("OLE2 文档缺少有效 FAT 扇区表")
            }

            // 2. Build full FAT array
            val entriesPerFatSector = sectorSize / 4
            val fat = IntArray(fatSectorIds.size * entriesPerFatSector) { FREESECT }
            for (idx in fatSectorIds.indices) {
                val off = sectorOffset(fatSectorIds[idx])
                if (off < 0L || off + sectorSize > bytes.size.toLong()) continue
                val offInt = off.toInt()
                val base = idx * entriesPerFatSector
                for (j in 0 until entriesPerFatSector) {
                    fat[base + j] = readInt32LE(bytes, offInt + j * 4)
                }
            }

            fun readRegularStream(startSector: Int, expectedSize: Long): ByteArray {
                if (!isRegularSector(startSector) || expectedSize == 0L) return ByteArray(0)
                val out = ByteArrayOutputStream(
                    if (expectedSize in 1L..32_000_000L) expectedSize.toInt() else sectorSize * 4
                )
                var cur = startSector
                var remaining = if (expectedSize > 0L) expectedSize else Long.MAX_VALUE
                val visited = HashSet<Int>()
                while (isRegularSector(cur) && remaining > 0L && visited.add(cur)) {
                    val off = sectorOffset(cur)
                    if (off < 0L || off >= bytes.size.toLong()) break
                    val availInFile = (bytes.size.toLong() - off).coerceAtMost(sectorSize.toLong())
                    val toCopy = min(availInFile, remaining).toInt()
                    if (toCopy <= 0) break
                    out.write(bytes, off.toInt(), toCopy)
                    remaining -= toCopy
                    if (cur < 0 || cur >= fat.size) break
                    cur = fat[cur]
                }
                return out.toByteArray()
            }

            // 3. Parse Directory Stream entries (128 bytes each)
            val dirBytes = readRegularStream(firstDirSector, -1L)
            if (dirBytes.size < 128) {
                throw IOException("OLE2 文档目录流损坏或为空")
            }

            data class DirEntry(
                val index: Int,
                val name: String,
                val objectType: Int,
                val leftSibling: Int,
                val rightSibling: Int,
                val childId: Int,
                val startSector: Int,
                val streamSize: Long
            )

            val entryCount = dirBytes.size / 128
            val entries = ArrayList<DirEntry>(entryCount)
            for (i in 0 until entryCount) {
                val base = i * 128
                val nameLenBytes = readUInt16LE(dirBytes, base + 0x40)
                val rawNameBytes = (nameLenBytes - 2).coerceIn(0, 62)
                val name = if (rawNameBytes >= 2) {
                    String(dirBytes, base, rawNameBytes and 0xFFFE, StandardCharsets.UTF_16LE)
                        .trimEnd('\u0000')
                } else {
                    ""
                }
                val objectType = dirBytes[base + 0x42].toInt() and 0xFF
                val leftSibling = readInt32LE(dirBytes, base + 0x44)
                val rightSibling = readInt32LE(dirBytes, base + 0x48)
                val childId = readInt32LE(dirBytes, base + 0x4C)
                val startSector = readInt32LE(dirBytes, base + 0x74)
                // In CFB v3, high 32 bits of streamSize (0x7C..0x7F) may contain undefined bytes!
                val streamSize = if (majorVersion >= 4) {
                    readInt64LE(dirBytes, base + 0x78).coerceAtLeast(0L)
                } else {
                    readUInt32LE(dirBytes, base + 0x78)
                }
                entries.add(
                    DirEntry(
                        index = i,
                        name = name,
                        objectType = objectType,
                        leftSibling = leftSibling,
                        rightSibling = rightSibling,
                        childId = childId,
                        startSector = startSector,
                        streamSize = streamSize
                    )
                )
            }

            // 4. Read Root Entry's MiniStream & MiniFAT
            val rootEntry = entries.firstOrNull { it.objectType == 5 } ?: entries.first()
            val miniStream = if (isRegularSector(rootEntry.startSector) && rootEntry.streamSize > 0L) {
                readRegularStream(rootEntry.startSector, rootEntry.streamSize)
            } else {
                ByteArray(0)
            }

            val miniFat: IntArray = if (isRegularSector(firstMiniFatSector) && numMiniFatSectors > 0) {
                val miniFatBytes = readRegularStream(
                    firstMiniFatSector,
                    numMiniFatSectors.toLong() * sectorSize.toLong()
                )
                IntArray(miniFatBytes.size / 4) { i -> readInt32LE(miniFatBytes, i * 4) }
            } else {
                IntArray(0)
            }

            fun readMiniStream(startSector: Int, expectedSize: Long): ByteArray {
                if (!isRegularSector(startSector) || expectedSize <= 0L || miniStream.isEmpty()) {
                    return ByteArray(0)
                }
                val out = ByteArrayOutputStream(expectedSize.coerceAtMost(miniStream.size.toLong()).toInt())
                var cur = startSector
                var remaining = expectedSize
                val visited = HashSet<Int>()
                while (isRegularSector(cur) && remaining > 0L && visited.add(cur)) {
                    val off = cur.toLong() * miniSectorSize.toLong()
                    if (off < 0L || off >= miniStream.size.toLong()) break
                    val avail = (miniStream.size.toLong() - off).coerceAtMost(miniSectorSize.toLong())
                    val toCopy = min(avail, remaining).toInt()
                    if (toCopy <= 0) break
                    out.write(miniStream, off.toInt(), toCopy)
                    remaining -= toCopy
                    if (cur < 0 || cur >= miniFat.size) break
                    cur = miniFat[cur]
                }
                return out.toByteArray()
            }

            fun readEntryData(entry: DirEntry): ByteArray {
                if (entry.streamSize <= 0L) return ByteArray(0)
                return if (entry.streamSize < miniStreamCutoff && miniStream.isNotEmpty() && miniFat.isNotEmpty()) {
                    readMiniStream(entry.startSector, entry.streamSize)
                } else {
                    readRegularStream(entry.startSector, entry.streamSize)
                }
            }

            // 5. Traverse Directory tree from rootEntry.childId to preserve top-level vs nested paths
            val topLevel = linkedMapOf<String, ByteArray>()
            val allByPath = linkedMapOf<String, ByteArray>()
            val visitedNodes = HashSet<Int>()

            fun collectTree(nodeId: Int, prefix: String) {
                if (nodeId < 0 || nodeId >= entries.size || nodeId == NOSTREAM || !visitedNodes.add(nodeId)) return
                val entry = entries[nodeId]
                collectTree(entry.leftSibling, prefix)
                collectTree(entry.rightSibling, prefix)

                if (entry.name.isNotEmpty()) {
                    val fullPath = if (prefix.isEmpty()) entry.name else "$prefix/${entry.name}"
                    when (entry.objectType) {
                        2 -> { // Stream
                            val data = readEntryData(entry)
                            allByPath[fullPath] = data
                            if (prefix.isEmpty()) {
                                topLevel[entry.name] = data
                            }
                        }
                        1 -> { // Storage
                            collectTree(entry.childId, fullPath)
                        }
                    }
                }
            }

            if (rootEntry.childId in 0 until entries.size) {
                collectTree(rootEntry.childId, "")
            }

            // Fallback: if a quirky OLE2 writer left broken sibling links, still recover unvisited streams
            for (entry in entries) {
                if (entry.objectType == 2 && entry.name.isNotEmpty() && entry.index !in visitedNodes) {
                    val data = readEntryData(entry)
                    allByPath.putIfAbsent(entry.name, data)
                    topLevel.putIfAbsent(entry.name, data)
                }
            }

            return Ole2CompoundFile(topLevel, allByPath)
        }

        private fun isRegularSector(sectorId: Int): Boolean {
            return sectorId >= 0 && (sectorId.toLong() and 0xFFFFFFFFL) <= (MAXREGSECT.toLong() and 0xFFFFFFFFL)
        }

        internal fun readUInt16LE(buf: ByteArray, offset: Int): Int {
            if (offset < 0 || offset + 2 > buf.size) return 0
            return (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8)
        }

        internal fun readInt16LE(buf: ByteArray, offset: Int): Int {
            return readUInt16LE(buf, offset).toShort().toInt()
        }

        internal fun readInt32LE(buf: ByteArray, offset: Int): Int {
            if (offset < 0 || offset + 4 > buf.size) return 0
            return (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                ((buf[offset + 3].toInt() and 0xFF) shl 24)
        }

        internal fun readUInt32LE(buf: ByteArray, offset: Int): Long {
            return readInt32LE(buf, offset).toLong() and 0xFFFFFFFFL
        }

        private fun readInt64LE(buf: ByteArray, offset: Int): Long {
            if (offset < 0 || offset + 8 > buf.size) return 0L
            val lo = readUInt32LE(buf, offset)
            val hi = readUInt32LE(buf, offset + 4)
            return (hi shl 32) or lo
        }
    }
}
