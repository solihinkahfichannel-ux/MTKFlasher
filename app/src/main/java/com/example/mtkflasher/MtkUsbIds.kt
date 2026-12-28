package com.example.mtkflasher

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice

/**
 * VID/PID & konstanta interface USB MediaTek.
 *
 * Saat HP MTK bootloop, chip bisa jatuh ke mode "preloader" yang membuka
 * port serial CDC ACM (VID 0x0E8D, PID 0x2000/0x0003). Mengirim teks
 * "FASTBOOT" ke port ini memberi tahu preloader untuk lanjut boot ke mode
 * fastboot, bukan melanjutkan boot normal yang gagal.
 *
 * Ini BUKAN bypass otentikasi: tidak menyentuh verifikasi signature, tidak
 * memerlukan DA, dan tidak mengubah status lock bootloader. Setelah masuk
 * fastboot, flashing tetap tunduk ke aturan fastboot normal (perlu unlock
 * kalau bootloader-nya locked).
 */
object MtkUsbIds {
    const val VID = 0x0E8D

    val PRELOADER_PIDS = setOf(0x0003, 0x2000)

    const val FASTBOOT_SUBCLASS = 0x42
    const val FASTBOOT_PROTOCOL = 0x03

    fun isPreloaderPid(pid: Int): Boolean = pid in PRELOADER_PIDS

    fun isFastbootInterfaceDesc(interfaceClass: Int, subclass: Int, protocol: Int): Boolean =
        interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC &&
            subclass == FASTBOOT_SUBCLASS &&
            protocol == FASTBOOT_PROTOCOL
}

fun UsbDevice.hasFastbootInterfaceDesc(): Boolean {
    for (i in 0 until interfaceCount) {
        val intf = getInterface(i)
        if (MtkUsbIds.isFastbootInterfaceDesc(intf.interfaceClass, intf.interfaceSubclass, intf.interfaceProtocol)) {
            return true
        }
    }
    return false
}

fun UsbDevice.isMtkPreloader(): Boolean = vendorId == MtkUsbIds.VID && MtkUsbIds.isPreloaderPid(productId)

fun UsbDevice.isMtkFastboot(): Boolean = vendorId == MtkUsbIds.VID && hasFastbootInterfaceDesc()
