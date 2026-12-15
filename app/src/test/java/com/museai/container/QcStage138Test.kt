package com.museai.container

import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.3.8-bos — summary must keep MP4 link + QC packet intact. */
class QcStage138Test {
    @Test
    fun `long worker reply keeps mp4 link in summary`() {
        val link = "https://example.com/out/kipas.mp4"
        val reply = "penjelasan ".repeat(2000) + "\nPaket QC durasi 15 detik\n" + link
        val summary = BossCourier.buildSummary(
            listOf(
                CourierResult(
                    task = CourierTask("render", "Muse 2"),
                    resultText = reply,
                    delivered = true
                )
            )
        )
        assertTrue(summary.contains(link))
        assertTrue(summary.contains("Paket QC durasi 15 detik"))
        assertTrue(BossCourier.SUMMARY_MAX_CHARS >= 12000)
    }
}
