# Google Colab Worker

Worker ini menghubungkan Google Drive dengan pipeline AI Video Enhancer. Semua komunikasi melalui folder Google Drive; tidak ada web server, port publik, ngrok, atau Cloudflare Tunnel.

## Yang diproses

- Model: **Real-ESRGAN x2plus** resmi dari proyek Xintao.
- Fokus: rekonstruksi detail tekstur dan tepi serta peningkatan resolusi 2x. Hasil dapat terlihat lebih tajam, tetapi detail yang direkonstruksi model bukan detail asli yang pasti.
- Inferensi: GPU CUDA dengan FP16 dan pemrosesan tile 256 untuk membatasi penggunaan VRAM.
- Video: frame diproses satu per satu; audio sumber dipasangkan kembali sebagai AAC.
- Output: `MyDrive/VideoEnhancer/output/AI_Enhanced_<nama-asli>.mp4`.
- Input asli baru dihapus setelah MP4 hasil lolos pemeriksaan; jika gagal, file dipindahkan ke `failed/` agar tidak hilang.
- Cache frame lokal dibersihkan setelah setiap job.

## Cara menjalankan

1. Buka notebook Colab siap pakai: [Open in Google Colab](https://colab.research.google.com/github/Deltaforcefunclip/Video-Enhancer/blob/main/colab/Video_Enhancer_Colab.ipynb).
2. Pilih **Runtime → Change runtime type → GPU**, lalu jalankan cell utama. Notebook mengunduh `worker.py` terbaru dari repositori.
3. Di Colab pilih **Runtime → Change runtime type → GPU**. T4 tidak dijamin; Colab menentukan GPU yang tersedia.
4. Jalankan seluruh isi cell dan izinkan akses Google Drive.
5. Biarkan cell worker berjalan. Saat file video muncul di folder `input/`, worker akan memprosesnya otomatis.
6. Setelah hasil muncul di `output/`, aplikasi Android akan menemukannya pada pemeriksaan berikutnya dan mengunduh ke Galeri.

## Folder Drive

```
MyDrive/VideoEnhancer/
  input/       # Android mengunggah video ke sini
  processing/  # file yang sedang dikerjakan
  output/      # hasil MP4 yang siap diunduh aplikasi
  failed/      # input yang gagal diproses, tidak dihapus
  logs/        # log tiap job
```

## Catatan penting

- Worker hanya berjalan selama sesi Colab aktif. Ini bukan layanan 24/7; buka dan jalankan lagi setelah sesi terputus.
- Tipe GPU dan batas waktu sesi mengikuti ketersediaan serta kebijakan Colab. Waktu proses bergantung pada resolusi, FPS, durasi, dan GPU; tidak dijamin selesai dalam 1–3 menit.
- Pipeline membangun ulang video pada FPS rata-rata sumber. Video variable-frame-rate (VFR) dapat mengalami perubahan timing kecil; uji video sumber terlebih dahulu.
- File hasil memiliki resolusi 2x sumber. Ukuran file dapat lebih besar dan proses video panjang/beresolusi tinggi bisa memakan waktu.
- Jika proses gagal, periksa file log di `logs/` dan video sumber di `failed/`. Jangan hapus file gagal sebelum penyebabnya diketahui.
- Model weight diunduh ke penyimpanan sementara Colab, bukan ke repositori atau Google Drive.
- Tidak perlu mengubah OAuth Android, SHA-1, atau secret GitHub untuk menjalankan worker ini.

### Catatan kompatibilitas Python 3.13

Colab terbaru menggunakan Python 3.13. Worker tidak lagi memasang paket BasicSR/Real-ESRGAN melalui paket PyPI lama (yang gagal saat membuat metadata pada Python 3.13). Worker mengambil source resmi kedua proyek dan memuatnya langsung, lalu memasang dependensi pendukung tanpa mengubah PyTorch/CUDA bawaan Colab.
