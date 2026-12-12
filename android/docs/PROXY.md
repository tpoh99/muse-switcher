# Proxy bawaan (fork tpoh99)

Versi fork ini menambahkan menu **Proxy wilayah** di dashboard Android,
supaya login Muse bisa lewat IP negara lain (Singapore/Jepang/Amerika)
tanpa aplikasi VPN terpisah.

## Cara pakai

1. Siapkan endpoint proxy milikmu sendiri, misalnya dari Ghost Proxies.
   Pilih negara Singapore, Jepang, atau Amerika, lalu salin endpoint-nya.
2. Buka **Proxy wilayah** di dashboard.
3. Tempel endpoint (`host:port:username:password`) lalu ketuk
   **Isi kolom dari tempelan**. Format `username:password@host:port` dan
   `socks5://username:password@host:port` juga diterima. Atau isi manual
   dan pilih HTTP / SOCKS5.
4. Ketuk **Tes IP keluar**. Pastikan IP dan negaranya sudah sesuai
   sebelum login.
5. Ketuk **Simpan & terapkan**, lalu tambah akun / login seperti biasa.

## Catatan penting

- Tidak ada server VPN/proxy bawaan dan server aplikasi VPN lain
  (mis. Ninja VPN) tidak dipakai — kamu memakai endpoint proxy milikmu
  sendiri.
- Proxy berlaku untuk **semua akun** di app ini, bukan beda negara per
  akun secara bersamaan.
- **Fail-closed:** kalau proxy menyala tapi gagal, halaman akun tidak
  dibuka lewat IP asli.
- Mengganti/mematikan proxy menutup halaman akun yang sedang terbuka
  (login tetap tersimpan) supaya koneksi lama tidak bocor ke jalur lama.
- Password proxy tersimpan di penyimpanan privat app.
- IP negara lain membantu, tapi akun yang sudah kena daftar tunggu/flag
  atau proxy yang terdeteksi VPN tetap bisa ditolak Muse. Tes pakai
  akun cadangan dulu.
- App fork ini memakai applicationId berbeda
  (`com.tpoh99.museswitcherproxy`, nama "Muse Switcher Proxy") jadi bisa
  terpasang berdampingan dengan versi asli tanpa menimpa akunnya.
