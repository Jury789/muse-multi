package com.museai.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline parser checks for BossCourier (no Android, no WebView).
 * Reproducible with: ./gradlew testDebugUnitTest
 * (these are the "verified offline" cases in the build note).
 */
class BossCourierTest {

    @Test
    fun `plain TUGAS lines parse in order`() {
        val tasks = BossCourier.parseTasks(
            "TUGAS: Hitung pacing 4000 pohon | UNTUK: Muse 1\n" +
                "TUGAS: Hitung biaya upgrade | UNTUK: Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Hitung pacing 4000 pohon", tasks[0].taskText)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
    }

    @Test
    fun `casual chat parses to zero tasks`() {
        assertTrue(BossCourier.parseTasks("Halo, apa kabar?").isEmpty())
        assertTrue(BossCourier.parseTasks("").isEmpty())
    }

    @Test
    fun `bullet prefix and UNTUK without pipe are accepted`() {
        val tasks = BossCourier.parseTasks(
            "- TUGAS: Buat stickman lompat\n  UNTUK: Muse 1\n" +
                "• TUGAS: Buat background UNTUK: Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Buat stickman lompat", tasks[0].taskText)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Buat background", tasks[1].taskText)
        assertEquals("Muse 2", tasks[1].targetLabel)
    }

    @Test
    fun `multi-line task text continues until next TUGAS`() {
        val tasks = BossCourier.parseTasks(
            "TUGAS: Hitung pacing\n" +
                "untuk 4000, 5000 dan 6961 pohon\n" +
                "| UNTUK: Muse 1\n" +
                "TUGAS: Cek biaya | UNTUK: Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Hitung pacing\nuntuk 4000, 5000 dan 6961 pohon", tasks[0].taskText)
    }

    @Test
    fun `worker labels with trailing punctuation and parentheses resolve`() {
        assertEquals("Muse 1", BossCourier.resolveWorker(
            CourierTask("x", "Muse 1."), listOf("Muse 1", "Muse 2")
        ))
        assertEquals("Muse 1", BossCourier.resolveWorker(
            CourierTask("x", "Muse 1 (bagian riset)"), listOf("Muse 1", "Muse 2")
        ))
        assertEquals("Muse 2", BossCourier.resolveWorker(
            CourierTask("x", "muse2"), listOf("Muse 1", "Muse 2")
        ))
        assertEquals(null, BossCourier.resolveWorker(
            CourierTask("x", "Muse 9"), listOf("Muse 1", "Muse 2")
        ))
    }

    @Test
    fun `task keys differ when only the parenthetical remark differs`() {
        // QC round 2 N5: "(4000 pohon)" vs "(5000 pohon)" are
        // different tasks — the key must NOT strip (...) from text.
        val a = CourierTask("Hitung pacing (4000 pohon)", "Muse 1")
        val b = CourierTask("Hitung pacing (5000 pohon)", "Muse 1")
        assertTrue(BossCourier.taskKey(a) != BossCourier.taskKey(b))
    }

