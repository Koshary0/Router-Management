package com.example.ztemanager

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import com.example.ztemanager.ui.RouterStudioApp
import com.example.ztemanager.ui.theme.BgBase
import com.example.ztemanager.ui.theme.ZteStudioTheme

/**
 * Thin entry point only. All UI lives under ui/ (RouterStudioApp + tabs +
 * components) and all state/logic lives in ui/RouterViewModel.kt.
 */
class MainActivity : ComponentActivity() {
    @Suppress("DEPRECATION") // statusBarColor/navigationBarColor are deprecated
    // in API 35 but still functional; setting them keeps the exact original
    // look on all supported versions with zero behavior change.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BgBase.toArgb()
        window.navigationBarColor = BgBase.toArgb()
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false

        setContent {
            ZteStudioTheme {
                RouterStudioApp()
            }
        }
    }
}
