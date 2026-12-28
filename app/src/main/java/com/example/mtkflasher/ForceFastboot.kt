package com.example.mtkflasher

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

/**
 * Teknik "force fastboot" untuk HP MediaTek yang soft-brick/bootloop:
 * saat chip jatuh ke mode preloader (sebelum OS dimuat), ia membuka port
 * serial CDC ACM sebentar. Mengirim teks "FASTBOOT" berulang ke port itu
 * memberi tahu preloader untuk melanjutkan boot ke mode fastboot alih-alih
 * mencoba boot normal yang gagal — sama seperti kombinasi tombol hardware,
 * cuma lewat software. Tidak ada bypass otentikasi di sini.
 */
object ForceFastboot {

    private const val BAUD_RATE = 115200
    private const val WRITE_TIMEOUT_MS = 200
    private const val READ_TIMEOUT_MS = 100
    private const val BURST_INTERVAL_MS = 50L
    private const val MAX_BURST_MS = 15_000L

    private class Session(
        val connection: UsbDeviceConnection,
        val port: UsbSerialPort,
    ) : AutoCloseable {
        override fun close() {
            try { port.close() } catch (_: Exception) {}
            try { connection.close() } catch (_: Exception) {}
        }
    }

    private fun findMtkDevice(usbManager: UsbManager, vid: Int, pid: Int): UsbDevice? {
        usbManager.deviceList.values.firstOrNull { it.vendorId == vid && it.productId == pid }?.let { return it }
        return usbManager.deviceList.values.firstOrNull { it.vendorId == vid && it.hasFastbootInterfaceDesc() }
    }

    private fun openPreloaderSession(usbManager: UsbManager, device: UsbDevice): Session? {
        var conn: UsbDeviceConnection? = null
        var port: UsbSerialPort? = null
        return try {
            val driver = CdcAcmSerialDriver(device)
            conn = usbManager.openDevice(device) ?: return null
            port = driver.ports[0]
            port.open(conn)
            port.setParameters(BAUD_RATE, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            Session(conn, port)
        } catch (e: Exception) {
            try { port?.close() } catch (_: Exception) {}
            try { conn?.close() } catch (_: Exception) {}
            null
        }
    }

    /**
     * Kirim burst "FASTBOOT" ke [initialDevice] (harus device preloader MTK) sampai
     * device itu muncul kembali dalam mode fastboot, atau sampai timeout.
     * Mengembalikan UsbDevice yang sudah dalam mode fastboot, atau null kalau gagal/timeout.
     * Harus dipanggil dari coroutine di Dispatchers.IO.
     */
    suspend fun burstUntilFastboot(
        usbManager: UsbManager,
        initialDevice: UsbDevice,
        onLog: (String) -> Unit,
    ): UsbDevice? {
        val vid = initialDevice.vendorId
        val pid = initialDevice.productId
        var session: Session? = null
        var attempt = 0
        val startTime = System.currentTimeMillis()

        onLog("[FORCE-FASTBOOT] Mulai mengirim burst FASTBOOT ke preloader...")

        try {
            while (coroutineContext.isActive) {
                if (System.currentTimeMillis() - startTime > MAX_BURST_MS) {
                    onLog("[FORCE-FASTBOOT] Timeout, device tidak masuk mode fastboot.")
                    return null
                }

                val currentDevice = findMtkDevice(usbManager, vid, pid)
                if (currentDevice == null) {
                    session?.close()
                    session = null
                    onLog("[FORCE-FASTBOOT] Device hilang dari USB, menunggu reconnect...")
                    delay(300)
                    continue
                }

                if (currentDevice.hasFastbootInterfaceDesc()) {
                    onLog("[FORCE-FASTBOOT] Berhasil! Device sekarang dalam mode fastboot.")
                    session?.close()
                    return currentDevice
                }

                attempt++
                if (attempt % 10 == 0) {
                    onLog("[FORCE-FASTBOOT] Percobaan ke-$attempt...")
                }

                if (session == null) {
                    session = openPreloaderSession(usbManager, currentDevice)
                    if (session == null) {
                        delay(BURST_INTERVAL_MS)
                        continue
                    }
                }

                val sent = try {
                    val cmd = "FASTBOOT".toByteArray(Charsets.US_ASCII)
                    session.port.write(cmd, WRITE_TIMEOUT_MS)
                    val resp = ByteArray(64)
                    session.port.read(resp, READ_TIMEOUT_MS)
                    true
                } catch (e: Exception) {
                    session?.close()
                    session = null
                    false
                }

                if (!sent) {
                    delay(BURST_INTERVAL_MS)
                    continue
                }

                delay(BURST_INTERVAL_MS)
            }
            return null
        } finally {
            session?.close()
        }
    }
}
