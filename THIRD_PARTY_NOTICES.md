# Third-Party Notices

This project bundles third-party AI model weights, font software, and open-source libraries. The [MIT License](LICENSE) in the repository root applies to BabelRead's own source code; it does not replace or override the separate licenses of the third-party components listed below.

> **Copyleft Notice:** Bundled models derived from Ultralytics YOLO11 (`yolo11s_seg.onnx`, AGPL-3.0) and `manga-image-translator` (`aot_manga.onnx`, GPL-3.0) are subject to copyleft terms when redistributed together with the application. Keep this project open-source under compatible terms when distributing builds containing these weights, or remove those optional weights if you require a strictly permissive (MIT / Apache-2.0 only) distribution.

---

## Bundled AI Models (`app/src/main/assets/models/`)

### 1. comic-text-and-bubble-detector (RT-DETR-v2)
- **Files:** `app/src/main/assets/models/rtdetr_v2.onnx`
- **Source:** [ogkalu/comic-text-and-bubble-detector (Hugging Face)](https://huggingface.co/ogkalu/comic-text-and-bubble-detector)
- **License:** Apache License 2.0
- **License text:** [`LICENSE-APACHE-2.0.txt`](LICENSE-APACHE-2.0.txt)

### 2. YOLO11s-seg (Speech Bubble & Text Segmentation)
- **Files:** `app/src/main/assets/models/yolo11s_seg.onnx`
- **Architecture / Upstream:** [Ultralytics YOLO11](https://github.com/ultralytics/ultralytics)
- **License:** GNU Affero General Public License v3.0 (AGPL-3.0)
- **License text:** [`LICENSE-AGPL-3.0.txt`](LICENSE-AGPL-3.0.txt)

### 3. AOT-GAN Manga Inpainter
- **Files:** `app/src/main/assets/models/aot_manga.onnx`
- **Upstream:** [zyddnys/manga-image-translator](https://github.com/zyddnys/manga-image-translator) (AOT-GAN inpainting weights)
- **License:** GNU General Public License v3.0 (GPL-3.0)
- **License text:** [`LICENSE-GPL-3.0.txt`](LICENSE-GPL-3.0.txt)

### 4. PP-OCRv5 Mobile Text Detector & Recognizers (Multilingual + English)
- **Files:**
  - `app/src/main/assets/models/ppocrv5_det.onnx`
  - `app/src/main/assets/models/ppocrv5_rec.onnx` + `app/src/main/assets/models/ppocrv5_dict.txt`
  - `app/src/main/assets/models/en_PP-OCRv5_mobile_rec.onnx` + `app/src/main/assets/models/en_ppocrv5_dict.txt`
- **Source:** [PaddlePaddle/PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) / [PP-OCRv5 ONNX (Hugging Face)](https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec_onnx)
- **License:** Apache License 2.0
- **License text:** [`LICENSE-APACHE-2.0.txt`](LICENSE-APACHE-2.0.txt)

### 5. English OCR Frequency Lexicon
- **Files:** `app/src/main/assets/models/en_ocr_freq_dict.txt`
- **Usage:** On-device CTC beam search and OCR post-processing frequency word list.

---

## Bundled Fonts (`app/src/main/res/font/`)

### 1. Balsamiq Sans (Regular & Bold)
- **Files:** `balsamiq_sans_regular.ttf`, `balsamiq_sans_bold.ttf`
- **Source:** [balsamiq/balsamiqsans](https://github.com/balsamiq/balsamiqsans) (via Google Fonts)
- **License:** SIL Open Font License 1.1 (OFL-1.1) — full Latin Extended / Turkish glyph support.
- **License text:** [`LICENSE-OFL-1.1.txt`](LICENSE-OFL-1.1.txt)

### 2. Comic Neue
- **Files:** `comic_neue.ttf`
- **Source:** [Google Fonts — Comic Neue](https://fonts.google.com/specimen/Comic+Neue)
- **License:** SIL Open Font License 1.1 (OFL-1.1)
- **License text:** [`LICENSE-OFL-1.1.txt`](LICENSE-OFL-1.1.txt)

### 3. Bangers
- **Files:** `bangers.ttf`
- **Source:** [Google Fonts — Bangers](https://fonts.google.com/specimen/Bangers)
- **License:** SIL Open Font License 1.1 (OFL-1.1)
- **License text:** [`LICENSE-OFL-1.1.txt`](LICENSE-OFL-1.1.txt)

---

## Major Open-Source Libraries (`app/build.gradle.kts`)

| Library | License |
| --- | --- |
| AndroidX (Compose, Room, WorkManager, DataStore, WebKit, DocumentFile, Security Crypto) | Apache License 2.0 |
| ONNX Runtime Android (`com.microsoft.onnxruntime:onnxruntime-android`) | MIT License |
| OkHttp / Coil / Kotlinx Coroutines & Serialization | Apache License 2.0 |
| Jsoup | MIT License |
| libarchive (Android wrapper) | BSD / Apache License 2.0 |
| junrar | UnRAR / Apache-compatible freeware license |
| Google ML Kit (Text Recognition & On-Device Translation) | Google APIs / ML Kit Terms of Service |
