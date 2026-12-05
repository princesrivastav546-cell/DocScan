# JNI API — DocScan native engine (`libdocument_detector.so`)

Audit of the C++ engine copied from
[OSS-DocumentScanner](https://github.com/ossappscollective/OSS-DocumentScanner)
(`plugin-nativeprocessor/platforms/android`, branch `main`, MIT).
Read from the sources — not guessed. All paths below are relative to
`native/src/main/cpp/` in this repo unless stated otherwise.

Engine versions: OpenCV **4.13.0** (opencv-mobile stripped static libs),
Tesseract **5.5.1**, optional ZXing-C++ (`WITH_QRCODE`), C++20,
`-DANDROID_STL=c++_shared`, NDK 27.3.13750724, `armeabi-v7a` + `arm64-v8a`.

## 1. Binding — the class name is load-bearing

The C++ binds by **exact JNI name** to the Kotlin companion object:

```
com.akylas.documentscanner.CustomImageAnalysisCallback$Companion
```

i.e. the `external fun`s declared in
`native/src/main/java/com/akylas/documentscanner/CustomImageAnalysisCallback.kt`,
`companion object { … }`. The class itself was de-NativeScripted (it no longer
extends `com.nativescript.cameraview.ImageAnalysisCallback`), but the package,
class name and companion **must not be renamed** — the C++ symbols are
`Java_com_akylas_documentscanner_CustomImageAnalysisCallback_00024Companion_<name>`.

`System.loadLibrary("document_detector")` runs in the companion's `init` block
(failure is caught and printed, not thrown — a missing `.so` surfaces later as
`UnsatisfiedLinkError` on first call).

`JNI_OnLoad` (`document_detector.cpp`) caches global refs for
`android/graphics/Bitmap`, `Bitmap$Config`, `android/graphics/Point` and
`java/util/Vector`, and returns `JNI_VERSION_1_6`.

Native sources:

| File | Contents |
|---|---|
| `document_detector.cpp` (544 lines) | All JNI entry points + thin wrappers |
| `android_utils.cpp` | `bitmap_to_mat`, `mat_to_bitmap`, `buffer_to_mat` (YUV_420_888 → Mat) |
| `hwcap_sve.cpp` | Optional `getauxval` shim hiding SVE (only with `-DDISABLE_SVE=1`, arm64, emulator workaround) |
| `src/DocumentDetector.cpp` (728) | Corner detection, `scanPointToJSON`, `applyTransforms`, gutter split |
| `src/DocumentOCR.cpp` (485) | Tesseract OCR wrapper |
| `src/QRCode.cpp` (261) | ZXing read/generate — **entire file inside `#ifdef WITH_QRCODE`** |
| `src/Utils.cpp` | Colour palette, helpers |
| `src/WhitePaperTransform{,2}.cpp`, `src/ColorSimplificationTransform.cpp` | Crop post-transforms |
| `src/include/jsoncons/` | Header-only JSON (no extra dependency) |

## 2. Native methods (active — bound in C++ and declared in Kotlin)

All take/return through the companion object (the `thiz` is the Companion
instance). Bitmaps must be `ARGB_8888`. Calls are **blocking** — the Kotlin
wrappers run them on background threads (see `NativeScanner.kt`).

### `nativeScanJSON` — detect document corners (bitmap)

Kotlin:
```kotlin
private external fun nativeScanJSON(
    srcBitmap: Bitmap, shrunkImageHeight: Int, imageRotation: Int,
    scale: Double, options: String?
): String
```

- Detection runs on a copy shrunk so its height is `shrunkImageHeight`
  (Kotlin default 500). Pass **0** when the caller already resized the image:
  the native side then lowers its median blur from 9 → 3, because a
  pre-resized image is blurrier (`native_scan_json_mat`).
- `imageRotation`: image rotation in degrees (0/90/180/270).
- `scale`: extra multiplier applied to the returned coordinates (the detector
  works on the shrunk copy and scales points back by `resizeScale × scale`).
- `options`: JSON object, or `null`/empty for defaults. Keys read by
  `DocumentDetector::updateOptions` (all optional):

  | Key | Default | Meaning |
  |---|---|---|
  | `areaScaleMinFactor` | 0.04 | min contour area, as a fraction of image area |
  | `expectedAreaFactor` | 0.20 | expected document area fraction |
  | `expectedMaxCosine` | 0.4 | max cosine (squareness) for a candidate quad |
  | `expectedOptimalMaxCosine` | 0.3 | optimal cosine, used for ranking |
  | `minDistanceFromBorderFactor` | 0.0 | min distance of corners from the image border |
  | `contoursApproxEpsilonFactor` | 0.02 | approxPolyDP epsilon factor |
  | `borderSize` | 10.0 | border added during preprocessing |

  (Other `DetectOptions` fields — `thresh` 160, `medianBlurValue` 9,
  `bilateralFilterValue` 18, `cannyFactor` 2, etc. — are **not** reachable
  through this JSON; changing them needs a C++ edit.)

- **Return — JSON string:**
  ```json
  [[[x,y],[x,y],[x,y],[x,y]], [[[x,y],[x,y],[x,y],[x,y]]]
  ```
  An array of quads; each quad is exactly 4 integer `[x, y]` pairs in
  **source-image pixel coordinates**, ordered **top-left, top-right,
  bottom-right, bottom-left** (`DocumentDetector::sortPoints` sorts by Y,
  then X). Quads are sorted by area, largest first. `"[]"` when nothing is
  found. Kotlin helper: `pointsFromJSONString` / `pointsFromJSONArray`.

### `nativeBufferScanJSON` — detect corners (live camera frame, zero-copy)

Kotlin:
```kotlin
private external fun nativeBufferScanJSON(
    width: Int, height: Int, chromaPixelStride: Int,
    buffer1: ByteBuffer, rowStride1: Int,
    buffer2: ByteBuffer, rowStride2: Int,
    buffer3: ByteBuffer, rowStride3: Int,
    shrunkImageHeight: Int, imageRotation: Int
): String
```

Takes the three planes of a CameraX `YUV_420_888` `Image` directly
(`GetDirectBufferAddress`, no bitmap is created). Return shape is identical
to `nativeScanJSON`. **Differences from the bitmap variant:** `scale` is
fixed at 1.0 and no `options` JSON is accepted (default detector options).
Used by `CustomImageAnalysisCallback.analyze()` — this is the path the
scanner UI must use; never convert live frames to `Bitmap` first.

### `nativeScan` — legacy corner detection (object return)

Kotlin:
```kotlin
private external fun nativeScan(
    srcBitmap: Bitmap, shrunkImageHeight: Int, imageRotation: Int
): Vector<Vector<Point>>
```

Same detection, but returns `Vector<Vector<android.graphics.Point>>`
instead of JSON. Kept bound; the JSON variant is preferred
(`findDocumentCorners*` wrappers using it are commented out in Kotlin).

### `nativeCrop` — perspective-correct crop (+ transforms)

Kotlin:
```kotlin
private external fun nativeCrop(
    srcBitmap: Bitmap, points: String, transforms: String, outBitmap: Bitmap
)
```

- `points`: **one** quad as a JSON string, same format/order as above:
  `[[x,y],[x,y],[x,y],[x,y]]` = TL, TR, BR, BL, in **source bitmap pixel
  coordinates**.
- `outBitmap`: pre-allocated `ARGB_8888` bitmap at the **target size**. The
  Kotlin wrapper (`cropDocumentSync`) sizes it from the quad's edge lengths:
  `width = (|TL→TR| + |BL→BR|) / 2`, `height = (|TL→BL| + |TR→BR|) / 2`.
  Native code warps the quad onto that rectangle with
  `getPerspectiveTransform` + `warpPerspective`, then writes the result into
  `outBitmap` in place (`mat_to_bitmap`). Returns nothing; throws a Java
  `Exception` if `AndroidBitmap_getInfo` fails on the output bitmap.
- `transforms`: pipe-separated post-processing, applied in order by
  `DocumentDetector::applyTransforms` (empty string = none):

  | Token | Effect |
  |---|---|
  | `whitepaper` | whiteboard/paper enhancement v1 (`WhitePaperTransform`) |
  | `whitepaper2[_opt]` | whiteboard enhancement v2, optional option string |
  | `enhance` | text-focused enhancement (`textEnhance` in `WhitePaperTransform`): CLAHE local contrast (clip 2.0, 8×8) on L + `cv::detailEnhance` (10, 0.15) + gentle unsharp mask (σ 1.0, amount 0.5). Replaces the old bare `detailEnhance` call, which threw on the crop path's 4-channel RGBA mat and was silently skipped — Enhance used to be a no-op. |
  | `color_<resizeThreshold>_<distanceThreshold>_<nbColors>_<colorSpace>` | colour simplification; `colorSpace` is the `ColorSpace` int below (defaults: resize 100, distance 40, 5 colours, HSV) |

  Unknown tokens are ignored; a failing transform is caught and skipped.

### `nativeColorPalette` — dominant colours

Kotlin:
```kotlin
private external fun nativeColorPalette(
    srcBitmap: Bitmap, shrunkImageHeight: Int,
    colorsFilterDistanceThreshold: Int, nbColors: Int, colorPalette: Int
): String
```

Kotlin defaults: `shrunkImageHeight` 100, `colorsFilterDistanceThreshold` 20,
`nbColors` 5, `colorPalette` 2. `colorPalette` is the C++ `ColorSpace` enum
(`src/include/Utils.h`): **0 = HSV, 1 = HSL, 2 = BGR, 3 = Lab**.
Returns a JSON array of hex strings, e.g. `["#3A2E22","#E8E2D5", …]`
(`getPaletteString` → `BGRHexString`).

### `nativeOCR` — Tesseract OCR

Kotlin:
```kotlin
private external fun nativeOCR(
    srcBitmap: Bitmap, options: String, progress: FunctionCallbackProgress?
): String
```

`progress` is a Kotlin object with `onProgress(progress: Int)`; the native
side looks it up by name/signature `onProgress(I)V` and calls it from the
OCR thread. May be `null`.

**Options JSON** (all optional; `DocumentOCR::detectText`):

| Key | Default | Meaning |
|---|---|---|
| `dataPath` | `""` | Folder holding the `<lang>.traineddata` files (see §4) |
| `language` | `""` | e.g. `"eng"`, `"eng+hin"` (Tesseract language string) |
| `dpi` | `"300"` | passed as Tesseract `user_defined_dpi` |
| `oem` | `OEM_DEFAULT` (3) | Tesseract engine mode |
| `pageSegMode` | `PSM_AUTO` (3) | page segmentation mode |
| `iteratorLevel` | `RIL_PARA` (2) | result granularity |
| `rotation` | 0 | pre-rotate: 90/180/anything-else→270° |
| `trim` | false | trim whitespace of the full text |
| `adapThresholdBlockSize` | 339 | adaptive-threshold block size |
| `adapThresholdC` | 47 | adaptive-threshold constant |
| `detectContours` | 1 | 1 = find text blocks by contour detection first; 0 = whole image |
| `textDetectDilate` | 40 | dilate size for text-block detection |
| `textMorphologyEx1` | 70 | morphology kernel width |
| `textMorphologyEx2` | 4 | morphology kernel height |

**Return — JSON string** (empty string when no text was found):
```json
{
  "text": "full recognised text…",
  "blocks": [
    {"box": {"x": 12, "y": 34, "width": 200, "height": 18},
     "text": "…", "confidence": 87.5,
     "fontFamily": "…", "fontWeight": "…", "fontStyle": "…",
     "fontSize": 14, "textDecoration": "…"}
  ],
  "imageWidth": 1200, "imageHeight": 1600
}
```
Blocks are sorted top-to-bottom, left-to-right. `font*` fields are optional
and often absent. Note the pipeline: the image is thresholded, text blocks
are found by contour detection, each block is OCR'd with Tesseract, and **if
nothing is found the whole pass is retried on the inverted image**.

### QR / barcode — only when built with `WITH_QRCODE`

Without `-DWITH_QRCODE=1` (and the `zxingcpp` sources — a git submodule in the
foundation, `Akylas/zxing-cpp`, **not** present in this repo) every QR
function returns `null` (JNI) / `null` Bitmap. The skeleton builds **without**
QR support; see `native/build.gradle.kts` (`-Pdocscan.withQRCode`).

Kotlin:
```kotlin
private external fun nativeQRCodeRead(srcBitmap: Bitmap, options: String, scale: Double): String
private external fun nativeQRCodeReadBuffer(
    width: Int, height: Int, rotation: Int, buffer1: ByteBuffer, rowStride1: Int, options: String
): String
private external fun nativeGenerateQRCode(text: String, format: String, width: Int, height: Int, options: String): Bitmap
private external fun nativeGenerateQRCodeSVG(text: String, format: String, sizeHint: Int, options: String): String
```

- `nativeQRCodeRead` options JSON: `tryHarder` (bool), `rotation` (int,
  overrides the param), `resizeThreshold` (double — downscales before
  reading). `scale` scales the returned corner coordinates back up.
- `nativeQRCodeReadBuffer`: reads the **single Y plane** of a camera frame
  (grayscale); `rotation` is the frame rotation in degrees.
- **Return — JSON array** (one entry per barcode, max 1 by default):
  ```json
  [{"text": "…", "format": "QRCode", "ecLevel": "M", "orientation": 0,
    "isMirrored": false, "isInverted": false,
    "position": [[x,y],[x,y],[x,y],[x,y]]}]
  ```
  `position` is TL/TR/BR/BL scaled by `scale`. `"[]"` when nothing is found.
- `nativeGenerateQRCode`: `format` e.g. `"QRCode"`; options JSON: `ecclevel`
  (e.g. `"M"`). Returns a `Bitmap` created natively (ARGB_8888).
  `nativeGenerateQRCodeSVG` returns the barcode as an SVG string.

### `testImageProxyToBitmap` — debug helper

Kotlin:
```kotlin
private external fun testImageProxyToBitmap(
    width: Int, height: Int, chromaPixelStride: Int,
    buffer1: ByteBuffer, rowStride1: Int,
    buffer2: ByteBuffer, rowStride2: Int,
    buffer3: ByteBuffer, rowStride3: Int, outBitmap: Bitmap
)
```

Converts a YUV_420_888 frame into `outBitmap` (pre-allocated). Debug/test
only; the production path never needs it.

## 3. Declared but NOT bound (commented out on both sides)

These exist as commented-out Kotlin declarations and, in some cases, as
static C++ helpers with **no JNI export** — do not call them:

- `nativeBufferScan` (C++ `native_scan_buffer` exists, no JNI wrapper)
- `nativeScanAndQRCode` (C++ body commented out too)
- `nativeScanJSONFromProxy` / `nativeScanJSONFromProxyOnePlane`
  (C++ `native_scan_json_buffer_with_image[_one_plane]` exist, no JNI export)

## 4. Tessdata — where `nativeOCR` gets its language data

Tesseract's `TessBaseAPI::Init(dataPath, language)` receives `dataPath`
**exactly as passed in the OCR options JSON**. The foundation app
(`app/services/ocr.ts`) provisions it by downloading
`<lang>.traineddata` files on demand from
`https://github.com/tesseract-ocr/tessdata_best/raw/4.0.0/` (also
`tessdata` = standard, `tessdata_fast` = fast) into
`<files>/tesseract/<quality>/<lang>.traineddata`, and passes that folder
(the folder that **directly contains** the `.traineddata` files) as
`dataPath`, with `language` e.g. `"eng"`. No `.traineddata` ships with the
app or the repo — DocScan must download (or bundle, Phase 1 decision) the
languages it offers, into `NativeScanner.tessdataDir()` and pass that path.
`Init` failing (missing file / bad path) makes OCR return an empty string.

## 5. What the Kotlin side needs that is NOT in the copied `java/` tree

- **NativeScript `com.nativescript.cameraview`** (removed in DocScan):
  `ImageAnalysisCallback` (base class) + `ImageAsyncProcessor` (the old
  `process(ImageProxy, ImageInfo, ImageAsyncProcessor)` override),
  `CameraFlashMode` (unused import in `CropView.kt`), and
  `YuvToRgbConverter` (the foundation imported the NativeScript one in
  `extensions/Image.kt`; DocScan uses the local
  `com.akylas.documentscanner.YuvToRgbConverter` instead). The live-frame
  entry point is now `CustomImageAnalysisCallback.analyze(ImageProxy)`,
  meant to be called from a CameraX `ImageAnalysis.Analyzer` (Phase 1).
- **`ImagePicker.kt`** in the foundation is entirely commented out — not copied.
- **`utils/PDFUtils.kt` (845 lines) is deliberately NOT copied**: it imports
  `com.itextpdf` (iText 7, **AGPL**). PDF work in DocScan must use Android's
  built-in `PdfDocument` and/or `pdfbox-android` (Apache-2.0) — see README.
- Everything else the bridge needs is copied: `AutoScanHandler`,
  `CropView`, `BiMap`, `MaxSizeHashMap`, `Yuv`, `YuvToRgbConverter`
  (RenderScript-based; deprecated but present in SDK 34 — Phase 1 may
  replace it with the native buffer path), `extensions/*`,
  `utils/{FileUtils, FunctionCallback, ImageUtils}`.
