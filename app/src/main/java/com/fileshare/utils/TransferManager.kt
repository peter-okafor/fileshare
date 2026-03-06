package com.fileshare.utils

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TransferInfo(
    val id: String,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val isUpload: Boolean, // true = upload to device, false = download from device
    val isComplete: Boolean = false
) {
    val progress: Int
        get() = if (totalBytes > 0) ((transferredBytes * 100) / totalBytes).toInt() else 0
}

data class TransferState(
    val activeTransfers: List<TransferInfo> = emptyList(),
    val totalUploads: Int = 0,
    val totalDownloads: Int = 0
)

object TransferManager {

    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state.asStateFlow()

    private val transfers = mutableMapOf<String, TransferInfo>()
    private var uploadCount = 0
    private var downloadCount = 0

    fun startTransfer(id: String, fileName: String, totalBytes: Long, isUpload: Boolean) {
        val transfer = TransferInfo(
            id = id,
            fileName = fileName,
            totalBytes = totalBytes,
            transferredBytes = 0,
            isUpload = isUpload
        )
        transfers[id] = transfer
        updateState()
    }

    fun updateProgress(id: String, transferredBytes: Long) {
        transfers[id]?.let { transfer ->
            transfers[id] = transfer.copy(transferredBytes = transferredBytes)
            updateState()
        }
    }

    fun completeTransfer(id: String) {
        transfers[id]?.let { transfer ->
            if (transfer.isUpload) {
                uploadCount++
            } else {
                downloadCount++
            }
            transfers.remove(id)
            updateState()
        }
    }

    fun cancelTransfer(id: String) {
        transfers.remove(id)
        updateState()
    }

    fun resetStats() {
        uploadCount = 0
        downloadCount = 0
        updateState()
    }

    private fun updateState() {
        _state.value = TransferState(
            activeTransfers = transfers.values.toList(),
            totalUploads = uploadCount,
            totalDownloads = downloadCount
        )
    }
}
