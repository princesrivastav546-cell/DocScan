# Notices — third-party components used by DocScan

DocScan itself is MIT licensed (see LICENSE). The components below keep their
own licenses; their full texts ship with their sources.

## Foundation: OSS-DocumentScanner

The C++ document engine (`native/src/main/cpp`, except this project's own
`CMakeLists.txt` header) and the Kotlin bridge
(`native/src/main/java/com/akylas/documentscanner/`) are adapted from
[OSS-DocumentScanner](https://github.com/ossappscollective/OSS-DocumentScanner)
by Martin Guillon / ossappscollective, licensed under the **MIT License**
(Copyright (c) 2022 Martin Guillon). The upstream project also carries its own
NOTICE/attribution for the libraries below.

## OpenCV 4.13.0 (opencv-mobile flavour)

Stripped OpenCV static libraries from
[nihui/opencv-mobile](https://github.com/nihui/opencv-mobile), built from
[opencv/opencv](https://github.com/opencv/opencv). OpenCV is licensed under
the **Apache License 2.0**. Used for document detection, perspective
correction and image processing. Prebuilt by the `scripts/native-libs/`
scripts (or downloaded as a release asset); never committed to this repo.

## Tesseract 5.5.1, Leptonica 1.85.0, libpng 1.6.48, libjpeg-turbo 3.1.4.1

- Tesseract ([tesseract-ocr/tesseract](https://github.com/tesseract-ocr/tesseract)):
  **Apache License 2.0**. OCR engine.
- Leptonica ([DanBloomberg/leptonica](https://github.com/DanBloomberg/leptonica)):
  BSD 2-clause license. Image processing library used by Tesseract.
- libpng: libpng license. PNG support for Leptonica.
- libjpeg-turbo: BSD-style (zlib/libjpeg-turbo) license. Linked by the
  native build (`jpeg`); not used by Leptonica in this configuration.
- Tesseract language data (`.traineddata`) is downloaded at runtime from
  `tesseract-ocr/tessdata*` (Apache 2.0) — it is not part of this repo.

## ZXing-C++ (optional, not built in the skeleton)

QR/barcode reading and generation, when enabled with `WITH_QRCODE`:
[zxing-cpp](https://github.com/zxing-cpp/zxing-cpp), **Apache License 2.0**.

## jsoncons

Header-only JSON library (`native/src/main/cpp/src/include/jsoncons`),
[jsoncons](https://github.com/danielaparker/jsoncons), **Boost Software
License 1.0**. Used for the JSON exchanged across the JNI boundary.

## Deliberately NOT used: iText 7 (AGPL)

The foundation's `utils/PDFUtils.kt` imports `com.itextpdf` (iText 7,
**AGPL**) and was not copied into this project. PDF work in DocScan uses
Android's built-in `PdfDocument` and/or `pdfbox-android` (Apache-2.0).
