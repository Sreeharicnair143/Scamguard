package com.example.scamguard

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.View
import androidx.annotation.AttrRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs

enum class ThemeMode(val prefValue: String, val label: String) {
    SYSTEM("system", "System"),
    LIGHT("light", "Light"),
    DARK("dark", "Dark");

    companion object {
        fun fromPref(value: String?): ThemeMode {
            return entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) } ?: SYSTEM
        }
    }
}

data class AvatarColors(val bgColor: Int, val fgColor: Int)

/**
 * Central DayNight theme, edge-to-edge system bar, semantic color resolver,
 * and shared formatting utility (zero Activity/View references stored).
 */
object ThemeManager {

    private const val PREFS_NAME = "scamguard_ui_prefs"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_FAVORITES_EXPANDED = "favorites_expanded"

    private val avatarBgResIds = intArrayOf(
        R.color.sg_avatar_bg_1,
        R.color.sg_avatar_bg_2,
        R.color.sg_avatar_bg_3,
        R.color.sg_avatar_bg_4,
        R.color.sg_avatar_bg_5,
        R.color.sg_avatar_bg_6,
        R.color.sg_avatar_bg_7
    )

    private val avatarFgResIds = intArrayOf(
        R.color.sg_avatar_fg_1,
        R.color.sg_avatar_fg_2,
        R.color.sg_avatar_fg_3,
        R.color.sg_avatar_fg_4,
        R.color.sg_avatar_fg_5,
        R.color.sg_avatar_fg_6,
        R.color.sg_avatar_fg_7
    )

    fun getSavedThemeMode(context: Context): ThemeMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return ThemeMode.fromPref(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.prefValue))
    }

    fun applySavedTheme(context: Context) {
        applyThemeInternal(context.applicationContext, getSavedThemeMode(context))
    }

    fun setThemeMode(context: Context, mode: ThemeMode) {
        val appCtx = context.applicationContext
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, mode.prefValue)
            .apply()
        applyThemeInternal(appCtx, mode)
    }

    private fun applyThemeInternal(appCtx: Context, mode: ThemeMode) {
        val appCompatMode = when (mode) {
            ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
        }
        val uiNightMode = when (mode) {
            ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
            ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
            ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
        }

        // minSdk is 31, so UiModeManager.setApplicationNightMode persists across splash/process launches.
        runCatching {
            val umm = appCtx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            if (umm != null && umm.nightMode != uiNightMode) {
                umm.setApplicationNightMode(uiNightMode)
            }
        }
        if (AppCompatDelegate.getDefaultNightMode() != appCompatMode) {
            AppCompatDelegate.setDefaultNightMode(appCompatMode)
        }
    }

    fun isDarkMode(context: Context): Boolean {
        val mask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    fun isFavoritesExpanded(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_FAVORITES_EXPANDED, true)
    }

    fun setFavoritesExpanded(context: Context, expanded: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FAVORITES_EXPANDED, expanded)
            .apply()
    }

    /**
     * Enables modern edge-to-edge rendering with proper light/dark system bar icon contrast.
     */
    fun applyEdgeToEdge(activity: Activity) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        val lightBars = !isDarkMode(activity)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
    }

    /**
     * Helper to apply top/bottom system bar insets cleanly to root edge-to-edge containers.
     */
    fun applySystemBarPadding(
        topView: View?,
        bottomView: View?,
        includeHorizontalOnTop: Boolean = false,
        bottomExtraPx: Int = 0
    ) {
        topView?.let { v ->
            val initialLeft = v.paddingLeft
            val initialTop = v.paddingTop
            val initialRight = v.paddingRight
            val initialBottom = v.paddingBottom
            ViewCompat.setOnApplyWindowInsetsListener(v) { view, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                view.setPadding(
                    if (includeHorizontalOnTop) initialLeft + bars.left else initialLeft,
                    initialTop + bars.top,
                    if (includeHorizontalOnTop) initialRight + bars.right else initialRight,
                    initialBottom
                )
                insets
            }
        }
        bottomView?.let { v ->
            val initialLeft = v.paddingLeft
            val initialTop = v.paddingTop
            val initialRight = v.paddingRight
            val initialBottom = v.paddingBottom
            ViewCompat.setOnApplyWindowInsetsListener(v) { view, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                view.setPadding(
                    initialLeft,
                    initialTop,
                    initialRight,
                    initialBottom + bars.bottom + bottomExtraPx
                )
                insets
            }
        }
    }

    fun resolveColor(context: Context, @AttrRes attrRes: Int): Int {
        val tv = TypedValue()
        val found = context.theme.resolveAttribute(attrRes, tv, true)
        return if (found) {
            if (tv.resourceId != 0) context.getColor(tv.resourceId) else tv.data
        } else {
            Color.MAGENTA
        }
    }

    fun dp(context: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    fun avatarColors(context: Context, seed: String): AvatarColors {
        val idx = abs(seed.ifBlank { "#" }.hashCode()) % avatarBgResIds.size
        return AvatarColors(
            bgColor = context.getColor(avatarBgResIds[idx]),
            fgColor = context.getColor(avatarFgResIds[idx])
        )
    }

    fun roundedDrawable(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(fillColor)
            if (strokeWidthDp > 0) {
                setStroke(dp(context, strokeWidthDp), strokeColor)
            }
        }
    }

    fun circleDrawable(
        context: Context,
        fillColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            if (strokeWidthDp > 0) {
                setStroke(dp(context, strokeWidthDp), strokeColor)
            }
        }
    }

    fun rippleRoundedDrawable(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        rippleColor: Int = resolveColor(context, R.attr.sgRipple),
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 0
    ): RippleDrawable {
        val content = roundedDrawable(context, fillColor, radiusDp, strokeColor, strokeWidthDp)
        val mask = roundedDrawable(context, Color.WHITE, radiusDp)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return ""
        val hours = seconds / 3600L
        val mins = (seconds % 3600L) / 60L
        val secs = seconds % 60L
        return when {
            hours > 0L && mins > 0L -> "${hours}h ${mins}m"
            hours > 0L -> "${hours}h"
            mins > 0L && secs > 0L -> "${mins}m ${secs}s"
            mins > 0L -> "${mins}m"
            else -> "${secs}s"
        }
    }

    fun formatDurationMs(ms: Long): String {
        val totalSec = ((ms + 500L) / 1000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(java.util.Locale.getDefault(), "%02d:%02d", mins, secs)
    }
}