    @Test
    fun `UNTUK without a colon is accepted after a pipe`() {
        // Colon-less UNTUK only after '|' — on its own line it
        // would be indistinguishable from an Indonesian
        // continuation line starting with "untuk".
        val tasks = BossCourier.parseTasks(
            "TUGAS: Hitung pacing | UNTUK Muse 1\n" +
                "TUGAS: Cek biaya | UNTUK Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
    }

    @Test
    fun `task keys dedupe identical tasks`() {
        val a = CourierTask("Hitung pacing", "Muse 1")
        val b = CourierTask("Hitung pacing", "Muse 1 (bagian riset)")
        assertEquals(BossCourier.taskKey(a), BossCourier.taskKey(b))
    }

    @Test
    fun `reply fingerprint ignores case and whitespace runs`() {
        val a = BossCourier.replyFingerprint(
            "TUGAS: Riset pasar | UNTUK: Muse 1\nTUGAS: Buat timeline | UNTUK: Muse 2"
        )
        val b = BossCourier.replyFingerprint(
            "  tugas:   riset   pasar | untuk: muse 1   tugas: buat timeline | untuk: muse 2  "
        )
        assertEquals(a, b)
        assertEquals(64, a.length)
    }

    @Test
    fun `dismissed reply never queues again but a new reply does`() {
        val clearedReply =
            "TUGAS: Riset pasar | UNTUK: Muse 1\nTUGAS: Buat timeline | UNTUK: Muse 2"
        val dismissed = listOf(BossCourier.replyFingerprint(clearedReply))

        // Same pre-existing reply re-emitted after a restart.
        assertFalse(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(clearedReply), dismissed
            )
        )

        // A genuinely new reply republishing the identical task
        // text has a different fingerprint and queues normally.
        val newReply = "Siap, ini pembagian barunya.\n" +
            "TUGAS: Riset pasar | UNTUK: Muse 1"
        assertTrue(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(newReply), dismissed
            )
        )
        assertEquals(
            BossCourier.taskKey(BossCourier.parseTasks(clearedReply)[0]),
            BossCourier.taskKey(BossCourier.parseTasks(newReply)[0])
        )
    }

    @Test
    fun `identical new reply at a higher reply count queues again`() {
        // QC M2: Gemini re-issuing the exact same TUGAS-only reply
        // later in the same chat must not be blocked forever; its
        // response-node count is higher than the cleared reply's.
        val reply =
            "TUGAS: Riset pasar | UNTUK: Muse 1\nTUGAS: Buat timeline | UNTUK: Muse 2"
        val dismissed = listOf(BossCourier.replyFingerprint(reply, replyCount = 3))
        assertFalse(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(reply, replyCount = 3), dismissed
            )
        )
        assertTrue(
            BossCourier.shouldQueueReply(
                BossCourier.replyFingerprint(reply, replyCount = 4), dismissed
            )
        )
    }

    @Test
    fun `mergeDismissedFingerprints dedupes and caps oldest first`() {
        val existing = (1..50).map { "fp$it" }
        val merged = BossCourier.mergeDismissedFingerprints(
            existing = existing,
            newlyDismissed = listOf("fp50", "fp51", "fp52")
        )
        assertEquals(BossCourier.MAX_DISMISSED_REPLY_FINGERPRINTS, merged.size)
        assertEquals("fp3", merged.first())
        assertEquals("fp52", merged.last())
        assertEquals(merged.distinct(), merged)
        assertEquals(
            listOf("fp1"),
            BossCourier.mergeDismissedFingerprints(
                existing = listOf("", "fp1"),
                newlyDismissed = listOf(" ", "fp1")
            )
        )
        // Re-dismissing refreshes recency: fp1 moves to the end
        // instead of being the first evicted at the cap.
        val refreshed = BossCourier.mergeDismissedFingerprints(
            existing = existing,
            newlyDismissed = listOf("fp1")
        )
        assertEquals("fp2", refreshed.first())
        assertEquals("fp1", refreshed.last())
        assertEquals(50, refreshed.size)
    }

    @Test
    fun `UNTUK at end of long continuation paragraph parses`() {
        // Live bug 2026-12-13: Gemini's motion-graphic tasks end
        // with "...link hasilnya. | UNTUK: Muse 2" as the last
        // sentence of a long paragraph. The old parser dropped
        // both tasks, so no queue appeared on Ambri's phone.
        val tasks = BossCourier.parseTasks(
            "TUGAS: Buat storyboard dari naskah ini.\n" +
                "Detik 0-3 stickman lemas, detik 3-8 dia minum, " +
                "detik 8-15 dia melompat energik.\n" +
                "Tulis timing per detik dengan rapi. | UNTUK: Muse 1\n" +
                "TUGAS: Buat animasi Three.js 2D meniru desain karakter ini.\n" +
                "character.applyJump(phase, baseY, 1.4) sambil " +
                "character.updateWave(elapsed, 0.35).\n" +
                "12.5 s.d. 15 detik: setExpression(\"happy\"), geser stickman " +
                "ke kiri dan botol ke kanan, animasikan badge " +
                "\"Cek keranjang kuning\" dengan efek pop-bounce.\n" +
                "Kerjakan dengan rapi, pastikan responsif di layar 9:16, " +
                "tidak ada error console, dan balas dengan link hasilnya. | UNTUK: Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
        assertTrue(tasks[0].taskText.contains("timing per detik"))
        assertTrue(tasks[1].taskText.contains("link hasilnya."))
        assertFalse(tasks[1].taskText.contains("UNTUK"))
    }

    @Test
    fun `numbered bold and heading TUGAS prefixes parse`() {
        val tasks = BossCourier.parseTasks(
            "1. **TUGAS:** Buat naskah | UNTUK: Muse 1.\n" +
                "## TUGAS: Buat animasi\n" +
                "Selesai dengan rapi | UNTUK Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Buat naskah", tasks[0].taskText)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
    }

    @Test
    fun `ordinary untuk without marker is not a target`() {
        val tasks = BossCourier.parseTasks(
            "TUGAS: Hitung pacing untuk Muse 1 dan Muse 2\n" +
                "untuk 4000, 5000 dan 6961 pohon"
        )
        // No UNTUK marker anywhere: the task has no target and
        // must be dropped rather than guessed.
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun `motion graphic template carries theme duration and cta`() {
        val prompt = BossTemplates.motionGraphicPrompt(
            theme = "botol minum 1 liter",
            durationSeconds = 15,
            callToAction = "Cek keranjang kuning"
        )
        assertTrue(prompt.contains("botol minum 1 liter"))
        assertTrue(prompt.contains("durasi 15 detik"))
        assertTrue(prompt.contains("Cek keranjang kuning"))
        assertTrue(prompt.contains("createCharacter()"))
        assertTrue(prompt.contains("TUGAS: [isi tugas lengkap] | UNTUK: [Muse 1 / Muse 2]"))
        assertTrue(prompt.contains("Jangan taruh naskah, desain, atau kode hanya di Canvas"))

        val other = BossTemplates.motionGraphicPrompt(
            theme = "sepatu lari ringan",
            durationSeconds = 20,
            callToAction = "Lihat di etalase"
        )
        assertTrue(other.contains("sepatu lari ringan"))
        assertTrue(other.contains("durasi 20 detik"))
        assertTrue(other.contains("jangan memaksa botol"))
    }


    @Test
    fun `bold UNTUK with colon inside bold parses`() {
        val tasks = BossCourier.parseTasks(
            "**TUGAS:** Buat naskah | **UNTUK:** Muse 1\n" +
                "- **TUGAS**: Buat animasi UNTUK: **Muse 2**"
        )
        assertEquals(2, tasks.size)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
    }

    @Test
    fun `lines after target neither retarget nor pollute task`() {
        val tasks = BossCourier.parseTasks(
            "TUGAS: Tugas A | UNTUK: Muse 1\n" +
                "Catatan contoh | UNTUK: Muse 2\n" +
                "TUGAS: Tugas B\n" +
                "Kerjakan rapi. | UNTUK: Muse 2\n" +
                "Semoga membantu, kabari saya kalau sudah jadi."
        )
        assertEquals(2, tasks.size)
        assertEquals("Tugas A", tasks[0].taskText)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
        assertFalse(tasks[1].taskText.contains("Semoga membantu"))
    }

    @Test
    fun `non-drink themes are not forced into bottle scene`() {
        for (theme in listOf("sabun cair", "hair dryer", "botol parfum")) {
            val prompt = BossTemplates.motionGraphicPrompt(theme, 15, "Cek etalase")
            assertTrue(theme, prompt.contains("jangan memaksa botol"))
            assertFalse(theme, prompt.contains("minum dari botolnya"))
        }
        val drink = BossTemplates.motionGraphicPrompt(
            "botol minum 1 liter", 15, "Cek keranjang kuning"
        )
        assertTrue(drink.contains("minum dari botolnya"))
    }

    @Test
    fun `code line breaks survive parsing`() {
        // Gemini puts example code in the task for Muse 2; a //
        // comment must not swallow the rest of the task.
        val tasks = BossCourier.parseTasks(
            "TUGAS: Pakai kode ini:\n" +
                "// buat karakter\n" +
                "createCharacter();\n" +
                "// lompat\n" +
                "jump(); | UNTUK: Muse 2"
        )
        assertEquals(1, tasks.size)
        assertTrue(tasks[0].taskText.contains("// buat karakter\ncreateCharacter();"))
        assertTrue(tasks[0].taskText.contains("// lompat\njump();"))
        assertEquals("Muse 2", tasks[0].targetLabel)
    }

    @Test
    fun `colon-less UNTUK on own line parses but untuk prose does not`() {
        val tasks = BossCourier.parseTasks(
            "TUGAS: Buat naskah\nUNTUK Muse 1\n" +
                "TUGAS: Buat animasi\n**UNTUK** Muse 2"
        )
        assertEquals(2, tasks.size)
        assertEquals("Muse 1", tasks[0].targetLabel)
        assertEquals("Muse 2", tasks[1].targetLabel)
        // Ordinary continuation starting with "untuk" is not a target.
        assertTrue(
            BossCourier.parseTasks("TUGAS: Atur jadwal\nuntuk pacing besok").isEmpty()
        )
    }

    @Test
    fun `canned drink theme is not forced into bottle scene`() {
        val prompt = BossTemplates.motionGraphicPrompt(
            "kaleng minuman", 15, "Cek etalase"
        )
        assertTrue(prompt.contains("jangan memaksa botol"))
        assertFalse(prompt.contains("minum dari botolnya"))
        assertTrue(prompt.contains("Tugas pertama diakhiri | UNTUK: Muse 1"))
        assertTrue(prompt.contains("Tugas kedua diakhiri | UNTUK: Muse 2"))
        assertTrue(prompt.contains("Jangan bertanya klarifikasi"))
    }

    @Test
    fun `motion graphic template requires rendered MP4 download`() {
        val prompt = BossTemplates.motionGraphicPrompt(
            "botol minum 1 liter", 15, "Cek keranjang kuning"
        )
        assertTrue(prompt.contains("WAJIB RENDER VIDEO"))
        assertTrue(prompt.contains("file video MP4 rasio 9:16 berdurasi 15 detik"))
        assertTrue(prompt.contains("link/file unduhan video MP4"))
        assertTrue(prompt.contains("Link space, link kode, atau animasi interaktif saja TIDAK cukup"))
        assertTrue(prompt.contains("file WebM 9:16 berdurasi 15 detik"))
        assertTrue(prompt.contains("menjelaskan alasannya dengan jujur"))
        assertTrue(prompt.contains("tombol \"Unduh Video\""))
        assertTrue(prompt.contains("link unduhan video sebagai hasil utama"))
    }

    @Test
    fun `motion graphic template has Gemini QC LOLOS REVISI loop`() {
        val prompt = BossTemplates.motionGraphicPrompt(
            "botol minum 1 liter", 15, "Cek keranjang kuning"
        )
        assertTrue(prompt.contains("PAKET QC"))
        assertTrue(prompt.contains("durasi video, resolusi, ukuran file"))
        assertTrue(prompt.contains("daftar adegan per detik"))
        assertTrue(prompt.contains("frame kunci yang sudah dia periksa sendiri"))
        assertTrue(prompt.contains("cek sinkronnya dengan storyboard Muse 1"))
        assertTrue(prompt.contains("jawab REVISI lalu keluarkan tepat 1 tugas revisi spesifik"))
        // 1.4.1 fair division: revision goes to the owner
        // of the problem (code -> Muse 1, render -> Muse 2).
        assertTrue(prompt.contains("| UNTUK: Muse 1"))
        assertTrue(prompt.contains("| UNTUK: Muse 2"))
        assertTrue(prompt.contains("wajib tulis kata LOLOS"))
        assertTrue(prompt.contains("salin link unduhan MP4 dari Muse 2 persis"))
        assertTrue(prompt.contains("Jangan mengubah link itu dan jangan mengarang link baru"))
    }

    @Test
    fun `extract result urls prioritises mp4 and filters login`() {
        val reply = "Space: https://muse.ai/s/animasi-abc. " +
            "Video: https://files.example.com/hasil.mp4?token=xyz, " +
            "ulang https://files.example.com/hasil.mp4?token=xyz " +
            "login https://accounts.google.com/signin " +
            "auth https://muse.ai/login " +
            "webm https://files.example.com/hasil.webm " +
            "lain https://example.com/lainnya"
        val urls = BossCourier.extractResultUrls(reply)
        assertEquals(3, urls.size)
        assertEquals("https://files.example.com/hasil.mp4?token=xyz", urls[0])
        assertEquals("https://files.example.com/hasil.webm", urls[1])
        assertFalse(urls.any { it.contains("accounts.google.com") })
        assertFalse(urls.any { it.contains("/login") })
        assertTrue(BossCourier.extractResultUrls("tidak ada link").isEmpty())
        assertTrue(
            BossCourier.extractResultUrls("ftp://example.com/file.mp4").isEmpty()
        )
    }

    @Test
    fun `extract result urls strips markdown and filters internal`() {
        val reply = "Video **https://files.example.com/hasil.mp4** " +
            "lokal https://192.168.1.5/hasil.mp4 " +
            "loop https://127.0.0.1/hasil.mp4 " +
            "userinfo https://example.com@evil.example.net/hasil.mp4 " +
            "penulis https://example.com/author/video.mp4"
        val urls = BossCourier.extractResultUrls(reply)
        assertTrue(urls.contains("https://files.example.com/hasil.mp4"))
        assertTrue(urls.contains("https://example.com/author/video.mp4"))
        assertFalse(urls.any { it.contains("192.168") })
        assertFalse(urls.any { it.contains("127.0.0.1") })
        assertFalse(urls.any { it.contains("@") })
        assertFalse(urls.any { it.endsWith("**") })
    }

    @Test
    fun `summary preserves result link beyond truncation`() {
        val longReply = "x".repeat(10000) +
            " https://files.example.com/hasil.mp4 " +
            "x".repeat(10000)
        val summary = BossCourier.buildSummary(
            listOf(CourierResult(CourierTask("t", "Muse 2"), longReply, true))
        )
        assertTrue(
            summary.contains("Link hasil: https://files.example.com/hasil.mp4")
        )
    }

    @Test
    fun `courier duration formats for monitor panel`() {
        assertEquals("0 dtk", BossCourier.formatDuration(-5))
        assertEquals("45 dtk", BossCourier.formatDuration(45))
        assertEquals("3 mnt 05 dtk", BossCourier.formatDuration(185))
        assertEquals("1 jam 02 mnt", BossCourier.formatDuration(3720))
    }

    @Test
    fun `buildSummary truncates long replies internally`() {
        val longReply = "x".repeat(20000)
        val summary = BossCourier.buildSummary(
            listOf(CourierResult(CourierTask("t", "Muse 1"), longReply, true))
        )
        assertTrue(summary.length < 13000)
        assertTrue(summary.contains("dipotong"))
    }
}
