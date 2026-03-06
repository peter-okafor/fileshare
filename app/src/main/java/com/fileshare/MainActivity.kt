package com.fileshare

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.fileshare.databinding.ActivityMainBinding
import com.fileshare.server.FileServerService
import com.fileshare.utils.NetworkUtils
import com.fileshare.utils.NotificationHelper
import com.fileshare.utils.TransferManager
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.common.BitMatrix
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var serverService: FileServerService? = null
    private var isServiceBound = false
    private var isServerRunning = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as FileServerService.LocalBinder
            serverService = binder.getService()
            isServiceBound = true
            updateUI()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serverService = null
            isServiceBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            toggleServer()
        } else {
            Toast.makeText(this, R.string.permission_required, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        NotificationHelper.createChannels(this)
        setupUI()
        checkInitialState()
        observeTransfers()
    }

    private fun observeTransfers() {
        lifecycleScope.launch {
            TransferManager.state.collectLatest { state ->
                updateTransferUI(state)
            }
        }
    }

    private fun updateTransferUI(state: com.fileshare.utils.TransferState) {
        // Update stats
        binding.tvUploadCount.text = state.totalUploads.toString()
        binding.tvDownloadCount.text = state.totalDownloads.toString()

        // Update active transfer progress
        if (state.activeTransfers.isNotEmpty()) {
            binding.transferProgressCard.visibility = View.VISIBLE
            val transfer = state.activeTransfers.first()
            binding.tvTransferFileName.text = transfer.fileName
            binding.transferProgressBar.progress = transfer.progress
            binding.tvTransferProgress.text = "${transfer.progress}%"
            binding.tvTransferType.text = if (transfer.isUpload) "Uploading" else "Downloading"

            // Show remaining transfers count if more than one
            if (state.activeTransfers.size > 1) {
                binding.tvQueueCount.visibility = View.VISIBLE
                binding.tvQueueCount.text = "+${state.activeTransfers.size - 1} more"
            } else {
                binding.tvQueueCount.visibility = View.GONE
            }
        } else {
            binding.transferProgressCard.visibility = View.GONE
        }
    }

    private fun setupUI() {
        binding.btnToggleServer.setOnClickListener {
            if (checkPermissions()) {
                toggleServer()
            } else {
                requestPermissions()
            }
        }
    }

    private fun checkInitialState() {
        val ipAddress = NetworkUtils.getWifiIpAddress(this)
        if (ipAddress == null) {
            binding.tvStatus.text = getString(R.string.no_wifi)
            binding.btnToggleServer.isEnabled = false
        } else {
            binding.btnToggleServer.isEnabled = true
        }
    }

    private fun checkPermissions(): Boolean {
        val permissions = getRequiredPermissions()
        return permissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun getRequiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        }
    }

    private fun requestPermissions() {
        permissionLauncher.launch(getRequiredPermissions())
    }

    private fun toggleServer() {
        if (isServerRunning) {
            stopServer()
        } else {
            startServer()
        }
    }

    private fun startServer() {
        val ipAddress = NetworkUtils.getWifiIpAddress(this)
        if (ipAddress == null) {
            Toast.makeText(this, R.string.no_wifi, Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(this, FileServerService::class.java).apply {
            putExtra("port", FileServerService.DEFAULT_PORT)
            putExtra("ip", ipAddress)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        isServerRunning = true
        updateUI()
    }

    private fun stopServer() {
        if (isServiceBound) {
            serverService?.stopServer()
            unbindService(serviceConnection)
            isServiceBound = false
        }
        stopService(Intent(this, FileServerService::class.java))
        isServerRunning = false
        serverService = null
        TransferManager.resetStats()
        updateUI()
    }

    private fun updateUI() {
        val ipAddress = NetworkUtils.getWifiIpAddress(this)

        if (isServerRunning && ipAddress != null) {
            val serverUrl = "http://$ipAddress:${FileServerService.DEFAULT_PORT}"

            binding.tvStatus.text = getString(R.string.server_running)
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.server_running))
            binding.btnToggleServer.text = getString(R.string.stop_server)

            binding.tvUrl.text = serverUrl
            binding.tvInstruction.text = getString(R.string.connect_instruction)

            // Generate QR code
            generateQrCode(serverUrl)?.let { bitmap ->
                binding.ivQrCode.setImageBitmap(bitmap)
            }
        } else {
            binding.tvStatus.text = getString(R.string.server_stopped)
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.server_stopped))
            binding.btnToggleServer.text = getString(R.string.start_server)
            binding.tvUrl.text = ""
            binding.tvInstruction.text = ""
            binding.ivQrCode.setImageBitmap(null)
        }
    }

    private fun generateQrCode(content: String): Bitmap? {
        return try {
            val bitMatrix: BitMatrix = MultiFormatWriter().encode(
                content,
                BarcodeFormat.QR_CODE,
                512, 512
            )

            val width = bitMatrix.width
            val height = bitMatrix.height
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)

            for (x in 0 until width) {
                for (y in 0 until height) {
                    bitmap.setPixel(x, y, if (bitMatrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                }
            }
            bitmap
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override fun onDestroy() {
        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
        super.onDestroy()
    }
}
