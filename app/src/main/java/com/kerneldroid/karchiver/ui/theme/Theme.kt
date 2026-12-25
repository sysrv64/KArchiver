package com.kerneldroid.karchiver.ui.theme

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.os.Build
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.core.view.WindowCompat
import com.kerneldroid.karchiver.data.ThemeMode
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamiccolor.ColorSpec
import com.materialkolor.rememberDynamicColorScheme

val DefaultSeedColor = Color(0xFF6750A4)

val LocalMicroAnimationsEnabled = staticCompositionLocalOf { true }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private object InstantMotionScheme : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = snap()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun KArchiverTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = true,
    seedColor: Color? = null,
    microAnimations: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val darkTheme = when (themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK, ThemeMode.OLED -> true
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val amoled = themeMode == ThemeMode.OLED
    val useSystemDynamic = dynamicColor && seedColor == null &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    val colorScheme = if (useSystemDynamic) {
        val base = if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        if (amoled) base.copy(
            background = Color.Black,
            surface = Color.Black,
            surfaceContainerLowest = Color.Black,
            surfaceContainerLow = Color.Black,
            surfaceContainer = Color(0xFF0B0B0B),
            surfaceContainerHigh = Color(0xFF121212),
            surfaceContainerHighest = Color(0xFF1A1A1A)
        ) else base
    } else {
        rememberDynamicColorScheme(
            seedColor = seedColor ?: DefaultSeedColor,
            isDark = darkTheme,
            isAmoled = amoled,
            style = PaletteStyle.TonalSpot,
            specVersion = ColorSpec.SpecVersion.SPEC_2025,
            contrastLevel = 0.0
        )
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        val surfaceArgb = colorScheme.surface.toArgb()
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            window.setBackgroundDrawable(ColorDrawable(surfaceArgb))
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    SideEffect {
        KArchiverMotion.enabled = microAnimations
    }
    CompositionLocalProvider(LocalMicroAnimationsEnabled provides microAnimations) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = if (microAnimations) KArchiverExpressiveMotionScheme else InstantMotionScheme,
            typography = KArchiverTypography,
            shapes = KArchiverShapes,
            content = content
        )
    }
}

// Balanced M3 Expressive motion scheme: keeps lively spring physics on tactile controls
// while raising spatial damping (0.78-0.88) to prevent jarring wobble on large surfaces.
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private object KArchiverExpressiveMotionScheme : MotionScheme {
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> =
        spring(dampingRatio = 0.78f, stiffness = 800f)
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> =
        spring(dampingRatio = 0.85f, stiffness = 520f)
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> =
        spring(dampingRatio = 0.88f, stiffness = 340f)
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> =
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3800f)
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> =
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 1600f)
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> =
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 800f)
}

// Shared motion tokens tuned for M3 Expressive feel without distracting jitter on file lists
// or dialogs. Opacity/color effects strictly stay critically damped (no overshoot).
object KArchiverMotion {
    const val WIDTH_FRACTION = 0.25f

    private var enabledState by mutableStateOf(true)

    var enabled: Boolean
        get() = enabledState
        set(value) {
            if (enabledState != value) {
                enabledState = value
            }
        }

    private val defaultSpatialSpring = spring(
        stiffness = 520f,
        dampingRatio = 0.85f,
        visibilityThreshold = IntOffset.VisibilityThreshold
    )
    private val defaultSnappySpatial = spring(
        stiffness = 800f,
        dampingRatio = 0.78f,
        visibilityThreshold = IntOffset.VisibilityThreshold
    )
    private val defaultCalmSize = spring<IntSize>(
        stiffness = 520f,
        dampingRatio = 0.88f
    )
    private val defaultSnappyFloat = spring<Float>(
        stiffness = 800f,
        dampingRatio = 0.80f
    )
    private val defaultFadeSpring = spring<Float>(
        stiffness = 1600f,
        dampingRatio = Spring.DampingRatioNoBouncy
    )
    private val defaultFastFade = spring<Float>(
        stiffness = 3800f,
        dampingRatio = Spring.DampingRatioNoBouncy
    )

    val spatialSpring: FiniteAnimationSpec<IntOffset>
        get() = if (enabled) defaultSpatialSpring else snap()

    val snappySpatial: FiniteAnimationSpec<IntOffset>
        get() = if (enabled) defaultSnappySpatial else snap()

    val snappySize: FiniteAnimationSpec<IntSize>
        get() = if (enabled) defaultCalmSize else snap()

    val snappyFloat: FiniteAnimationSpec<Float>
        get() = if (enabled) defaultSnappyFloat else snap()

    val fadeSpring: FiniteAnimationSpec<Float>
        get() = if (enabled) defaultFadeSpring else snap()

    val fastFade: FiniteAnimationSpec<Float>
        get() = if (enabled) defaultFastFade else snap()
}
