# Server Ujian + Dashboard Admin

Tanpa dependency, cukup Node.js 18 ke atas.

```
cd server
ADMIN_PASSWORD=rahasiaku node server.js
```

Buka `http://localhost:3000/admin`. Server menampilkan alamat untuk HP peserta di layar saat jalan.

## Urutan pakai
1. **Pengaturan**: kata sandi pengawas (wajib) dan interval foto.
2. **Tambah peserta**: `id,nama,instansi,kelas,kata_sandi` per baris.
3. **Room**: tekan Room baru. Isi nama, durasi, opsi acak, tampilkan nilai, dan bagikan ke semua murid
   atau murid tertentu. Setiap room punya token sendiri (otomatis 6 karakter, boleh diganti).
4. **Soal**: pilih room, lalu buat subtes dan soal langsung di dashboard (satu per satu atau impor teks, format di bawah).
   Jumlah soal bebas, tidak perlu link dari luar.
5. **Buka** room di tab Room. Murid memasukkan token room (atau scan QR dari tombol QR) di aplikasi.
6. **Peserta**: pantau status, progres, nilai, pelanggaran. Detail menampilkan foto, log, dan review jawaban.
7. **Tutup** room kalau waktu habis: murid yang belum selesai otomatis dinilai dengan jawaban yang sudah ada.
8. **Hasil**: pilih room untuk melihat rekap benar, salah, kosong, dan nilai per murid, rata-rata, tertinggi,
   terendah, sebaran nilai, serta analisis tiap soal (persen benar dan sebaran pilihan). Unduh CSV tersedia.
   Kalau kunci jawaban diperbaiki setelah ada yang selesai, tekan **Hitung ulang nilai**.

## Format impor soal
```
# Matematika | 30
Berapa 2 + 2?
A. 3
B. 4
C. 5
Kunci: B
Poin: 2

Ibu kota Indonesia?
Kunci: Jakarta | DKI Jakarta

# Bahasa Indonesia | 0
Antonim kata "besar"?
A. kecil
B. luas
Kunci: A
```
- `# Nama | menit` membuat subtes (0 atau kosong = tanpa batas waktu).
- Soal dipisah baris kosong. Pilihan A sampai F. Tanpa pilihan = isian singkat, boleh beberapa jawaban dipisah `|`.
- Opsional: `Poin: 2` dan `Gambar: https://...`.
- Nilai dihitung otomatis (0 sampai 100, berdasar poin). Isian tidak membedakan huruf besar kecil.

## Cara kerja ujian
- Satu murid bisa mengerjakan banyak room (satu kali per room). Room yang sudah selesai tidak bisa diulang kecuali admin menekan Ulangi ujian.
- Data lama (satu ujian global) otomatis dipindah menjadi satu room saat server dinyalakan pertama kali.
- Subtes dikerjakan berurutan. Timer dijalankan server, jadi tidak bisa diakali dengan mengubah jam HP.
- Waktu habis = subtes selesai otomatis. Jawaban tersimpan setiap kali dipilih.
- Kalau peserta di-reset login, jawaban dan sisa waktu tetap ada.

## Keamanan
- Ganti ADMIN_PASSWORD (default `admin123` hanya untuk coba-coba).
- `http://` tidak terenkripsi. Untuk ujian sungguhan taruh server di belakang HTTPS.
- Kata sandi peserta disimpan sebagai hash (scrypt). Foto dan log ada di `data/`, jaga akses folder itu.
- QR yang menyertakan token bisa dipakai siapa saja yang memindainya. Tampilkan hanya di ruang ujian.
- Foto kamera adalah data pribadi. Beri tahu peserta (dan orang tua kalau di bawah umur) bahwa kamera dipakai
  untuk pengawasan, dan hapus `data/` setelah ujian kalau sudah tidak diperlukan.
