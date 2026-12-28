package com.mahmoodos.cast

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.mahmoodos.cast.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var pendingDevice: DlnaDevice? = null

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val device = pendingDevice
            val intent = Intent(this, CaptureService::class.java).apply {
                putExtra(CaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(CaptureService.EXTRA_RESULT_DATA, result.data)
                if (device != null) {
                    putExtra(CaptureService.EXTRA_CONTROL_URL, device.controlUrl)
                    putExtra(CaptureService.EXTRA_SERVICE_TYPE, device.serviceType)
                    putExtra(CaptureService.EXTRA_FRIENDLY_NAME, device.friendlyName)
                }
            }
            startForegroundService(intent)
            setStreaming(true)
            setStatus(
                if (device != null) "جارٍ البث إلى: ${device.friendlyName}"
                else "جارٍ البث (لم يُعثر على جهاز تلقائياً — تحقق من الشبكة)"
            )
        } else {
            setStatus("تم إلغاء إذن مشاركة الشاشة.")
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> startDiscoveryThenCapture() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnStart.setOnClickListener { onStartClicked() }
        binding.btnStop.setOnClickListener { onStopClicked() }
    }

    private fun onStartClicked() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.RECORD_AUDIO)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.POST_NOTIFICATIONS)

        if (needed.isNotEmpty()) {
            permissionsLauncher.launch(needed.toTypedArray())
        } else {
            startDiscoveryThenCapture()
        }
    }

    private fun startDiscoveryThenCapture() {
        setStatus("يبحث عن الرسيفر على الشبكة...")
        binding.btnStart.isEnabled = false

        Thread {
            val devices = SsdpDiscovery.discover(timeoutMs = 4000)
            val chosen = devices.firstOrNull {
                it.friendlyName.contains("Forever", ignoreCase = true) ||
                        it.friendlyName.contains("2727", ignoreCase = true) ||
                        it.friendlyName.contains("MediaStar", ignoreCase = true)
            } ?: devices.firstOrNull()

            pendingDevice = chosen

            runOnUiThread {
                binding.btnStart.isEnabled = true
                if (chosen != null) {
                    binding.deviceInfo.text = "الجهاز المكتشف: ${chosen.friendlyName}"
                    setStatus("تم العثور على الجهاز. اطلب إذن مشاركة الشاشة...")
                } else {
                    binding.deviceInfo.text = "لم يُعثر على أي جهاز DLNA على الشبكة."
                    setStatus("تأكد أن الهاتف والرسيفر على نفس شبكة الواي فاي، ثم حاول مجدداً.")
                }
                requestScreenCapture()
            }
        }.start()
    }

    private fun requestScreenCapture() {
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun onStopClicked() {
        stopService(Intent(this, CaptureService::class.java))
        setStreaming(false)
        setStatus("تم إيقاف البث.")
    }

    private fun setStreaming(active: Boolean) {
        binding.btnStart.isEnabled = !active
        binding.btnStop.isEnabled = active
    }

    private fun setStatus(text: String) {
        binding.status.text = text
    }
}
