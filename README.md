# Aplikasi Peserta (Android, Kotlin)

Buka folder ini di Android Studio (Koala atau lebih baru), tunggu Gradle sync,
lalu **Build > Build APK(s)**. Hasil: `app/build/outputs/apk/debug/app-debug.apk`.

## Alur di HP peserta
1. **Login**: isi alamat server (contoh `http://192.168.1.10:3000`), ID, dan kata sandi dari penyelenggara.
2. **Konfirmasi data**: nama, ID, instansi, ruang tampil dari server.
3. **Cek perangkat** (semua harus ✔ baru tombol Mulai aktif): izin kamera, izin mikrofon, kamera depan,
   kamera menyala, volume speaker, koneksi server, versi Android, resolusi layar, indikasi root,
   baterai, split screen, token ujian terisi.
4. **Mulai Ujian**: token diverifikasi server, lalu halaman ujian terbuka di WebView terkunci.

## Saat ujian
- Screen pinning, anti screenshot (`FLAG_SECURE`), back dimatikan, hanya domain yang diizinkan.
- Kamera depan tampil kecil di kiri atas, bisa ganti ke kamera belakang.
- Foto kecil (320 px) dikirim ke server tiap N detik (diatur admin) untuk proctoring.
- Heartbeat tiap 15 detik: baterai, kualitas jaringan, status kamera. Indikator baterai dan jaringan tampil di layar.
- Pelanggaran (keluar layar, split screen, kamera mati, izin dicabut) langsung dilaporkan ke server dan
  mengunci layar sampai pengawas memasukkan kata sandi. Kalau jaringan putus, laporan ditahan lalu dikirim saat pulih.
- Kalau admin menekan **Reset login**, HP peserta otomatis keluar ke layar login.
- Keluar dari ujian lewat tombol "Keluar" + kata sandi pengawas.

## Batasan yang perlu diketahui
- Belum dites di perangkat dan belum dicompile di lingkungan pembuatan. Kalau ada error build, kirim pesannya.
- Android tidak bisa mendeteksi percobaan screenshot, hanya memblokirnya. Panggilan masuk tidak dipantau.
- Tanpa device owner, siswa masih bisa melepas screen pinning lewat kombinasi tombol sistem
  (efeknya tercatat sebagai pelanggaran keluar layar). Kiosk penuh butuh provisioning device owner.
- Cek root hanya indikasi sederhana dan bisa dikelabui.
- Aplikasi mengizinkan `http://` supaya bisa dipakai di jaringan lokal.
  Untuk ujian sungguhan pakai server HTTPS.
