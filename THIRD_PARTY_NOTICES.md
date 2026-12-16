# Third-party model notice

The application downloads CPGA-Net LiteRT FP16 at build time from the
Hugging Face repository below. The model is not committed to this Git
repository; GitHub Actions packages it into the APK.

- Model: CPGA-Net Low-Light Enhancement, `cpga_fp16.tflite`
- Source: https://huggingface.co/litert-community/CPGA-Net-LowLight-LiteRT
- Pinned revision: `e917b2aff0eeb3ca05209e69ab9b719f46949a72`
- License declared by model repository: MIT
- Upstream: Shyandram/CPGA-Net-Pytorch

The model is provided for low-light enhancement. Its FP16 artifact is
documented for LiteRT GPU execution. The app deliberately reports a GPU
initialization failure instead of silently substituting a different model
or claiming that CPU fallback ran.
