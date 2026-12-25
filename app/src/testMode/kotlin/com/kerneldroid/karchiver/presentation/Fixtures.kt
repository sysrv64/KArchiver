package com.kerneldroid.karchiver.presentation

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val TOKEN = "karchiver-fixture-739"
internal const val SAMPLE_ZIP = "Sample.zip"

internal fun writeSampleZip(file: File) {
    ZipOutputStream(Files.newOutputStream(file.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW)).use { zip ->
        fun entry(name: String, data: ByteArray) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(data)
            zip.closeEntry()
        }
        entry("Documents/readme.txt", "First line\n$TOKEN\n".toByteArray())
        entry("資料/пример.txt", "漢字 · Пример".toByteArray())
        entry("empty.txt", byteArrayOf())
        entry("payload.bin", ByteArray(256 * 1024).also { java.util.Random(739L).nextBytes(it) })
    }
}

/** Every invocation owns a fresh directory. Never reuse or erase a previous session. */
internal fun newSamples(parent: File, count: Int): File {
    require(count in setOf(12, 100, 500))
    val root = Files.createTempDirectory(parent.toPath(), "KArchiver-Test-").toFile()
    for (name in listOf("Download", "Documents", "Movies", "Music", "Audiobooks", "Pictures",
        "DCIM", "Empty", "Copy from", "Paste here", "Long list", "Output")) {
        check(File(root, name).mkdir())
    }
    File(root, "Copy from/duplicate.txt").writeText("new")
    File(root, "Paste here/duplicate.txt").writeText("old")
    File(root, ".hidden.txt").writeText("Hidden item")
    File(root, "Documents/zero.txt").createNewFile()
    val deep = File(root, "Documents/2026/December/Длинный путь/测试/Example")
    check(deep.mkdirs())
    File(deep, "find-me.txt").writeText(TOKEN)
    repeat(count) { index ->
        File(root, "Long list/${index.toString().padStart(3, '0')} — Документ · 文件.txt")
            .writeText("Item $index")
    }
    File(root, "Long title — " + "presentation details ".repeat(6) + "資料.txt").writeText(TOKEN)
    writeSampleZip(File(root, SAMPLE_ZIP))
    File(root, "Damaged.zip").writeBytes(byteArrayOf(80, 75, 3, 4, 0))
    File(root, "Vector.svg").writeText(
        """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64" width="64" height="64">
        <rect width="64" height="64" fill="#17463e"/><circle cx="32" cy="32" r="22" fill="#98f2c8"/>
        <path d="M20 32l8 8 16-16" fill="none" stroke="#17463e" stroke-width="6"/></svg>"""
    )
    return root
}
