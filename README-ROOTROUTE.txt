=== 0.15-a11y-health (versionCode 15) ===
Baru:
- Layanan aksesibilitas KOSONG (DbxA11yService). Tujuan: UID DBX diperlakukan khusus oleh aturan capture
  mic bersamaan, supaya mic DBX tidak dibisukan saat aplikasi siaran merekam. Perlu diuji di HP.
  Aktifkan lewat tombol di layar DBX (Android 13+: Info aplikasi > menu > Izinkan pengaturan terbatas).
- Lampu pantau baru: audio balik dari aplikasi siaran (hanya monitor) dan keluaran ke monitor.
- Panel KESEHATAN SINYAL tiap +-1 detik: internal, balik broadcast, mic, hasil siaran/monitor, perkiraan tunda.
- Status mic dari MicService: dibisukan sistem / tersendat / nol-murni.
Tidak diubah: alur mixer, jalur master ke virtual mic, jalur monitor, file workflow GitHub.
Catatan: versionCode naik agar layanan Shizuku (daemon) dibuat ulang dengan kode baru.

# DBX PoC v0.12 RootRoute

## Basis
Project ini dikembangkan dari `dbx-poc-v11.zip`, bukan dibuat ulang dari proyek lain.

## Arsitektur jalur audio
- Audio aplikasi sumber ditangkap melalui `AudioPolicy` dengan `ROUTE_FLAG_LOOP_BACK`.
- UID aplikasi DBX dan UID aplikasi siaran dikecualikan dari capture playback agar monitor dan suara Smule tidak masuk kembali ke Input 1.
- Master (audio internal + mic fisik) dikirim ke virtual input melalui `createAudioTrackSource`.
- Master yang sama dipantau melalui `AudioTrack` terpisah ke headset/USB/speaker.
- Jika monitor tidak dipilih, aplikasi memilih keluaran fisik otomatis, dengan prioritas headset kabel lalu USB, Bluetooth, speaker.
- Jika jalur capture atau monitor gagal dibangun, aplikasi berhenti dan menampilkan alasan. Tidak berjalan dalam keadaan setengah aktif.

## Buffer dan kestabilan
- Buffer ring diperbesar menjadi 16 blok per input.
- Feeder menunggu pre-buffer 3 blok dan memberi toleransi jitter singkat.
- Buffer hanya dirapikan ketika antrean terlalu panjang, bukan pada ambang 4 blok.
- Mixer memakai clock blok 10 ms.
- Penulisan ke virtual mic berjalan pada thread dan antrean tersendiri. Jika aplikasi siaran belum membuka mic, penulis virtual boleh menunggu tanpa menghentikan monitor.
- Mixer tidak menunggu virtual-mic writer; clock mixer tetap 10 ms. Ini mencegah audio YouTube ikut tersendat hanya karena Smule belum membuka input mic.
- Monitor memiliki thread dan antrean sendiri agar penulisan ke headset tidak menahan mixer virtual.
- Status menampilkan jumlah blok monitor yang terbuang.

## Mikrofon
- Mic fisik ditangkap oleh `MicService` dalam proses aplikasi.
- Sumber mic dicoba berurutan: VOICE_PERFORMANCE, UNPROCESSED, MIC, VOICE_RECOGNITION, VOICE_COMMUNICATION.
- UID aplikasi DBX dikecualikan dari capture preset policy untuk mencegah mic fisik DBX tertangkap kembali sebagai audio internal.
- Izin Android `RECORD_AUDIO` tetap diperlukan.

## Hak akses
Shizuku tetap digunakan sebagai kanal IPC untuk menjalankan `ProbeService` dalam proses privileged. Hak akses sistem harus berasal dari backend Root Magisk, sehingga UID proses `ProbeService` wajib `0`. UID shell `2000` ditolak untuk memulai routing.

Langkah awal:
1. Jalankan Shizuku dengan backend Root (Magisk).
2. Berikan izin penghubung Shizuku kepada DBX.
3. Tekan `Tahap 1: cek`. Hasil harus menunjukkan `uid proses = 0` dan `ROOT AKTIF`.
4. Jika UID bukan 0, jangan mulai mix. Periksa mode backend Shizuku.
5. Pilih aplikasi siaran (misalnya Smule) agar UID-nya dikecualikan dari audio internal.
6. Pilih `Policy` sebagai cara tangkap jika perlu mengecualikan aplikasi siaran.
7. Mulai mix; monitor otomatis memakai headset kabel/USB yang terdeteksi.

Catatan: ini belum membuktikan kompatibilitas Audio HAL Samsung M31. Build Android dan uji audio nyata tetap harus dilakukan pada perangkat. Routing eksklusif hanya dianggap berhasil setelah tes menunjukkan sumber tidak terdengar langsung dan master hasil olahan terdengar di monitor serta diterima aplikasi siaran.

DUAL ROUTE UPDATE (0.13)
========================

Prinsip jalur:
- Input internal dari aplikasi lain masuk ke Input 1/master, kecuali UID aplikasi
  broadcast yang dipilih.
- UID aplikasi broadcast memiliki AudioMix capture tersendiri untuk jalur balik.
- Audio balik broadcast hanya dijumlahkan pada keluaran MONITOR/headset.
- Audio balik broadcast tidak ditambahkan ke buffer master dan tidak dikirim ke
  AudioTrack virtual microphone.
- Hasil master DBX tetap dikirim ke aplikasi broadcast dan juga ke monitor.

Catatan kompatibilitas:
- Jalur balik broadcast bergantung pada apakah Android/perangkat dan aplikasi
  broadcast mengizinkan playback capture untuk UID tersebut. Jika ditolak, DBX
  tetap menjalankan master dan siaran; log akan menampilkan alasan jalur balik
  tidak tersedia.
- Build hijau hanya membuktikan proyek dapat dikompilasi. Pemisahan jalur dan
  perilaku audio wajib diuji langsung pada perangkat.

DBX 0.14 - MIC COEXISTENCE REQUEST
- AudioRecord mic capture requests setPrivacySensitive(false) on Android 11+.
- MicService reports whether Android exposes the active capture as client-silenced.
- This is a request to Android's concurrent-capture policy, not a bypass of microphone privacy rules. If the broadcast app/system policy still silences DBX, the diagnostic will expose that state and the OS/vendor policy is the remaining boundary.
