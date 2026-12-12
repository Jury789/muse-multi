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
            Tugas kedua diakhiri | UNTUK: Muse 2 — Muse 2 membuat animasi Three.js 2D satu file atau space, meniru desain karakter dan contoh kode kamu persis, lengkap dengan properti tema, teks animasi pop, kamera bergerak halus, progress bar, dan tombol putar ulang. Sertakan naskah final, desain karakter, dan contoh kode kamu di dalam tugasnya. Muse 2 membalas dengan link hasil.

            Karakter wajib benar-benar bergerak: berkedip, bernapas, melambaikan tangan, melompat, dan ekspresinya berubah. Dilarang gambar diam yang hanya di-zoom atau digeser.
            Jangan taruh naskah, desain, atau kode hanya di Canvas terpisah, dan jangan tulis naskah/desain/kode di luar dua tugas itu. Balasanmu hanya dua tugas tersebut, dengan semuanya di dalam isi TUGAS supaya kurir bisa meneruskannya ke Muse.
            Jangan bertanya klarifikasi, langsung bagi tugasnya.
            Jawab hanya dengan format TUGAS: [isi tugas lengkap] | UNTUK: [Muse 1 / Muse 2]
        """.trimIndent()
    }
}
