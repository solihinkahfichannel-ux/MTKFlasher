package com.example.mtkflasher

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.File
import java.io.RandomAccessFile

/**
 * Implementasi protokol fastboot standar (dipakai juga oleh fastboot.exe resmi Android).
 * Tidak ada bypass otentikasi apa pun di sini: ini murni mengirim perintah
 * "download:" dan "flash:" seperti yang dilakukan tool fastboot resmi, termasuk
 * pemecahan partisi besar (mis. super.img) lewat format Android Sparse Image resmi,
 * sama seperti yang dilakukan fastboot.exe asli saat device punya batas max-download-size.
 *
 * HP target harus sudah dalam mode fastboot/bootloader (reboot manual atau via adb).
 */
class FastbootClient(
    private val usbManager: UsbManager,
    private val device: UsbDevice
) {
    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null

    companion object {
        private const val TIMEOUT_MS = 10_000
        private const val SPARSE_BLOCK_SIZE = 4096L
        private const val SPARSE_FILE_HDR_SZ = 28
        private const val SPARSE_CHUNK_HDR_SZ = 12
        private const val SPARSE_MAGIC = 0xED26FF3AL
        private const val CHUNK_TYPE_RAW = 0xCAC1
        private const val CHUNK_TYPE_DONT_CARE = 0xCAC3

        /** Cari interface fastboot standar: class 0xFF (vendor specific), subclass 0x42, protocol 0x03 */
        fun findFastbootInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC &&
                    intf.interfaceSubclass == 0x42 &&
                    intf.interfaceProtocol == 0x03
                ) {
                    return intf
                }
            }
            return null
        }

        private fun le16(v: Int): ByteArray =
            byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

        private fun le32(v: Long): ByteArray =
            byteArrayOf(
                (v and 0xFF).toByte(),
                ((v shr 8) and 0xFF).toByte(),
                ((v shr 16) and 0xFF).toByte(),
                ((v shr 24) and 0xFF).toByte()
            )
    }

    sealed class Result {
        data class Okay(val message: String) : Result()
        data class Fail(val message: String) : Result()
        data class Info(val message: String) : Result()
        data class Error(val message: String) : Result()
    }

    fun open(): Boolean {
        val intf = findFastbootInterface(device) ?: return false
        usbInterface = intf

        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep
                if (ep.direction == UsbConstants.USB_DIR_OUT) epOut = ep
            }
        }
        if (epIn == null || epOut == null) return false

        val conn = usbManager.openDevice(device) ?: return false
        if (!conn.claimInterface(intf, true)) {
            conn.close()
            return false
        }
        connection = conn
        return true
    }

    fun close() {
        try {
            usbInterface?.let { connection?.releaseInterface(it) }
        } catch (_: Exception) {}
        connection?.close()
        connection = null
    }

    private fun sendRaw(bytes: ByteArray): Boolean {
        val conn = connection ?: return false
        val out = epOut ?: return false
        var offset = 0
        while (offset < bytes.size) {
            val len = minOf(16384, bytes.size - offset)
            val sent = conn.bulkTransfer(out, bytes, offset, len, TIMEOUT_MS)
            if (sent <= 0) return false
            offset += sent
        }
        return true
    }

    private fun readResponse(): Result {
        val conn = connection ?: return Result.Error("Device tidak terhubung")
        val inEp = epIn ?: return Result.Error("Endpoint IN tidak ditemukan")
        val buf = ByteArray(4096)
        val n = conn.bulkTransfer(inEp, buf, buf.size, TIMEOUT_MS)
        if (n < 4) return Result.Error("Respons terlalu pendek / timeout")
        val header = String(buf, 0, 4, Charsets.US_ASCII)
        val msg = String(buf, 4, n - 4, Charsets.US_ASCII)
        return when (header) {
            "OKAY" -> Result.Okay(msg)
            "FAIL" -> Result.Fail(msg)
            "INFO" -> Result.Info(msg)
            else -> Result.Error("Header tidak dikenal: $header")
        }
    }

    /** Kirim satu command text (mis. "getvar:product", "flash:boot") dan baca respons (bisa banyak INFO sebelum OKAY/FAIL) */
    fun sendCommand(cmd: String, onInfo: ((String) -> Unit)? = null): Result {
        if (!sendRaw(cmd.toByteArray(Charsets.US_ASCII))) {
            return Result.Error("Gagal mengirim command: $cmd")
        }
        while (true) {
            when (val r = readResponse()) {
                is Result.Info -> onInfo?.invoke(r.message)
                else -> return r
            }
        }
    }

    /** Ambil batas ukuran satu kali "download" dari device (getvar:max-download-size). Null kalau gagal. */
    fun getMaxDownloadSize(): Long? {
        val result = sendCommand("getvar:max-download-size")
        val raw = when (result) {
            is Result.Okay -> result.message
            else -> return null
        }
        val trimmed = raw.trim()
        return try {
            if (trimmed.startsWith("0x", ignoreCase = true)) {
                trimmed.substring(2).toLong(16)
            } else {
                trimmed.toLongOrNull() ?: trimmed.toLong(16)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Download [totalSize] byte yang disuplai oleh [writeData] (dipanggil untuk menulis
     * seluruh payload lewat [writeChunk]), lalu kirim "flash:<partitionName>".
     * Ini inti protokol fastboot "download" + "flash" yang dipakai baik untuk
     * file biasa maupun untuk satu bagian sparse image.
     */
    private fun downloadAndFlash(
        partitionName: String,
        totalSize: Long,
        onProgress: ((String) -> Unit)?,
        writeData: (writeChunk: (ByteArray, Int) -> Boolean) -> Boolean
    ): Result {
        val conn = connection ?: return Result.Error("Device tidak terhubung")
        val inEp = epIn ?: return Result.Error("Endpoint IN tidak ditemukan")

        val hexSize = java.lang.Long.toHexString(totalSize).padStart(8, '0')
        if (!sendRaw("download:$hexSize".toByteArray(Charsets.US_ASCII))) {
            return Result.Error("Gagal mengirim perintah download")
        }

        val headerBuf = ByteArray(4096)
        val n = conn.bulkTransfer(inEp, headerBuf, headerBuf.size, TIMEOUT_MS)
        if (n < 4) return Result.Error("Device tidak merespons perintah download")
        val header = String(headerBuf, 0, 4, Charsets.US_ASCII)
        if (header == "FAIL") {
            return Result.Fail(String(headerBuf, 4, n - 4, Charsets.US_ASCII))
        }
        if (header != "DATA") {
            return Result.Error("Respons tak terduga saat download: $header")
        }

        val writeChunk: (ByteArray, Int) -> Boolean = chunk@{ chunk, len ->
            val out = epOut ?: return@chunk false
            var offset = 0
            while (offset < len) {
                val toSend = minOf(16384, len - offset)
                val written = conn.bulkTransfer(out, chunk, offset, toSend, TIMEOUT_MS)
                if (written <= 0) return@chunk false
                offset += written
            }
            true
        }

        val ok = writeData(writeChunk)
        if (!ok) return Result.Error("Transfer terputus saat kirim data")

        when (val afterData = readResponse()) {
            is Result.Fail -> return afterData
            is Result.Error -> return afterData
            else -> {}
        }

        onProgress?.invoke("Flashing ke partisi: $partitionName")
        return sendCommand("flash:$partitionName") { info -> onProgress?.invoke(info) }
    }

    /**
     * Download lalu flash satu file image ke satu partisi dalam satu kali kirim.
     * Mengikuti urutan protokol fastboot resmi:
     *   1. "download:<hex size>" -> device balas DATA<hex size>
     *   2. kirim raw bytes image
     *   3. tunggu OKAY
     *   4. "flash:<partition>"
     *   5. tunggu OKAY/FAIL (boleh ada INFO progres di antaranya)
     *
     * Dipakai kalau ukuran file TIDAK melebihi max-download-size device.
     * Untuk file yang lebih besar, pakai [flashPartitionSparseSplit].
     */
    fun flashPartition(
        partitionName: String,
        imageFile: File,
        onProgress: ((String) -> Unit)? = null
    ): Result {
        val size = imageFile.length()
        if (size <= 0) return Result.Error("File image kosong/tidak ditemukan: ${imageFile.name}")

        onProgress?.invoke("Mengirim perintah download untuk ${imageFile.name} (${size} bytes)")

        return downloadAndFlash(partitionName, size, onProgress) { writeChunk ->
            RandomAccessFile(imageFile, "r").use { raf ->
                val chunk = ByteArray(16384)
                var sent = 0L
                while (sent < size) {
                    val toRead = minOf(chunk.size.toLong(), size - sent).toInt()
                    val read = raf.read(chunk, 0, toRead)
                    if (read <= 0) return@use false
                    if (!writeChunk(chunk, read)) return@use false
                    sent += read
                    if (sent % (2L * 1024 * 1024) < 16384) {
                        onProgress?.invoke("Mengirim ${imageFile.name}: $sent / $size bytes")
                    }
                }
                true
            }
        }
    }

    /**
     * Flash image RAW yang lebih besar dari max-download-size device, dengan memecahnya
     * jadi beberapa bagian format Android Sparse Image (format resmi Android, dipakai
     * juga oleh fastboot.exe asli saat split image besar seperti super.img).
     *
     * Tiap bagian adalah sparse image valid tersendiri: diawali chunk "don't care"
     * yang mewakili blok-blok sebelum bagian ini (supaya device menulis di offset
     * yang benar), lalu chunk "raw" berisi data sesungguhnya untuk bagian ini.
     */
    fun flashPartitionSparseSplit(
        partitionName: String,
        imageFile: File,
        maxChunkBytes: Long,
        onProgress: ((String) -> Unit)? = null
    ): Result {
        val fileSize = imageFile.length()
        if (fileSize <= 0) return Result.Error("File image kosong/tidak ditemukan: ${imageFile.name}")

        val blkSz = SPARSE_BLOCK_SIZE
        val totalBlocksFull = (fileSize + blkSz - 1) / blkSz

        // Ruang yang tersisa untuk data mentah per bagian, setelah dikurangi header
        // sparse (28) + header chunk "don't care" (12, kalau ada) + header chunk raw (12).
        val overheadWithSkip = SPARSE_FILE_HDR_SZ + SPARSE_CHUNK_HDR_SZ + SPARSE_CHUNK_HDR_SZ
        val rawBlocksPerSplit = maxOf(1L, (maxChunkBytes - overheadWithSkip) / blkSz)

        var blockOffset = 0L
        var splitIndex = 0
        val totalSplits = ((totalBlocksFull + rawBlocksPerSplit - 1) / rawBlocksPerSplit).coerceAtLeast(1)

        RandomAccessFile(imageFile, "r").use { raf ->
            while (blockOffset < totalBlocksFull) {
                splitIndex++
                val skipBlocks = blockOffset
                val rawBlocksThis = minOf(rawBlocksPerSplit, totalBlocksFull - blockOffset)
                val hasSkip = skipBlocks > 0

                val totalBlksThisSplit = skipBlocks + rawBlocksThis
                val totalChunksThisSplit = if (hasSkip) 2 else 1

                val fileHeader = SPARSE_MAGIC.let { magic ->
                    le32(magic) + le16(1) + le16(0) + le16(SPARSE_FILE_HDR_SZ) + le16(SPARSE_CHUNK_HDR_SZ) +
                        le32(blkSz) + le32(totalBlksThisSplit) + le32(totalChunksThisSplit.toLong()) + le32(0)
                }

                val skipChunkHeader = if (hasSkip) {
                    le16(CHUNK_TYPE_DONT_CARE) + le16(0) + le32(skipBlocks) + le32(SPARSE_CHUNK_HDR_SZ.toLong())
                } else ByteArray(0)

                val rawDataBytes = rawBlocksThis * blkSz
                val rawChunkHeader = le16(CHUNK_TYPE_RAW) + le16(0) + le32(rawBlocksThis) +
                    le32((SPARSE_CHUNK_HDR_SZ + rawDataBytes))

                val headerBytesCombined = fileHeader + skipChunkHeader + rawChunkHeader
                val totalSparseSize = headerBytesCombined.size + rawDataBytes

                onProgress?.invoke(
                    "Bagian $splitIndex/$totalSplits untuk $partitionName " +
                        "(${rawDataBytes} bytes data, offset blok $skipBlocks)"
                )

                val fileByteOffset = skipBlocks * blkSz
                val result = downloadAndFlash(partitionName, totalSparseSize, onProgress) { writeChunk ->
                    if (!writeChunk(headerBytesCombined, headerBytesCombined.size)) return@downloadAndFlash false

                    raf.seek(fileByteOffset)
                    val chunk = ByteArray(16384)
                    var sentThisSplit = 0L
                    while (sentThisSplit < rawDataBytes) {
                        val remaining = rawDataBytes - sentThisSplit
                        val toRead = minOf(chunk.size.toLong(), remaining).toInt()
                        val read = if (fileByteOffset + sentThisSplit < fileSize) {
                            raf.read(chunk, 0, toRead)
                        } else {
                            -1
                        }
                        if (read <= 0) {
                            // Lewati batas akhir file asli (blok terakhir yang tidak penuh): isi nol.
                            java.util.Arrays.fill(chunk, 0, toRead, 0.toByte())
                            if (!writeChunk(chunk, toRead)) return@downloadAndFlash false
                        } else {
                            if (read < toRead) {
                                java.util.Arrays.fill(chunk, read, toRead, 0.toByte())
                            }
                            if (!writeChunk(chunk, toRead)) return@downloadAndFlash false
                        }
                        sentThisSplit += toRead
                        if (sentThisSplit % (4L * 1024 * 1024) < 16384) {
                            onProgress?.invoke("  ...bagian $splitIndex: $sentThisSplit / $rawDataBytes bytes")
                        }
                    }
                    true
                }

                when (result) {
                    is Result.Fail, is Result.Error -> return result
                    else -> {}
                }

                blockOffset += rawBlocksThis
            }
        }

        return Result.Okay("")
    }

    fun reboot(): Result = sendCommand("reboot")
}
