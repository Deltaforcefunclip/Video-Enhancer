# Google Colab Worker

This folder contains the Google Drive Bridge worker.

## Stage 1: environment bootstrap

Open `worker.py` in Google Colab and run it. The script:

1. Mounts your Google Drive.
2. Creates `MyDrive/VideoEnhancer/{input,processing,output,failed,logs}`.
3. Reports the available GPU and FFmpeg installation.

This bootstrap does **not** process or delete videos. The folder watcher, job-state protocol, AI model, and FFmpeg export pipeline are introduced and tested in later stages.

## Open in Colab

Use the repository's `colab/worker.py` file, then choose **Open in Colab** from its GitHub view. If that option is unavailable, create a new Colab notebook and paste the file contents into a code cell.

## Runtime notes

- Select a GPU runtime when one is available.
- A T4 is not guaranteed by Colab; the script reports the GPU actually assigned.
- Do not place OAuth client secrets, access tokens, or service-account private keys in this repository.
- No web server, public port, ngrok, or Cloudflare Tunnel is used.
