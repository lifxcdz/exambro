# Sistem Ujian ala ExamBPPP

- `server/`  : API, bank soal, halaman ujian, dashboard admin (Node.js, tanpa dependency)
- `android/` : aplikasi peserta (Kotlin)
- `PANDUAN_HP.md` : cara update lewat HP saja

Mulai cepat:
1. `cd server && ADMIN_PASSWORD=rahasiaku node server.js`
2. Buka `http://localhost:3000/admin`: isi Pengaturan, Tambah peserta, buat Room, isi Soal di room itu, Buka room, bagikan token atau QR. Rekap ada di tab Hasil.
3. Build APK dari `android/`, install di HP peserta, scan QR atau login.
