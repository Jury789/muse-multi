package com.museai.container

/**
 * Ready-made Boss commands Ambri can send from inside the app, so
 * he never has to ask Boy to write the Gemini prompt by hand.
 * Pure string building, no Android dependencies, unit-tested.
 */
object BossTemplates {

    /**
     * Motion-graphic command for Gemini. Gemini is not just the
     * manager here: Ambri prefers Gemini's own script and character
     * design (its Canvas characters look better to him), so Gemini
     * authors the script + character design + example code and
     * teaches the Muse workers how to code that character. Muse 1
     * storyboards from Gemini's script; Muse 2 builds the Three.js
     * animation imitating Gemini's design and code.
     */
    fun motionGraphicPrompt(
        theme: String,
        durationSeconds: Int,
        callToAction: String
    ): String {
        val cleanTheme = theme.trim()
        val cleanCta = callToAction.trim()
        val duration = durationSeconds.coerceIn(5, 60)
        // Word boundaries: "sabun cair" / "hair dryer" / "botol
        // parfum" are NOT drink themes and must not get a
        // drinking-bottle scene.
        val isDrinkTheme = Regex(
            "(?i)\\b(botol\\s+minum|botol\\s+air|air\\s+mineral|" +
                "tumbler|minum\\s+air)\\b"
        ).containsMatchIn(cleanTheme)
        val sceneLine = if (isDrinkTheme) {
            "Stickman awalnya lemas karena kurang minum, lalu minum dari " +
                "botolnya dan jadi energik melompat."
        } else {
            "Stickman awalnya punya masalah yang berhubungan dengan tema itu, " +
                "lalu menemukan produk/solusinya dan jadi senang melompat. " +
                "Properti utamanya sesuaikan dengan tema, jangan memaksa botol " +
                "kalau temanya bukan botol/minuman."
        }
        return """
            BAGI TUGAS. Kali ini kamu bukan cuma mandor: kamu penulis naskah, desainer karakter, dan guru coding untuk Muse 1 dan Muse 2.

            Proyek: motion graphic 2D Three.js, rasio 9:16, durasi $duration detik, tema: $cleanTheme. $sceneLine Teks akhir: "$cleanCta".

            Di dalam isi tugasnya, sertakan versi kamu sendiri:
            1. Naskah final dan teks layar per adegan.
            2. Desain karakter stickman yang lucu dan rapi: proporsi kepala dan badan, bentuk tangan dan kaki, warna hex, mata, mulut, dan ekspresi awal, tengah, dan senang.
            3. Contoh kode Three.js untuk menggambar karakter itu, misalnya fungsi createCharacter(), lengkap dengan cara membuat dia berkedip, bernapas, melambaikan tangan, dan melompat. Jangan cuma teori, ajari Muse cara codingnya langkah demi langkah.

            Lalu buat tepat 2 tugas:
            Tugas pertama diakhiri | UNTUK: Muse 1 — Muse 1 membuat storyboard dan timing per detik dari naskah final kamu. Sertakan naskah final itu di dalam tugasnya.
            Tugas kedua diakhiri | UNTUK: Muse 2 — Muse 2 membuat animasi Three.js 2D satu file atau space, meniru desain karakter dan contoh kode kamu persis, lengkap dengan properti tema, teks animasi pop, kamera bergerak halus, progress bar, dan tombol putar ulang. Sertakan naskah final, desain karakter, dan contoh kode kamu di dalam tugasnya.
            WAJIB RENDER VIDEO: di dalam tugas Muse 2, perintahkan Muse 2 me-render hasil akhir animasinya sendiri menjadi file video MP4 rasio 9:16 berdurasi $duration detik, lalu membalas dengan link/file unduhan video MP4 itu. Link space, link kode, atau animasi interaktif saja TIDAK cukup dan tidak boleh dinyatakan sebagai hasil akhir. Bila MP4 benar-benar tidak bisa dibuat, Muse 2 boleh memberi file WebM 9:16 berdurasi $duration detik, tetapi wajib menjelaskan alasannya dengan jujur. Bila memungkinkan, animasinya juga diberi tombol "Unduh Video" yang mengunduh file video hasil render itu. Muse 2 membalas dengan link unduhan video sebagai hasil utama, link space hanya sebagai tambahan bila ada.
            PAKET QC: di dalam tugas Muse 2, wajibkan Muse 2 membalas dengan link unduhan video di baris pertama, lalu paket QC teks ringkas (maksimal sekitar 1200 karakter) bersama link itu: durasi video, resolusi, ukuran file, daftar adegan per detik, dan frame kunci yang sudah dia periksa sendiri (karakter bergerak, ekspresi berubah, teks akhir terbaca). Paket QC ini yang akan kamu nilai, karena file video tidak bisa dikirim lewat kurir dan kamu tidak bisa menonton videonya.
            QC OLEH KAMU: nanti saat hasil Muse 1 dan Muse 2 kembali kepadamu, nilai hasil Muse 2 dari paket QC-nya dan cek sinkronnya dengan storyboard Muse 1 serta naskah final kamu. Bila ada yang kurang, jawab REVISI lalu keluarkan tepat 1 tugas revisi spesifik untuk Muse 2 dengan format TUGAS: [revisi spesifiknya] | UNTUK: Muse 2. Bila sudah bagus, wajib tulis kata LOLOS dan salin link unduhan MP4 dari Muse 2 persis apa adanya di balasanmu, supaya bisa langsung di-tap dan diunduh. Jangan mengubah link itu dan jangan mengarang link baru.

            Karakter wajib benar-benar bergerak: berkedip, bernapas, melambaikan tangan, melompat, dan ekspresinya berubah. Dilarang gambar diam yang hanya di-zoom atau digeser.
            ATURAN IZIN (wajib masuk ke isi kedua tugas): Muse 1 dan Muse 2 DILARANG membuka situs eksternal, DILARANG browsing/mencari di web, dan DILARANG meminta izin membagikan informasi ke situs lain selama mengerjakan tugas ini. Semua pekerjaan, termasuk render MP4, wajib dilakukan di komputer Muse sendiri dengan alat yang sudah tersedia di sana. Bila butuh library seperti Three.js, pakai hanya yang sudah tersedia lokal di komputer Muse; jangan memuat library dari CDN atau situs mana pun. Bila suatu langkah terasa butuh situs eksternal, lewati langkah itu dan kerjakan dengan cara lain di komputer sendiri, lalu jelaskan di balasan.
            Jangan taruh naskah, desain, atau kode hanya di Canvas terpisah, dan jangan tulis naskah/desain/kode di luar dua tugas itu. Balasanmu hanya dua tugas tersebut, dengan semuanya di dalam isi TUGAS supaya kurir bisa meneruskannya ke Muse.
            Jangan bertanya klarifikasi, langsung bagi tugasnya.
            Jawab hanya dengan format TUGAS: [isi tugas lengkap] | UNTUK: [Muse 1 / Muse 2]
        """.trimIndent()
    }
}
