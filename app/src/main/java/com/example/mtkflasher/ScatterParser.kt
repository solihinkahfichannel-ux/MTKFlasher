package com.example.mtkflasher

import java.io.File

/**
 * Representasi satu partisi dari scatter file MTK.
 * Contoh blok di scatter file:
 *
 * - partition_index: SYS12
 *   partition_name: boot
 *   file_name: boot.img
 *   is_download: true
 *   type: NORMAL_ROM
 *   linear_start_addr: 0x...
 *   physical_start_addr: 0x...
 *   partition_size: 0x...
 */
data class ScatterPartition(
    val partitionIndex: String,
    val partitionName: String,
    val fileName: String,
    val isDownload: Boolean,
    val type: String,
    val linearStartAddr: String?,
    val physicalStartAddr: String?,
    val partitionSize: String?
)

data class ScatterInfo(
    val platform: String?,
    val projectName: String?,
    val partitions: List<ScatterPartition>
)

object ScatterParser {

    /**
     * Parse file scatter MTK (format YAML-like, bukan XML).
     * Mengembalikan daftar partisi + info platform.
     */
    fun parse(scatterFile: File): ScatterInfo {
        val lines = scatterFile.readLines()

        var platform: String? = null
        var projectName: String? = null
        val partitions = mutableListOf<ScatterPartition>()

        var curIndex: String? = null
        var curName: String? = null
        var curFile: String? = null
        var curDownload = false
        var curType: String? = null
        var curLinear: String? = null
        var curPhysical: String? = null
        var curSize: String? = null
        var inPartitionBlock = false

        fun flushPartition() {
            if (curName != null && curIndex != null) {
                partitions.add(
                    ScatterPartition(
                        partitionIndex = curIndex!!,
                        partitionName = curName!!,
                        fileName = curFile ?: "",
                        isDownload = curDownload,
                        type = curType ?: "",
                        linearStartAddr = curLinear,
                        physicalStartAddr = curPhysical,
                        partitionSize = curSize
                    )
                )
            }
            curIndex = null; curName = null; curFile = null
            curDownload = false; curType = null
            curLinear = null; curPhysical = null; curSize = null
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue

            when {
                line.startsWith("platform:") ->
                    platform = line.substringAfter(":").trim()

                line.startsWith("project:") ->
                    projectName = line.substringAfter(":").trim()

                line.startsWith("- partition_index:") -> {
                    // blok partisi baru dimulai, simpan blok sebelumnya dulu
                    if (inPartitionBlock) flushPartition()
                    inPartitionBlock = true
                    curIndex = line.substringAfter(":").trim()
                }

                inPartitionBlock && line.startsWith("partition_name:") ->
                    curName = line.substringAfter(":").trim()

                inPartitionBlock && line.startsWith("file_name:") ->
                    curFile = line.substringAfter(":").trim().let {
                        if (it.isEmpty() || it.equals("NONE", ignoreCase = true)) "" else it
                    }

                inPartitionBlock && line.startsWith("is_download:") ->
                    curDownload = line.substringAfter(":").trim().equals("true", ignoreCase = true)

                inPartitionBlock && line.startsWith("type:") ->
                    curType = line.substringAfter(":").trim()

                inPartitionBlock && line.startsWith("linear_start_addr:") ->
                    curLinear = line.substringAfter(":").trim()

                inPartitionBlock && line.startsWith("physical_start_addr:") ->
                    curPhysical = line.substringAfter(":").trim()

                inPartitionBlock && line.startsWith("partition_size:") ->
                    curSize = line.substringAfter(":").trim()
            }
        }
        if (inPartitionBlock) flushPartition()

        return ScatterInfo(platform, projectName, partitions)
    }

    /**
     * Cocokkan otomatis tiap partisi yang is_download=true dan punya file_name
     * dengan file image yang benar-benar ada di folder yang sama dengan scatter file.
     * Mengembalikan map: nama_partisi -> File image (hanya yang ketemu filenya).
     */
    fun autoMatchImages(scatterFile: File, info: ScatterInfo): Map<String, File> {
        val folder = scatterFile.parentFile ?: return emptyMap()
        val result = mutableMapOf<String, File>()

        for (p in info.partitions) {
            if (!p.isDownload) continue
            if (p.fileName.isBlank()) continue
            val imgFile = File(folder, p.fileName)
            if (imgFile.exists()) {
                result[p.partitionName] = imgFile
            }
        }
        return result
    }
}
