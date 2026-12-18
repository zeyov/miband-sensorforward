package com.sensorforward.gesture

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.sensorforward.gesture.service.GestureControlService
import com.sensorforward.gesture.ui.ControlScreen
import com.sensorforward.gesture.ui.GestureMapScreen
import com.sensorforward.gesture.ui.GlassTab
import com.sensorforward.gesture.ui.LiquidGlassTabBar
import com.sensorforward.gesture.ui.ModelScreen
import com.sensorforward.gesture.ui.SettingsScreen
import com.sensorforward.gesture.ui.theme.GestureTheme

class MainActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        GestureRepository.bootstrap(applicationContext)
        if (AppPrefs.isServiceEnabled(applicationContext)) {
            GestureRepository.update { it.copy(serviceRunning = true) }
        }
        setContent {
            var themeMode by remember { mutableIntStateOf(AppPrefs.getThemeMode(applicationContext)) }
            val state by GestureRepository.state.collectAsState()
            val requestNotification = {
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            GestureTheme(themeMode = themeMode) {
                AppRoot(
                    state = state,
                    themeMode = themeMode,
                    onThemeModeChange = {
                        themeMode = it
                        AppPrefs.setThemeMode(applicationContext, it)
                    },
                    onRequestNotification = requestNotification,
                )
            }
        }
    }
}

@Composable
private fun AppRoot(
    state: GestureUiState,
    themeMode: Int,
    onThemeModeChange: (Int) -> Unit,
    onRequestNotification: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf(
        GlassTab("控制", Icons.Rounded.Bolt),
        GlassTab("映射", Icons.Rounded.TouchApp),
        GlassTab("模型", Icons.Rounded.AutoAwesome),
        GlassTab("设置", Icons.Rounded.Tune),
    )
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        when (tab) {
            0 -> ControlScreen(
                state = state,
                onStart = {
                    if (!com.sensorforward.gesture.ui.Permissions.notificationsGranted(context)) {
                        onRequestNotification()
                    }
                    GestureControlService.start(context)
                },
                onStop = { GestureControlService.stop(context) },
                modifier = Modifier.align(Alignment.TopCenter),
            )
            1 -> GestureMapScreen(state = state)
            2 -> ModelScreen(state = state)
            3 -> SettingsScreen(
                state = state,
                themeMode = themeMode,
                onThemeModeChange = onThemeModeChange,
            )
        }
        LiquidGlassTabBar(
            tabs = tabs,
            selected = tab,
            onSelect = { tab = it },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}
