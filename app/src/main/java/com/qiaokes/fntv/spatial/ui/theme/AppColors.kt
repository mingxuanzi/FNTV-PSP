package com.qiaokes.fntv.spatial.ui.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.qiaokes.fntv.spatial.domain.model.AppThemeMode

/**
 * Holds the app-wide appearance mode. [AppColors] reads [isDark] through
 * Compose snapshot state, so switching the mode recomposes every screen that
 * uses the palette without restarting the Spatial window or player.
 */
object AppThemeState {
    private var currentMode: AppThemeMode by mutableStateOf(AppThemeMode.LIGHT)
    val mode: AppThemeMode
        get() = currentMode

    var isDark: Boolean by mutableStateOf(false)
        private set

    fun setMode(value: AppThemeMode) {
        currentMode = value
        when (value) {
            AppThemeMode.DARK -> isDark = true
            AppThemeMode.LIGHT -> isDark = false
            AppThemeMode.SYSTEM -> Unit
        }
    }

    fun applySystemDark(systemDark: Boolean) {
        val resolved = when (mode) {
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
            AppThemeMode.SYSTEM -> systemDark
        }
        if (isDark != resolved) isDark = resolved
    }
}

/**
 * Application-owned palette. Light values preserve the original SpatialUI
 * light glass look; dark values style the same surfaces for the theatre-like
 * dark appearance selected from 账户 > 外观.
 */
object AppColors {
    private val dark: Boolean get() = AppThemeState.isDark

    val brandBlue: Color get() = if (dark) Color(0xFF5B8CFF) else Color(0xFF3370FF)
    val brandBlueLight: Color get() = if (dark) Color(0xFF7EA6FF) else Color(0xFF4A7DFF)
    val brandCyan: Color get() = if (dark) Color(0xFF44C7D4) else Color(0xFF1A96A4)
    val background: Color get() = if (dark) Color(0xFF0D1016) else Color(0xFFE9EEF5)
    val surface: Color get() = if (dark) Color(0xFF171C24) else Color(0xFFFFFFFF)
    val surfaceElevated: Color get() = if (dark) Color(0xFF242B37) else Color(0xFFE4E9F2)
    val surfaceSubtle: Color get() = if (dark) Color(0x22FFFFFF) else Color(0x26FFFFFF)
    val surfaceControl: Color get() = if (dark) Color(0x1FFFFFFF) else Color(0x14000000)
    val surfaceHover: Color get() = if (dark) Color(0xFF2B3442) else Color(0xFFD8E0EC)
    val textPrimary: Color get() = if (dark) Color(0xFFF2F5FA) else Color(0xFF14181F)
    val textSecondary: Color get() = if (dark) Color(0xFFC4CCD8) else Color(0xFF3E4756)
    val textTertiary: Color get() = if (dark) Color(0xFF96A1B1) else Color(0xFF5C6675)
    val success: Color get() = if (dark) Color(0xFF47C98A) else Color(0xFF1D9A60)
    val danger: Color get() = if (dark) Color(0xFFFF6E75) else Color(0xFFD93B45)
    val warning: Color get() = if (dark) Color(0xFFF0AD4E) else Color(0xFFC77A12)
    val scrim: Color get() = Color(0x99000000)
    val border: Color get() = if (dark) Color(0x2EFFFFFF) else Color(0x4DFFFFFF)
    val divider: Color get() = if (dark) Color(0x24FFFFFF) else Color(0x1F000000)
    val heroOverlay: Color get() = Color(0xFF0B0F16)
    val transparent: Color get() = Color.Transparent

    /** Translucent card/pill surface matching the current appearance. */
    val glassSurface: Color
        get() = if (dark) Color(0xCC171C24) else Color.Vibrant.withVibrant(Vibrant.Light)

    /** Opaque backdrop only for dark mode; light mode keeps the window material. */
    val backdrop: Color
        get() = if (dark) background else Color.Transparent
}
