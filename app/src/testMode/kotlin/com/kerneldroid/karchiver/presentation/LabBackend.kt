package com.kerneldroid.karchiver.presentation

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.history.HistoryRepository
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.search.DeepSearch
import com.kerneldroid.karchiver.data.search.SearchOptions
import com.kerneldroid.karchiver.data.search.parseSearchQuery
import com.kerneldroid.karchiver.data.trash.TrashRepository
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun createWorkspace(
    context: Context, count: Int, apk: Boolean, library: Boolean
): File = withContext(Dispatchers.IO) {
    val parent = checkNotNull(context.getExternalFilesDir(null))
    val root = newSamples(parent, count)
    val image = File(root, "Icon.png")
    image.outputStream().use {
        check(context.packageManager.getApplicationIcon(context.packageName).toBitmap(192, 192)
            .compress(Bitmap.CompressFormat.PNG, 100, it))
    }
    val video = File(root, "Motion.mp4")
    context.resources.openRawResource(R.raw.lab_motion).use { input ->
        video.outputStream().use { input.copyTo(it) }
    }
    val samples = mutableListOf(image, video, File(root, "Vector.svg"), File(root, SAMPLE_ZIP))
    if (apk) samples += File(context.applicationInfo.sourceDir).copyTo(File(root, "KArchiver-Test.apk"))
    if (library) {
        val history = HistoryRepository.get(context)
        for (sample in samples) history.record(sample)
        // Only freshly generated copies are submitted. The originals stay in Files.
        val copies = samples.map { it.copyTo(File(root, "Trash-${it.name}")) }
        check(TrashRepository.get(context).trash(copies).isComplete) { "Incomplete trash fixture" }
    }
    root
}

internal suspend fun runBackendChecks(context: Context): String = withContext(Dispatchers.IO) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "checks-").toFile()
    try {
        val zip = File(root, SAMPLE_ZIP)
        writeSampleZip(zip)
        val broken = File(root, "Broken.zip").apply { writeText("truncated") }
        val output = File(root, "Output").apply { check(mkdir()) }
        val repo = FileSystemRepository().apply { tempDir = root }
        val results = mutableListOf<String>()
        suspend fun probe(label: String, run: suspend () -> Boolean) {
            try {
                val result = if (run()) "PASS" else "FAIL"
                results += "$result  $label"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                results += "FAIL  $label · ${e.javaClass.simpleName}"
            } catch (e: UnsatisfiedLinkError) {
                results += "FAIL  $label · JNI"
            }
        }
        probe("ZIP listing") { repo.previewArchive(zip).getOrThrow().entries.any { it.name == "Documents/readme.txt" } }
        probe("ZIP integrity") { repo.testArchive(zip).getOrThrow().let { it.ok && it.entries >= 4 } }
        probe("Sift") {
            repo.searchArchiveContent(zip, TOKEN, false, 1048576L).getOrThrow()
                .any { it.name == "Documents/readme.txt" }
        }
        probe("Content search") {
            val note = File(root, "sample.txt").apply { writeText(TOKEN) }
            DeepSearch(repo).run(root, parseSearchQuery("content:$TOKEN"),
                SearchOptions(searchInContent = true, searchInArchives = false), null) {}
                .items.any { it.file == note }
        }
        val engine = LowSpaceZipEngine(File(root, "journal"))
        probe("Molt · ZIP") { engine.inspect(zip, output, 1L shl 30).let { it.eligible && it.fileCount == 4 } }
        probe("Molt · corrupt ZIP") { !engine.inspect(broken, output, 1L shl 30).eligible }
        results.joinToString("\n")
    } finally {
        root.deleteRecursively()
    }
}
