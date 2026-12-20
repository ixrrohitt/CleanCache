package com.night.cachecleaner

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    private var tick by mutableIntStateOf(0)

    private val binderReceived = Shizuku.OnBinderReceivedListener { runOnUiThread { tick++ } }
    private val binderDead = Shizuku.OnBinderDeadListener {
        Cleaner.resetService()
        runOnUiThread { tick++ }
    }
    private val permResult = Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread { tick++ } }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceived)
            Shizuku.addBinderDeadListener(binderDead)
            Shizuku.addRequestPermissionResultListener(permResult)
        } catch (_: Throwable) {
        }
        setContent {
            MaterialTheme { App(tick) }
        }
    }

    override fun onResume() {
        super.onResume()
        tick++ // re-verify permissions when coming back from Settings / Shizuku
    }

    override fun onDestroy() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceived)
            Shizuku.removeBinderDeadListener(binderDead)
            Shizuku.removeRequestPermissionResultListener(permResult)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
