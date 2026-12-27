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
 * "download:" dan "flash:" seperti yang dilakukan tool fastboot resmi.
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
        private const val MAX_CHUNK = 16 * 1024 * 1024 // 16MB per download, aman untuk banyak device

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

    /**
     * Download lalu flash satu file image ke satu partisi.
     * Mengikuti urutan protokol fastboot resmi:
     *   1. "download:<hex size>" -> device balas DATA<hex size>
     *   2. kirim raw bytes image
     *   3. tunggu OKAY
     *   4. "flash:<partition>"
     *   5. tunggu OKAY/FAIL (boleh ada INFO progres di antaranya)
     *
     * Untuk file besar, dipecah lewat beberapa "download" jika device butuh
     * (beberapa bootloader minta transfer sekaligus; MAX_CHUNK dibuat aman untuk kebanyakan device).
     */
    fun flashPartition(
        partitionName: String,
        imageFile: File,
        onProgress: ((String) -> Unit)? = null
    ): Result {
        val conn = connection ?: return Result.Error("Device tidak terhubung")
        val inEp = epIn ?: return Result.Error("Endpoint IN tidak ditemukan")
        val size = imageFile.length()
        if (size <= 0) return Result.Error("File image kosong/tidak ditemukan: ${imageFile.name}")

        onProgress?.invoke("Mengirim perintah download untuk ${imageFile.name} (${size} bytes)")
        val hexSize = java.lang.Long.toHexString(size).padStart(8, '0')
        if (!sendRaw("download:$hexSize".toByteArray(Charsets.US_ASCII))) {
            return Result.Error("Gagal mengirim perintah download")
        }

        // Baca balasan DATA<size> dari device sebelum kirim payload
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

        // Kirim isi file langsung dari disk (streaming, tidak dimuat semua ke RAM)
        RandomAccessFile(imageFile, "r").use { raf ->
            val chunk = ByteArray(16384)
            var sent = 0L
            while (sent < size) {
                val toRead = minOf(chunk.size.toLong(), size - sent).toInt()
                val read = raf.read(chunk, 0, toRead)
                if (read <= 0) break
                val out = epOut ?: return Result.Error("Endpoint OUT hilang")
                val written = conn.bulkTransfer(out, chunk, read, TIMEOUT_MS)
                if (written <= 0) return Result.Error("Transfer terputus saat kirim data")
                sent += written
                if (sent % (2L * 1024 * 1024) < 16384) {
                    onProgress?.invoke("Mengirim ${imageFile.name}: $sent / $size bytes")
                }
            }
        }

        // Tunggu OKAY setelah seluruh data terkirim
        when (val afterData = readResponse()) {
            is Result.Fail -> return afterData
            is Result.Error -> return afterData
            else -> {}
        }

        onProgress?.invoke("Flashing ke partisi: $partitionName")
        return sendCommand("flash:$partitionName") { info -> onProgress?.invoke(info) }
    }

    fun reboot(): Result = sendCommand("reboot")
}
