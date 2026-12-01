package com.droptab.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.droptab.app.DropTabApp
import com.droptab.app.service.DropTabService
import com.droptab.app.service.ShareIntentForwarder
import com.droptab.app.ui.theme.DropTabTheme

class MainActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Starting the user-requested server is still allowed when notifications are denied.
        DropTabService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (savedInstanceState == null) handleShareIntent(intent)
        setContent {
            DropTabTheme {
                MainScreen(onStartServer = ::requestServerStart)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as? DropTabApp)?.billingManager?.refreshPurchases()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun requestServerStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            DropTabService.start(this)
        }
    }

    private fun handleShareIntent(source: Intent?) {
        source ?: return
        val forwarded = ShareIntentForwarder.createServiceIntent(this, source) ?: return
        try {
            ContextCompat.startForegroundService(this, forwarded)
        } catch (_: SecurityException) {
            DropTabService.reportUiError("Paylaşılan dosyaya erişim izni alınamadı. Dosyayı yeniden seçin.")
        }
    }
}
