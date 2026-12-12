package com.fallahibagaskara.museswitcher

import org.junit.Assert.assertEquals
import org.junit.Test

class FileLogicTest {
    @Test fun safeNameStripsPathsAndBadChars() {
        assertEquals("report.pdf", FileLogic.safeFileName("/tmp/report.pdf"))
        assertEquals("a_b_c.txt", FileLogic.safeFileName("a:b*c.txt"))
        assertEquals("download", FileLogic.safeFileName(""))
        assertEquals("download", FileLogic.safeFileName(null))
        assertEquals("hidden", FileLogic.safeFileName("...hidden"))
    }

    @Test fun safeNameCapsLengthKeepingExtension() {
        val long = "x".repeat(200) + ".mp4"
        val out = FileLogic.safeFileName(long)
        assertEquals(120, out.length)
        assertEquals(true, out.endsWith(".mp4"))
    }

    @Test fun formatSize() {
        assertEquals("512 B", FileLogic.formatSize(512))
        assertEquals("1.5 KB", FileLogic.formatSize(1536))
        assertEquals("2.0 MB", FileLogic.formatSize(2L * 1024 * 1024))
    }

    @Test fun extractUrls() {
        val urls = FileLogic.extractUrls("Lihat https://example.com/a.mp4, dan (https://x.id/b).")
        assertEquals(listOf("https://example.com/a.mp4", "https://x.id/b"), urls)
    }
}
