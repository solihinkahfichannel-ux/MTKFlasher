package com.example.mtkflasher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

class MainActivity : AppCompatActivity() {

    private lateinit var btnPickFolder: Button
    private lateinit var btnFlash: Button
    private lateinit var listPartitions: ListView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var tvConnectionStatus: TextView
    private lateinit var btnCheckConnection: Button
    private lateinit var etCommand: EditText
    private lateinit var btnSendCommand: Button
    private lateinit var btnForceFastboot: Button

    private var scatterInfo: ScatterInfo? = null
    private var matchedImages: Map<String, File> = emptyMap()
    private var workDir: File? = null
    private lateinit var partitionAdapter: ArrayAdapter<String>
    private val partitionNames = mutableListOf<String>()

    private val usbManager by lazy { getSystemService(Context.USB_SERVICE) as UsbManager }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.example.mtkflasher.USB_PERMISSION"
        private const val REQUEST_CODE_PICK_FOLDER = 1001
    }

    // Menyimpan aksi apa yang sedang menunggu izin USB diberikan: "flash", "check", atau "terminal"
    private var pendingAction: String? = null
    private var pendingCommand: String? = null

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                synchronized(this) {
                    val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null) {
                        when (pendingAction) {
                            "flash" -> doFlash(device)
                            "check" -> queryDeviceInfo(device)
                            "terminal" -> {
                                val cmd = pendingCommand
                                if (cmd != null) runCommandOnDevice(device, cmd)
                            }
                            "force_fastboot" -> runForceFastbootOnDevice(device)
                        }
                    } else {
                        log("Izin USB ditolak.")
                        updateStatus("Izin USB ditolak oleh pengguna.")
                    }
                    pendingAction = null
                    pendingCommand = null
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE_PICK_FOLDER) return
        if (resultCode != android.app.Activity.RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            showError("Mengambil izin folder", e)
        }
        CoroutineScope(Dispatchers.Main).launch {
            try {
                importFolder(uri)
            } catch (e: Exception) {
                showError("Membaca folder/scatter file", e)
            }
        }
    }

    /** Tampilkan error sebagai dialog yang bisa di-screenshot, bukan cuma force-close diam-diam. */
    private fun showError(context: String, e: Throwable) {
        Log.e("MTKFlasher", context, e)
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        runOnUiThread {
            try {
                AlertDialog.Builder(this)
                    .setTitle("Error: $context")
                    .setMessage(sw.toString().take(3000))
                    .setPositiveButton("OK", null)
                    .show()
            } catch (_: Exception) {
                // Activity mungkin sudah tidak valid; abaikan.
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Tangkap semua crash yang tidak terduga supaya muncul dialog, bukan force-close diam-diam.
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            Log.e("MTKFlasher", "FATAL UNCAUGHT", e)
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                File(cacheDir, "last_crash.txt").writeText(sw.toString())
            } catch (_: Exception) {}
            previousHandler?.uncaughtException(thread, e)
        }

        setContentView(R.layout.activity_main)

        btnPickFolder = findViewById(R.id.btnPickFolder)
        btnFlash = findViewById(R.id.btnFlash)
        listPartitions = findViewById(R.id.listPartitions)
        logView = findViewById(R.id.logView)
        logScroll = findViewById(R.id.logScroll)
        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        btnCheckConnection = findViewById(R.id.btnCheckConnection)
        etCommand = findViewById(R.id.etCommand)
        btnSendCommand = findViewById(R.id.btnSendCommand)
        btnForceFastboot = findViewById(R.id.btnForceFastboot)

        partitionAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_multiple_choice,
            partitionNames
        )
        listPartitions.adapter = partitionAdapter
        listPartitions.choiceMode = ListView.CHOICE_MODE_MULTIPLE

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        registerReceiver(usbPermissionReceiver, filter)

        // Pantau otomatis saat device USB dicolok/dicabut supaya status ter-update sendiri
        val usbAttachFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        registerReceiver(usbAttachReceiver, usbAttachFilter)

        btnPickFolder.setOnClickListener {
            try {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                startActivityForResult(intent, REQUEST_CODE_PICK_FOLDER)
            } catch (e: Exception) {
                showError("Membuka pemilih folder", e)
            }
        }

        btnFlash.setOnClickListener {
            try {
                startFlashFlow()
            } catch (e: Exception) {
                showError("Memulai proses flash", e)
            }
        }

        btnCheckConnection.setOnClickListener {
            try {
                checkConnection()
            } catch (e: Exception) {
                showError("Mengecek koneksi", e)
            }
        }

        btnSendCommand.setOnClickListener {
            try {
                val raw = etCommand.text.toString().trim()
                if (raw.isEmpty()) return@setOnClickListener
                val cmd = normalizeCommand(raw)
                log("> $raw")
                sendTerminalCommand(cmd)
            } catch (e: Exception) {
                showError("Mengirim perintah terminal", e)
            }
        }

        btnForceFastboot.setOnClickListener {
            try {
                startForceFastbootFlow()
            } catch (e: Exception) {
                showError("Force fastboot", e)
            }
        }

        btnFlash.isEnabled = false
        log("Pilih folder yang berisi scatter file (.txt) dan semua file image-nya.")
        checkConnection()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(usbPermissionReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(usbAttachReceiver) } catch (_: Exception) {}
    }

    private val usbAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> checkConnection()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> updateStatus("Device dicabut.")
            }
        }
    }

    private fun log(msg: String) {
        runOnUiThread {
            logView.append("$msg\n")
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun updateStatus(msg: String) {
        runOnUiThread {
            tvConnectionStatus.text = "Status: $msg"
        }
    }

    /** Ubah input gaya "fastboot CLI" (mis. "getvar product") ke format protokol asli ("getvar:product"). */
    private fun normalizeCommand(raw: String): String {
        if (raw.startsWith("getvar ", ignoreCase = true)) {
            val arg = raw.substringAfter(" ").trim()
            return "getvar:$arg"
        }
        return raw
    }

    // ===================== FITUR 2: INFO KONEKSI =====================

    /** Cek apakah ada device USB tersambung dan apakah device itu dalam mode fastboot. */
    private fun checkConnection() {
        val devices = usbManager.deviceList.values
        if (devices.isEmpty()) {
            updateStatus("Tidak ada device USB yang terhubung.")
            return
        }

        val fastbootDevice = devices.firstOrNull { d -> FastbootClient.findFastbootInterface(d) != null }
        if (fastbootDevice == null) {
            updateStatus("${devices.size} device USB terhubung, tapi tidak ada yang dalam mode fastboot/bootloader.")
            return
        }

        if (usbManager.hasPermission(fastbootDevice)) {
            queryDeviceInfo(fastbootDevice)
        } else {
            updateStatus("Device fastboot terdeteksi (vendorId=${fastbootDevice.vendorId}, productId=${fastbootDevice.productId}). Meminta izin USB...")
            pendingAction = "check"
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION),
                PendingIntent.FLAG_IMMUTABLE
            )
            usbManager.requestPermission(fastbootDevice, pi)
        }
    }

    /** Buka koneksi singkat ke device untuk ambil info product/serial, lalu tutup lagi. */
    private fun queryDeviceInfo(device: UsbDevice) {
        updateStatus("Device fastboot terdeteksi, mengambil info...")
        CoroutineScope(Dispatchers.IO).launch {
            val client = FastbootClient(usbManager, device)
            if (!client.open()) {
                updateStatus("Device fastboot terdeteksi tapi gagal membuka koneksi USB.")
                return@launch
            }

            var product = "?"
            var serial = "?"
            when (val r1 = client.sendCommand("getvar:product")) {
                is FastbootClient.Result.Okay -> product = r1.message
                else -> {}
            }
            when (val r2 = client.sendCommand("getvar:serialno")) {
                is FastbootClient.Result.Okay -> serial = r2.message
                else -> {}
            }
            client.close()

            updateStatus("Terhubung (fastboot) — product: $product, serial: $serial")
        }
    }

    // ===================== FITUR 1: TERMINAL PERINTAH MANUAL =====================

    private fun sendTerminalCommand(cmd: String) {
        val device = usbManager.deviceList.values.firstOrNull { d ->
            FastbootClient.findFastbootInterface(d) != null
        }
        if (device == null) {
            log("Tidak ada device dalam mode fastboot yang terdeteksi.")
            return
        }
        if (usbManager.hasPermission(device)) {
            runCommandOnDevice(device, cmd)
        } else {
            pendingAction = "terminal"
            pendingCommand = cmd
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION),
                PendingIntent.FLAG_IMMUTABLE
            )
            usbManager.requestPermission(device, pi)
        }
    }

    private fun runCommandOnDevice(device: UsbDevice, cmd: String) {
        CoroutineScope(Dispatchers.IO).launch {
            val client = FastbootClient(usbManager, device)
            if (!client.open()) {
                log("Gagal membuka koneksi USB ke device.")
                return@launch
            }
            val result = client.sendCommand(cmd) { info -> log("INFO: $info") }
            when (result) {
                is FastbootClient.Result.Okay -> log("OKAY: ${result.message}")
                is FastbootClient.Result.Fail -> log("FAIL: ${result.message}")
                is FastbootClient.Result.Error -> log("ERROR: ${result.message}")
                else -> {}
            }
            client.close()
        }
    }

    // ===================== FITUR 3: FORCE FASTBOOT (HP SOFT BRICK/BOOTLOOP) =====================

    private fun startForceFastbootFlow() {
        val device = usbManager.deviceList.values.firstOrNull { it.isMtkPreloader() }
        if (device == null) {
            log("Tidak ada device MTK dalam mode preloader yang terdeteksi.")
            log("Colokkan HP yang bootloop/soft-brick lewat OTG — biasanya device akan muncul sebentar begitu dinyalakan/di-reboot.")
            return
        }
        if (usbManager.hasPermission(device)) {
            runForceFastbootOnDevice(device)
        } else {
            pendingAction = "force_fastboot"
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION),
                PendingIntent.FLAG_IMMUTABLE
            )
            usbManager.requestPermission(device, pi)
        }
    }

    private fun runForceFastbootOnDevice(device: UsbDevice) {
        btnForceFastboot.isEnabled = false
        CoroutineScope(Dispatchers.IO).launch {
            val fastbootDevice = ForceFastboot.burstUntilFastboot(usbManager, device) { msg -> log(msg) }
            withContext(Dispatchers.Main) {
                btnForceFastboot.isEnabled = true
                if (fastbootDevice != null) {
                    log("Device berhasil masuk mode fastboot. Sekarang bisa langsung dipakai Flash Sekarang / Terminal.")
                    checkConnection()
                } else {
                    log("Gagal memaksa device masuk mode fastboot. Coba lepas-pasang kabel OTG dan ulangi saat HP baru dinyalakan/di-reboot.")
                }
            }
        }
    }

    // ===================== IMPORT FOLDER & FLASH (fitur lama) =====================

    /** Salin scatter file + semua image dari folder yang dipilih user ke penyimpanan lokal app,
     *  supaya ScatterParser (yang pakai java.io.File biasa) bisa langsung baca. */
    private suspend fun importFolder(treeUri: Uri) {
        log("Menyalin file dari folder yang dipilih...")
        val localDir = File(cacheDir, "firmware_import").apply {
            deleteRecursively()
            mkdirs()
        }
        workDir = localDir

        val docTree = DocumentFile.fromTreeUri(this, treeUri)
        if (docTree == null) {
            log("Gagal membaca folder.")
            return
        }

        var scatterFile: File? = null

        withContext(Dispatchers.IO) {
            for (child in docTree.listFiles()) {
                val name = child.name ?: continue
                if (child.isDirectory) continue
                val dest = File(localDir, name)
                contentResolver.openInputStream(child.uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                if (name.endsWith("scatter.txt", ignoreCase = true) ||
                    name.contains("scatter", ignoreCase = true) && name.endsWith(".txt")
                ) {
                    scatterFile = dest
                }
            }
        }

        val sf = scatterFile
        if (sf == null) {
            log("Tidak menemukan file scatter (*.txt) di folder ini.")
            return
        }

        log("Scatter file ditemukan: ${sf.name}")
        val info = ScatterParser.parse(sf)
        scatterInfo = info
        matchedImages = ScatterParser.autoMatchImages(sf, info)

        partitionNames.clear()
        partitionNames.addAll(matchedImages.keys.sorted())
        partitionAdapter.notifyDataSetChanged()

        // default: centang semua partisi yang ketemu image-nya
        for (i in partitionNames.indices) {
            listPartitions.setItemChecked(i, true)
        }

        log("Platform: ${info.platform ?: "?"}, Project: ${info.projectName ?: "?"}")
        log("Total partisi di scatter: ${info.partitions.size}")
        log("Partisi yang otomatis cocok dengan file image: ${matchedImages.size}")
        matchedImages.forEach { (part, file) ->
            log("  - $part -> ${file.name} (${file.length()} bytes)")
        }

        btnFlash.isEnabled = matchedImages.isNotEmpty()
        if (matchedImages.isEmpty()) {
            log("Tidak ada partisi yang otomatis cocok. Pastikan nama file image di folder sama persis dengan file_name di scatter.")
        }
    }

    private fun startFlashFlow() {
        val device = usbManager.deviceList.values.firstOrNull { d ->
            FastbootClient.findFastbootInterface(d) != null
        }
        if (device == null) {
            log("Tidak ada device dalam mode fastboot/bootloader yang terdeteksi. Pastikan HP sudah di-reboot ke fastboot mode dan tersambung lewat OTG.")
            return
        }
        if (usbManager.hasPermission(device)) {
            doFlash(device)
        } else {
            pendingAction = "flash"
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION),
                PendingIntent.FLAG_IMMUTABLE
            )
            usbManager.requestPermission(device, pi)
        }
    }

    private fun doFlash(device: UsbDevice) {
        val checkedNames = partitionNames.filterIndexed { i, _ -> listPartitions.isItemChecked(i) }
        if (checkedNames.isEmpty()) {
            log("Tidak ada partisi yang dicentang.")
            return
        }

        btnFlash.isEnabled = false
        CoroutineScope(Dispatchers.IO).launch {
            val client = FastbootClient(usbManager, device)
            if (!client.open()) {
                log("Gagal membuka koneksi USB ke device (pastikan device dalam mode fastboot).")
                withContext(Dispatchers.Main) { btnFlash.isEnabled = true }
                return@launch
            }

            val maxDownloadSize = client.getMaxDownloadSize()
            if (maxDownloadSize != null) {
                log("Batas max-download-size device: $maxDownloadSize bytes")
            } else {
                log("Tidak bisa membaca max-download-size, pakai batas aman default.")
            }
            val effectiveMax = maxDownloadSize ?: (128L * 1024 * 1024)

            for (partName in checkedNames) {
                val imgFile = matchedImages[partName] ?: continue
                log("=== Flashing: $partName ===")
                val result = if (imgFile.length() > effectiveMax) {
                    log("$partName (${imgFile.length()} bytes) melebihi batas, dipecah jadi sparse image...")
                    client.flashPartitionSparseSplit(partName, imgFile, effectiveMax) { progress -> log(progress) }
                } else {
                    client.flashPartition(partName, imgFile) { progress -> log(progress) }
                }
                when (result) {
                    is FastbootClient.Result.Okay -> log("OK: $partName berhasil di-flash.")
                    is FastbootClient.Result.Fail -> {
                        log("GAGAL: $partName -> ${result.message}")
                        log("Menghentikan proses karena ada kegagalan.")
                        client.close()
                        withContext(Dispatchers.Main) { btnFlash.isEnabled = true }
                        return@launch
                    }
                    is FastbootClient.Result.Error -> {
                        log("ERROR: $partName -> ${result.message}")
                        client.close()
                        withContext(Dispatchers.Main) { btnFlash.isEnabled = true }
                        return@launch
                    }
                    else -> {}
                }
            }

            log("Semua partisi terpilih selesai diproses.")
            client.close()
            withContext(Dispatchers.Main) { btnFlash.isEnabled = true }
        }
    }
}
