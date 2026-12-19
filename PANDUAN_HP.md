# Panduan khusus HP (tanpa laptop)

## A. Update APK lewat GitHub (dari browser HP)
Repo kamu sudah punya workflow Build APK. Untuk versi ini ada 3 file baru/berubah di folder
`app/src/main/java/com/example/exambrowser/`: `MainActivity.kt` (ganti), `Ui.kt` dan `Alarm.kt` (baru),
dan 1 perubahan kecil di `app/build.gradle.kts`.

1. Buka repo di browser HP (mode Desktop site), masuk ke folder `app/src/main/java/com/example/exambrowser/`.
2. **Add file > Upload files**, pilih `MainActivity.kt`, `Ui.kt`, dan `Alarm.kt` dari HP. Commit changes.
   (MainActivity.kt menimpa yang lama.)
3. Buka `app/build.gradle.kts`, tekan ikon pensil, tambahkan ini di paling bawah file, lalu Commit:
   ```
   dependencies {
       implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
   }
   ```
4. Tab **Actions**: build jalan otomatis setelah commit. Tunggu hijau, unduh `app-debug.apk` dari Artifacts.
5. Hapus aplikasi lama di HP peserta, lalu pasang APK baru.
Kalau build merah, kirim baris yang diawali `e:` dari lognya.

## B. Update server di Termux
```
cd ~
mv ExamSystem ExamSystem_lama
unzip ~/storage/downloads/ExamSystem.zip
cp -r ExamSystem_lama/server/data ExamSystem/server/ 2>/dev/null
cd ExamSystem/server
termux-wake-lock
ADMIN_PASSWORD=rahasiaku node server.js
```
Baris `cp` memindahkan peserta dan pengaturan lama. Server menampilkan alamat untuk HP peserta
(contoh `http://192.168.100.11:3000`).

## C. Cara pakai room (sekali jalan)
1. Buka `http://192.168.100.11:3000/admin` di HP admin, masuk dengan ADMIN_PASSWORD.
2. Pengaturan: isi kata sandi pengawas, Simpan.
3. Tambah peserta: tempel daftar murid (`id,nama,instansi,kelas,kata_sandi`), Simpan, catat kata sandinya.
4. Room: Room baru, isi nama (contoh "Matematika PTS"), pilih Semua murid, Simpan. Catat token-nya.
5. Soal: pilih room itu, isi soal satu per satu atau tempel teks di Impor dari teks.
6. Room: tekan Buka. Murid login di aplikasi, masukkan token (atau scan QR), Mulai Ujian.
7. Selesai: tekan Tutup (yang belum selesai otomatis dinilai), lalu buka tab Hasil untuk benar, salah, kosong, nilai.

Catatan jaringan: ujian wajib online. HP murid dan HP server harus satu Wi-Fi. Kalau Wi-Fi/data mati di tengah ujian,
layar ujian tertutup dan terbuka lagi otomatis saat tersambung.
