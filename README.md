# DocScan

A professional document scanner for Android — CamScanner / Adobe Scan /
Microsoft Lens-inspired — built native in **Kotlin + C++**.

Camera scan with live edge detection, perspective correction, multi-page
documents, image editing, format conversion, PDF tools (merge / split /
reorder / compress / password), OCR, batch processing and watermarks.

**Status: Phase 2 (v0.3.0).** Phase 1 scanner (above) plus: bottom navigation
(Home / Documents / Tools / Settings); document management — folders,
favorites, search, trash + restore, grid/list views, share; PDF tools —
images→PDF (A4/A3/Letter/Legal, portrait/landscape, margins, password,
watermark), merge, split, reorder, rotate, compress, watermark on existing
PDFs (pdfbox-android 2.0.27.0, Apache-2.0); image converter (JPG/PNG/WEBP/
PDF, quality, resize by % or pixels, DPI stamping, target file size with
preview, watermark); batch convert/compress. Documents stay in the
file-based store (`filesDir/scans/`, see `DocumentStore.kt`) — no Room
migration: the manifest now carries folder/favorite/trash fields.

## Architecture

```
:app        Android app (com.docscan.app) — UI, navigation, documents, PDF tools
:native     Native engine module — JNI bridge + C++ core (libdocument_detector.so)
  src/main/java/com/akylas/documentscanner/   JNI bridge (package name is load-bearing, see below)
  src/main/cpp/                               C++ core: OpenCV + Tesseract (+ optional ZXing)
scripts/native-libs/                          Build/fetch the prebuilt OpenCV + Tesseract libs
docs/JNI-API.md                               Audited JNI reference (read this before touching the bridge)
```

The C++ engine is the document detector from
[OSS-DocumentScanner](https://github.com/ossappscollective/OSS-DocumentScanner)
(MIT, 2,717 stars) — `DocumentDetector` (corner detection, perspective crop,
whitepaper/enhance/colour transforms), `DocumentOCR` (Tesseract), and the
Kotlin bridge (`CustomImageAnalysisCallback` + helpers). It was adapted from
its NativeScript home: the `ImageAnalysisCallback` base class is gone, the
live-frame entry point is now `analyze(ImageProxy)` for a CameraX analyzer,
and the JNI class name was kept **exactly** the same because the C++ binds to
it by name (`com.akylas.documentscanner.CustomImageAnalysisCallback$Companion`).

### The native pipeline (why C++)

Edge detection, perspective correction, filters, enhancement and resize run in
native C++ with OpenCV — on low-end phones this is the difference between a
smooth scanner and a laggy one. The JNI boundary passes camera YUV planes
directly (`nativeBufferScanJSON` reads them in place via
`GetDirectBufferAddress`); bitmaps are only copied into a `cv::Mat` when a
file is processed. See `docs/JNI-API.md` and
`native/src/main/java/com/akylas/documentscanner/NativeScanner.kt`.

### What is NOT reused from the foundation

- **`utils/PDFUtils.kt` was deliberately not copied**: it imports
  `com.itextpdf` (iText 7, **AGPL**). PDF work in DocScan uses Android's
  built-in `PdfDocument` and/or `pdfbox-android` (Apache-2.0, declared in
  `:app`). Never add iText.
- **QR / barcode** support (`WITH_QRCODE`, ZXing-C++) is off in the skeleton:
  the `zxingcpp` sources are a git submodule in the foundation and are not in
  this repo, so the QR JNI calls return `null`. Enable later with
  `-Pdocscan.withQRCode` once the sources are vendored (see
  `native/src/main/cpp/CMakeLists.txt`).

## Building

Prerequisites: JDK 17, Android SDK (compileSdk 34), NDK **27.3.13750724**,
CMake 3.22.1+. **Local Gradle builds do not work on the dev VM** (the sandbox
blocks Gradle's loopback TCP) — GitHub Actions is the build oracle.

```sh
# 1. Install the prebuilt native libs (OpenCV 4.13.0 + Tesseract 5.5.1)
#    into native/src/main/cpp/{opencv,tesseract}. Downloads the release asset
#    from this repo's native-libs-4.13.0-5.5.1 release; if none exists yet,
#    builds the libs from source (slow first run, ~20-40 min).
scripts/fetch-native-libs.sh

# 2. Build
gradle assembleDebug
```

CI (`.github/workflows/android-ci.yml`) runs on every push/PR: fetch libs →
`assembleDebug` → unit tests → lint; on push to `main` it also builds a
**debug-signed release APK** (personal install only, never for the Play Store)
and uploads it as the `docscan-apk` artifact.

To publish the prebuilt libs as a release asset (so step 1 becomes a fast
download), run the **Build native libs** workflow
(`.github/workflows/build-native-libs.yml`, workflow_dispatch).

### Versions

| Component | Version |
|---|---|
| AGP / Kotlin / Gradle | 8.5.2 / 2.0.21 / 8.7 |
| compileSdk / targetSdk / minSdk | 34 / 34 / 24 |
| NDK / CMake | 27.3.13750724 / 3.22.1 |
| OpenCV / Tesseract | 4.13.0 (opencv-mobile) / 5.5.1 |
| CameraX | 1.3.4 |
| ABIs | `arm64-v8a`, `armeabi-v7a` |

## Roadmap

- **Phase 1 — DONE** — Scanner UI + image pipeline: CameraX preview +
  `analyze()`, live quad overlay (`CropView`), capture, manual corner
  adjustment (`CornerEditView`), crop/transform (Original / Enhance /
  Document), multi-page review (add / retake / reorder / delete), gallery
  import, file-based document store, OCR text with copy (tessdata download
  on first use).
- **Phase 2 — DONE** — Bottom navigation (Home / Documents / Tools /
  Settings); document management (folders, favorites, search, trash +
  restore, grid/list, share via FileProvider, save to Downloads);
  PDF tools (`PdfTools.kt`, pdfbox-android 2.0.27.0): images→PDF with page
  sizes, orientation, margins, password, watermark; merge, split, reorder,
  rotate, compress (image downsampling), watermark; image converter +
  resize (`ImageTools.kt`, `ConvertActivity.kt`): JPG/PNG/WEBP/PDF, quality,
  resize by %/pixels with aspect ratio, JPEG/PNG DPI stamping, target file
  size (quality search + downscale), preview with measured sizes, text
  watermark; batch convert/compress (`BatchActivity.kt`).
- **Phase 3** — Image editing (brightness/contrast/sharpness, B&W/
  grayscale/document filters, undo/redo) in the crop/edit flow.
- **Phase 4** — Polish, real release signing, Play Store readiness.

## License

MIT — see `LICENSE`. Third-party components and their licenses are credited
in `NOTICE.md`.
