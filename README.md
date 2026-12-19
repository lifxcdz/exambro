# Aplikasi Peserta (Android, Kotlin)

Build lewat Android Studio, atau lewat GitHub Actions (lihat PANDUAN_HP.md).

## Alur
1. **Login**: isi alamat server, ID, sandi. Atau tekan **Scan QR dari pengawas** untuk mengisi alamat server otomatis.
2. **Konfirmasi dan cek perangkat**: nama, instansi, ruang, pratinjau kamera, 12 syarat kesiapan, token ujian
   (bisa dari scan QR). Tombol **Mulai Ujian** aktif hanya kalau semua syarat hijau.
3. **Ujian**: murid memasukkan token room. Soal room itu dari dashboard tampil berwarna di aplikasi
   (subtes, timer, daftar soal, konfirmasi selesai), lalu nilai dan rekap benar/salah masuk ke dashboard.
   Ujian wajib online: kalau Wi-Fi/data mati atau server tak terjangkau, layar ujian tertutup oleh layar
   "Jaringan terputus" dan terbuka sendiri setelah tersambung (waktu tetap jalan, kejadian tercatat).

## Pelanggaran dan alarm
Alarm nyaring (jalur alarm, volume dimaksimalkan, tetap bunyi walau HP senyap), layar merah terkunci, dan laporan
ke dashboard terjadi saat peserta:
- menekan tombol **Keluar**, tombol **Kembali**, tombol Home atau Recent (layar kehilangan fokus),
- membuka split screen, mematikan layar,
- kamera mati atau izin kamera dicabut.

Alarm baru berhenti dan ujian bisa dilanjutkan setelah pengawas memasukkan **kata sandi pengawas**.
10 detik pertama setelah ujian dimulai tidak dihitung (karena dialog screen pinning Android).
Setelah ujian selesai, tombol Keluar dan Kembali tidak memicu alarm.

## Lainnya
- Anti screenshot dan rekam layar, hanya domain server yang bisa dibuka.
- Foto kamera depan kecil dikirim berkala ke server. Kamera bisa diganti ke belakang.
- Heartbeat tiap 15 detik (baterai, jaringan, kamera). Laporan ditahan saat offline lalu dikirim saat pulih.
- Admin menekan Reset login: HP peserta otomatis keluar ke layar login.

## Batasan
- Scanner QR memakai Google Play Services. HP tanpa Play Services tetap bisa isi manual.
- Android tidak bisa mendeteksi percobaan screenshot, hanya memblokirnya. Panggilan masuk tidak dipantau.
- Tanpa device owner, siswa masih bisa melepas screen pinning lewat kombinasi tombol sistem
  (tetap tercatat sebagai pelanggaran). Kiosk penuh butuh provisioning device owner.
- Cek root hanya indikasi sederhana. Alarm sangat keras: jangan diuji dekat telinga.
