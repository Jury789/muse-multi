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
     * teaches the Muse workers how to code that character.
     *
     * 1.4.1-bos fair division (agreed 2026-12-16): Muse 1's quota
     * was light and Muse 2 was overloaded, so Muse 1 now does
     * storyboard AND codes the complete HTML animation following
     * Gemini's design/example code, returning the full code in its
     * reply; Muse 2 only renders that code to 720x1280 24fps MP4
     * (HyperFrames when installed, honest ffmpeg fallback when
     * not) and returns the MP4 link first line + QC packet.
     * Gemini still QCs LOLOS/REVISI from the packet. Installing
     * HyperFrames is allowed ONLY when that is the task itself;
     * a render task installs nothing.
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

            Proyek: motion graphic 2D, rasio 9:16, durasi $duration detik, tema: $cleanTheme. $sceneLine Teks akhir: "$cleanCta".

            Di dalam isi tugasnya, sertakan versi kamu sendiri:
            1. Naskah final dan teks layar per adegan.
            2. Desain karakter stickman yang lucu dan rapi: proporsi kepala dan badan, bentuk tangan dan kaki, warna hex, mata, mulut, dan ekspresi awal, tengah, dan senang.
            3. Contoh kode untuk menggambar karakter itu, misalnya fungsi createCharacter(), lengkap dengan cara membuat dia berkedip, bernapas, melambaikan tangan, dan melompat. Jangan cuma teori, ajari Muse cara codingnya langkah demi langkah.

            PEMBAGIAN ADIL (wajib): Muse 1 yang storyboard sekaligus ngoding animasinya sampai lengkap; Muse 2 HANYA me-render. Jangan membebani Muse 2 dengan ngoding ulang, dan jangan membebani Muse 1 dengan render.

            Lalu buat tepat 2 tugas:
            Tugas pertama diakhiri | UNTUK: Muse 1 — Muse 1 membuat storyboard dan timing per detik dari naskah final kamu, LALU ngoding animasi HTML lengkapnya sendiri mengikuti desain karakter dan contoh kode kamu persis: satu file HTML mandiri 720x1280, karakter benar-benar bergerak (berkedip, bernapas, melambaikan tangan, melompat, ekspresi berubah), properti tema, teks animasi pop, kamera bergerak halus, progress bar, durasi tepat $duration detik. Muse 1 menyerahkan KODE HTML LENGKAP itu di dalam balasannya (bukan cuma link space, bukan ringkasan), supaya Muse 2 tinggal me-render kode yang sama persis. Sertakan naskah final, desain karakter, dan contoh kode kamu di dalam tugas Muse 1.
            Tugas kedua diakhiri | UNTUK: Muse 2 — Muse 2 HANYA me-render: ambil kode HTML lengkap dari balasan Muse 1 (hasil pekerja lain yang ikut dikirim kepadamu bersama ringkasan kurir; bila kode itu belum ada di tanganmu, laporkan apa adanya, jangan ngoding animasi baru sendiri). Render kode itu menjadi video MP4 720x1280 24fps berdurasi $duration detik. Bila HyperFrames sudah terpasang di komputermu, pakai HyperFrames untuk render HTML ke MP4; bila belum terpasang, JANGAN memasang apa pun — render dengan ffmpeg/alat yang sudah tersedia dan jelaskan dengan jujur alat yang dipakai. Sertakan naskah final dan storyboard ringkas di dalam tugas Muse 2 hanya untuk cek sinkron, bukan untuk ngoding ulang.
            WAJIB RENDER VIDEO: di dalam tugas Muse 2, perintahkan Muse 2 me-render hasil akhir animasinya sendiri menjadi file video MP4 rasio 9:16 berdurasi $duration detik (720x1280, 24fps), lalu membalas dengan link/file unduhan video MP4 itu. Link space, link kode, atau animasi interaktif saja TIDAK cukup dan tidak boleh dinyatakan sebagai hasil akhir. Bila MP4 benar-benar tidak bisa dibuat, Muse 2 boleh memberi file WebM 9:16 berdurasi $duration detik, tetapi wajib menjelaskan alasannya dengan jujur. Bila memungkinkan, animasinya juga diberi tombol "Unduh Video" yang mengunduh file video hasil render itu. Muse 2 membalas dengan link unduhan video sebagai hasil utama, link space hanya sebagai tambahan bila ada.
            PAKET QC: di dalam tugas Muse 2, wajibkan Muse 2 membalas dengan link unduhan video di baris pertama, lalu paket QC teks ringkas (maksimal sekitar 1200 karakter) bersama link itu: durasi video, resolusi, ukuran file, daftar adegan per detik, dan frame kunci yang sudah dia periksa sendiri (karakter bergerak, ekspresi berubah, teks akhir terbaca). Paket QC ini yang akan kamu nilai, karena file video tidak bisa dikirim lewat kurir dan kamu tidak bisa menonton videonya.
            QC OLEH KAMU: nanti saat hasil Muse 1 dan Muse 2 kembali kepadamu, nilai hasil Muse 2 dari paket QC-nya dan cek sinkronnya dengan storyboard Muse 1 serta naskah final kamu. Bila ada yang kurang, jawab REVISI lalu keluarkan tepat 1 tugas revisi spesifik untuk pemilik masalahnya: masalah kode/storyboard/gerakan ke Muse 1 dengan format TUGAS: [revisi spesifiknya] | UNTUK: Muse 1, masalah render/link/paket QC ke Muse 2 dengan format TUGAS: [revisi spesifiknya, sertakan kode HTML lengkap Muse 1 di isi tugasnya] | UNTUK: Muse 2. Bila sudah bagus, wajib tulis kata LOLOS dan salin link unduhan MP4 dari Muse 2 persis apa adanya di balasanmu, supaya bisa langsung di-tap dan diunduh. Jangan mengubah link itu dan jangan mengarang link baru.

            Karakter wajib benar-benar bergerak: berkedip, bernapas, melambaikan tangan, melompat, dan ekspresinya berubah. Dilarang gambar diam yang hanya di-zoom atau digeser.
            ATURAN IZIN (wajib masuk ke isi kedua tugas): Muse 1 dan Muse 2 DILARANG membuka situs eksternal, DILARANG browsing/mencari di web, dan DILARANG meminta izin membagikan informasi ke situs lain selama mengerjakan tugas ini. Semua pekerjaan, termasuk render MP4, wajib dilakukan di komputer Muse sendiri dengan alat yang sudah tersedia di sana. Bila butuh library seperti Three.js, pakai hanya yang sudah tersedia lokal di komputer Muse; jangan memuat library dari CDN atau situs mana pun. Bila suatu langkah terasa butuh situs eksternal, lewati langkah itu dan kerjakan dengan cara lain di komputer sendiri, lalu jelaskan di balasan.
            ATURAN PASANG ALAT (wajib masuk ke isi tugas Muse 2): Muse 2 hanya boleh memasang HyperFrames bila isi tugasnya memang memasang HyperFrames; tugas render TIDAK memasang apa pun. Bila HyperFrames belum terpasang saat tugas render, pakai ffmpeg/alat yang sudah ada dan laporkan jujur, jangan memasang diam-diam.
            Jangan taruh naskah, desain, atau kode hanya di Canvas terpisah, dan jangan tulis naskah/desain/kode di luar dua tugas itu. Balasanmu hanya dua tugas tersebut, dengan semuanya di dalam isi TUGAS supaya kurir bisa meneruskannya ke Muse.
            Jangan bertanya klarifikasi, langsung bagi tugasnya.
            Jawab hanya dengan format TUGAS: [isi tugas lengkap] | UNTUK: [Muse 1 / Muse 2]
        """.trimIndent()
    }
}
