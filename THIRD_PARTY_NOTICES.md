# Third-party model notice

The application downloads VDSR LiteRT FP16 at build time from Hugging Face. The binary is not committed to this repository; GitHub Actions packages it into the APK.

- Model: VDSR (Very Deep Super-Resolution), `vdsr_256_fp16.tflite`
- Source: https://huggingface.co/mlboydaisuke/vdsr-litert
- File size: approximately 1.35 MB
- Input/output: NHWC [1,256,256,1], normalized luminance [0,1]
- License: MIT
- Original weights: twtygqyy/pytorch-vdsr
- Original paper: Kim et al., "Accurate Image Super-Resolution Using Very Deep Convolutional Networks", CVPR 2016.

This VDSR artifact refines luminance at its input resolution; it does not perform x2 upscaling. The Android pipeline preserves source video dimensions and original chroma planes, maps the learned luminance residual to the source frame, and passes the decoder presentation timestamps to the encoder.
