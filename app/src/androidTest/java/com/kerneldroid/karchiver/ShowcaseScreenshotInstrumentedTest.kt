package com.kerneldroid.karchiver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.ThemeMode
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// Primary blue sampled from app/src/main/res/raw/karchiver_expressive.svg (#147EF9).
private val BRAND_LOGO_SEED_COLOR = Color(0xFF147EF9)

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ShowcaseScreenshotInstrumentedTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun captureShowcaseScreenshots() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        assumeTrue("MANAGE_EXTERNAL_STORAGE must be granted for showcase screenshots", granted)

        context.getSharedPreferences("karchiver_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("notif_perm_requested", true)
            .commit()

        val showcaseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        showcaseDir.mkdirs()
        ensureShowcaseFixtures(context, showcaseDir)

        val themeArg = args.getString("theme")?.lowercase()
        val themeMode = when (themeArg) {
            "light" -> ThemeMode.LIGHT
            "oled" -> ThemeMode.OLED
            "system" -> ThemeMode.SYSTEM
            else -> ThemeMode.DARK
        }

        val settingsRepo = SettingsRepository(context)
        runBlocking {
            settingsRepo.resetAll(keepDrawerGuide = true)
            settingsRepo.setThemeMode(themeMode)
            settingsRepo.setDynamicColor(false)
            settingsRepo.setSeedColor(BRAND_LOGO_SEED_COLOR.value.toLong())
            settingsRepo.setBetaDisclaimerAccepted(true)
            settingsRepo.setOpenLastFolder(true)
            settingsRepo.setLastPath(showcaseDir.absolutePath)
            settingsRepo.setDefaultView("list")
            settingsRepo.setDefaultSort(SortBy.NAME)
            settingsRepo.setDefaultAscending(true)
            settingsRepo.setFoldersFirst(true)
            settingsRepo.setApkSvgPreviews(true)
            settingsRepo.setThematicIcons(true)
            settingsRepo.setSeeDevicesInUi(true)
            settingsRepo.setMicroAnimations(false)
            settingsRepo.toggleFavorite(showcaseDir.absolutePath)
            val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            docsDir.mkdirs()
            settingsRepo.toggleFavorite(docsDir.absolutePath)
        }

        val outDir = File(requireNotNull(context.getExternalFilesDir(null)), "screenshots").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val menuDesc = context.getString(R.string.browser_menu)
        val compressDesc = context.getString(R.string.action_compress)
        val compressTitle = context.getString(R.string.browser_compress_title)
        val cancelLabel = context.getString(R.string.action_cancel)
        val settingsLabel = context.getString(R.string.library_drawer_settings)
        val appearanceLabel = context.getString(R.string.settings_category_appearance)

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText("KArchiver.apk").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("wallpaper_preview.png").fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            SystemClock.sleep(3_000L)
            compose.waitForIdle()
            saveScreenshot(instrumentation, File(outDir, "01_browser.webp"))

            compose.onNodeWithText("wallpaper_preview.png").performTouchInput { longClick() }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription(compressDesc).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("karchiver_logo.svg").performClick()
            compose.waitForIdle()
            compose.onNodeWithContentDescription(compressDesc).performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(compressTitle).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            SystemClock.sleep(800L)
            saveScreenshot(instrumentation, File(outDir, "04_compress_dialog.webp"))

            compose.onNodeWithText(cancelLabel).performClick()
            compose.waitForIdle()
            compose.onNodeWithContentDescription(cancelLabel).performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithContentDescription(menuDesc).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(menuDesc).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(settingsLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            SystemClock.sleep(800L)
            saveScreenshot(instrumentation, File(outDir, "03_drawer.webp"))

            compose.onNodeWithText(settingsLabel).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(appearanceLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            SystemClock.sleep(800L)
            saveScreenshot(instrumentation, File(outDir, "02_settings.webp"))
        }

        val expected = listOf(
            "01_browser.webp",
            "02_settings.webp",
            "03_drawer.webp",
            "04_compress_dialog.webp"
        )
        expected.forEach { name ->
            val f = File(outDir, name)
            assertTrue("Missing screenshot $name", f.isFile && f.length() > 1024L)
        }
    }

    private fun saveScreenshot(instrumentation: android.app.Instrumentation, target: File) {
        instrumentation.uiAutomation.executeShellCommand("am force-stop com.google.android.apps.nexuslauncher").close()
        instrumentation.uiAutomation.executeShellCommand("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS").close()
        SystemClock.sleep(200L)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        assertNotNull("UiAutomation.takeScreenshot returned null for ${target.name}", bitmap)
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSLESS
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        FileOutputStream(target).use { out ->
            assertTrue(bitmap!!.compress(format, 100, out))
        }
        bitmap!!.recycle()
    }

    private fun ensureShowcaseFixtures(context: Context, dir: File) {
        listOf("Documents", "Music", "Pictures").forEach { folderName ->
            val folder = File(dir, folderName)
            folder.mkdirs()
            val marker = File(folder, "readme.txt")
            if (!marker.exists()) {
                marker.writeText("Sample folder content")
            }
        }
        val apkFile = File(dir, "KArchiver.apk")
        if (!apkFile.isFile || apkFile.length() == 0L) {
            File(context.applicationInfo.sourceDir).copyTo(apkFile, overwrite = true)
        }
        val svgFile = File(dir, "karchiver_logo.svg")
        if (!svgFile.isFile || svgFile.length() == 0L) {
            context.resources.openRawResource(R.raw.karchiver_expressive).use { input ->
                FileOutputStream(svgFile).use { output -> input.copyTo(output) }
            }
        }
        val pngFile = File(dir, "wallpaper_preview.png")
        if (!pngFile.isFile || pngFile.length() == 0L) {
            val bmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 0f, 512f, 512f,
                    intArrayOf(0xFF4EA2FE.toInt(), 0xFF147EF9.toInt(), 0xFF0E3A93.toInt()),
                    null,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, 512f, 512f, paint)
            val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFFFFF }
            canvas.drawCircle(256f, 256f, 140f, circlePaint)
            FileOutputStream(pngFile).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            bmp.recycle()
        }
        val zipFile = File(dir, "release_archive.zip")
        if (!zipFile.isFile || zipFile.length() == 0L) {
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("notes.txt"))
                zos.write("KArchiver showcase archive".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }
}
