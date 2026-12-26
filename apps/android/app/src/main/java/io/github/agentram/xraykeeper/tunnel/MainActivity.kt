package io.github.agentram.xraykeeper.tunnel

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private lateinit var model: TunnelViewModel
    private var pendingProfile: String? = null
    private var theme by mutableStateOf(DEFAULT_THEME)
    private var ipv4Only by mutableStateOf(BuildConfig.DEFAULT_IPV4_ONLY)

    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = pendingProfile
        pendingProfile = null
        if (result.resultCode == Activity.RESULT_OK && id != null) {
            startTunnel(id)
        } else {
            model.showIssue("permission_denied")
        }
    }

    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text != null) {
            model.preview(text, fromQr = true)
        } else if (result.originalIntent?.getBooleanExtra(Intents.Scan.MISSING_CAMERA_PERMISSION, false) == true) {
            model.showIssue("camera_failed")
        }
    }

    private val qrImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) lifecycleScope.launch {
            val code = withContext(Dispatchers.IO) { runCatching { readQrImage(contentResolver, uri) }.getOrNull() }
            if (code == null) model.showIssue("qr_unreadable") else model.preview(code, fromQr = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = ViewModelProvider(this)[TunnelViewModel::class.java]
        pendingProfile = savedInstanceState?.getString("pending_profile")
        val settings = getSharedPreferences("settings", Context.MODE_PRIVATE)
        theme = settings.getString("theme", DEFAULT_THEME) ?: DEFAULT_THEME
        ipv4Only = settings.getBoolean(IPV4_ONLY_SETTING, BuildConfig.DEFAULT_IPV4_ONLY)
        if (savedInstanceState == null) takeOffer(intent)
        enableEdgeToEdge()
        setContent {
            TunnelTheme(theme) {
                TunnelScreen(
                    model = model,
                    theme = theme,
                    setTheme = {
                        settings.edit { putString("theme", it) }
                        theme = it
                    },
                    language = AppCompatDelegate.getApplicationLocales()[0]?.toLanguageTag() ?: "",
                    setLanguage = ::changeLanguage,
                    ipv4Only = ipv4Only,
                    setIpv4Only = {
                        if (it != ipv4Only) {
                            settings.edit(commit = true) { putBoolean(IPV4_ONLY_SETTING, it) }
                            ipv4Only = it
                            // The service reads the mode when it builds the VPN interface.
                            TunnelService.reconfigure(this)
                        }
                    },
                    connect = ::connect,
                    disconnect = { TunnelService.stop(this) },
                    retry = { TunnelService.retry(this) },
                    scan = ::scan,
                    chooseImage = { qrImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    shareReport = ::shareReport,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeOffer(intent)
    }

    /** Reads a link from the access page once: a restored or reopened screen must not offer it again. */
    private fun takeOffer(intent: Intent) {
        if (intent.data != null) setIntent(Intent(this, MainActivity::class.java))
        requestedLink(intent.action, intent.dataString, intent.flags)?.let(model::offer)
    }

    override fun onStop() {
        super.onStop()
        // The check opens connections, so it runs only while the user watches it. A rotation is not leaving.
        if (!isChangingConfigurations) model.stopSearch()
    }

    private fun changeLanguage(language: String) {
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language))
    }

    private fun connect(id: String) {
        if (pendingProfile != null) return
        model.dismiss()
        try {
            val request: Intent? = VpnService.prepare(this)
            if (request == null) {
                startTunnel(id)
            } else {
                pendingProfile = id
                permission.launch(request)
            }
        } catch (_: Exception) {
            pendingProfile = null
            model.showIssue("permission_denied")
        }
    }

    private fun startTunnel(id: String) {
        try {
            TunnelService.start(this, id)
            requestNotifications()
        } catch (_: Exception) {
            model.showIssue("foreground_failed")
        }
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val settings = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!settings.getBoolean("notification_prompted", false)) {
            settings.edit { putBoolean("notification_prompted", true) }
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun shareReport(report: String) {
        lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val bytes = report.toByteArray(Charsets.UTF_8)
                    check(bytes.size <= DIAGNOSTIC_MAX_BYTES * 2)
                    val folder = File(cacheDir, "connection-reports")
                    check(folder.isDirectory || folder.mkdirs())
                    val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
                    folder.listFiles().orEmpty().filter {
                        it.isFile && it.name.startsWith("xraykeeper-tunnel-") && it.extension in setOf("txt", "json") &&
                            it.lastModified() in 1L until cutoff
                    }.forEach { it.delete() }
                    val file = File.createTempFile("xraykeeper-tunnel-", ".json", folder)
                    file.writeBytes(bytes)
                    FileProvider.getUriForFile(this@MainActivity, "$packageName.reports", file)
                }
                // The text travels with the file so the recipient also sees what it contains.
                val intent = Intent(Intent.ACTION_SEND).setType("application/json")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.report_title))
                    .putExtra(Intent.EXTRA_TEXT, getString(R.string.report_share_text))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.clipData = ClipData.newUri(contentResolver, getString(R.string.report_title), uri)
                startActivity(Intent.createChooser(intent, getString(R.string.share_report)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, R.string.report_share_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun scan() {
        try {
            scanner.launch(
                ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt(getString(R.string.scan_prompt))
                    .setBeepEnabled(false).setBarcodeImageEnabled(false).setOrientationLocked(false),
            )
        } catch (_: Exception) {
            model.showIssue("camera_failed")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingProfile?.let { outState.putString("pending_profile", it) }
        super.onSaveInstanceState(outState)
    }
}
