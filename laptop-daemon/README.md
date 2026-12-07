# USB SSD Laptop Daemon for Android-DataBackup

Daemon ini memungkinkan HP Android (root) melakukan backup dan restore langsung ke folder pada SSD laptop menggunakan kabel data USB (`adb reverse`), tanpa menyimpan file arsip `.tar.zst` sementara di storage internal HP.

## Fitur Modifikasi

1. **Provider baru `USB SSD (Laptop)`** di menu Cloud (`UsbSsdClientImpl`), terintegrasi penuh dengan Backup, Restore, Reload, dan File Picker.
2. **Zero-temp USB Streaming (`StreamingCloudClient`)**:
   - Backup: `tar | zstd` berjalan via root (`RemoteRootService`) dan langsung di-stream lewat pipe ke socket TCP kabel USB ke SSD laptop.
   - Restore: stream arsip dari SSD laptop langsung di-pipe ke `zstd -d | tar -xmpf -`, lalu mengembalikan UID/GID, SELinux context, permissions, dan SSAID.
   - Skip Inkremental: mengecek ukuran data & keberadaan arsip di SSD laptop sehingga data yang tidak berubah langsung dilewati.
3. **Backup & Restore Akun Sistem Android (`accounts_ce.db` / `accounts_de.db` / `accounts.db`)**:
   - Opsi baru di *Backup Settings* dan *Restore Settings* (aktif secara default).
   - Membackup & memulihkan database akun sistem via root beserta kepemilikan & konteks SELinux-nya (memerlukan reboot segera setelah restore).

## Cara Pakai

1. Hubungkan HP ke laptop via kabel data USB dengan **USB Debugging** aktif.
2. Jalankan daemon di laptop dengan menunjuk folder SSD tujuan:
   ```bash
   python3 laptop-daemon/usb_ssd_server.py --dir /path/ke/ssd/AndroidBackup
   ```
   Daemon otomatis menjalankan `adb reverse tcp:29481 tcp:29481`.
3. Di aplikasi **DataBackup** pada HP:
   - Buka **Cloud -> Add Account -> USB SSD (Laptop)**.
   - Biarkan host `127.0.0.1` dan port `29481` (isi token jika memakai `--token`).
   - Klik **Test Connection** lalu **Continue**.
4. Pilih akun `Laptop SSD` saat melakukan Backup, Restore, atau Reload.

## Build APK lewat GitHub Actions

Push repo ini ke GitHub Anda, lalu jalankan workflow `.github/workflows/build.yaml` (**Actions -> Build -> Run workflow**). Jika secret keystore tidak disetel, workflow otomatis memakai keystore sementara untuk menandatangani APK release.
