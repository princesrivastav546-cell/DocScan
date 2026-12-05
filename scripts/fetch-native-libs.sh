#!/usr/bin/env bash
# Install the prebuilt native libs (OpenCV + Tesseract) for the :native module.
#
#   scripts/fetch-native-libs.sh [opencv_version] [tesseract_version]
#
# Installs into native/src/main/cpp/{opencv,tesseract} — the layout
# native/src/main/cpp/CMakeLists.txt expects:
#   opencv/{include,staticlibs/<abi>,3rdparty/libs/<abi>}
#   tesseract/{include,staticlibs/<abi>}
#
# How it gets them, in order:
#   1. Skip if already installed (marker native/src/main/cpp/.native-libs-version matches).
#   2. Download the release asset from this repo's GitHub release
#      tag native-libs-<opencv>-<tesseract> (published by
#      .github/workflows/build-native-libs.yml; SHA-verified when a .sha256 is published).
#   3. If no release asset exists yet, build from source with
#      scripts/native-libs/build.sh + package.sh (OpenCV comes from the prebuilt
#      opencv-mobile release, Tesseract/Leptonica/libpng/libjpeg-turbo are
#      compiled from source — slow on first run, ~20-40 min in CI).
#
# Never commit the installed trees: they are gitignored (.so/.a binaries stay
# out of the repo by design).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OPENCV_VERSION="${1:-4.13.0}"
TESS_VERSION="${2:-5.5.1}"
CPP_DIR="$ROOT/native/src/main/cpp"
MARKER="$CPP_DIR/.native-libs-version"
WANT="$OPENCV_VERSION/$TESS_VERSION"

# --- tessdata (offline OCR) -------------------------------------------------
# Tesseract language data for offline OCR. The app reads it from APK assets
# (TessDataManager copies assets/tessdata/*.traineddata into <files>/tesseract
# on first use). The .traineddata files are binary and cannot go through the
# text-only push path, so they are fetched here at build time — same pattern
# as the native libs above (fetched, never committed). Runs before the marker
# early-exit below so it also runs when the native libs are already cached.
TESSDATA_DIR="$ROOT/app/src/main/assets/tessdata"
TESSDATA_URL="https://github.com/tesseract-ocr/tessdata_fast/raw/main"
fetch_tessdata() { # fetch_tessdata <lang> <sha256>
    local lang="$1" want_sha="$2"
    local dest="$TESSDATA_DIR/$lang.traineddata"
    if [[ -f "$dest" ]] && [[ "$(sha256sum "$dest" | cut -d' ' -f1)" == "$want_sha" ]]; then
        echo "tessdata $lang already present ($dest)"
        return 0
    fi
    mkdir -p "$TESSDATA_DIR"
    echo "downloading tessdata $lang ..."
    curl -fL --retry 3 -sS -o "$dest.part" "$TESSDATA_URL/$lang.traineddata" \
        || { echo "cannot download $TESSDATA_URL/$lang.traineddata" >&2; return 1; }
    [[ "$(sha256sum "$dest.part" | cut -d' ' -f1)" == "$want_sha" ]] \
        || { rm -f "$dest.part"; echo "checksum mismatch for $lang.traineddata" >&2; return 1; }
    mv "$dest.part" "$dest"
    echo "installed tessdata $lang into $dest"
}
fetch_tessdata eng 7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2
fetch_tessdata hin 4c73ffc59d497c186b19d1e90f5d721d678ea6b2e277b719bee4e2af12271825

if [[ -f "$MARKER" && "$(cat "$MARKER")" == "$WANT" && -d "$CPP_DIR/opencv/include" && -d "$CPP_DIR/tesseract/include" ]]; then
    echo "native libs $WANT already installed in $CPP_DIR"
    exit 0
fi

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

install_from_stage() { # install_from_stage <dir holding opencv/android + tesseract/android>
    local stage="$1"
    [[ -d "$stage/opencv/android/include" ]] || { echo "no opencv/android in $stage" >&2; return 1; }
    [[ -d "$stage/tesseract/android/include" ]] || { echo "no tesseract/android in $stage" >&2; return 1; }
    rm -rf "$CPP_DIR/opencv" "$CPP_DIR/tesseract"
    mkdir -p "$CPP_DIR"
    cp -R "$stage/opencv/android" "$CPP_DIR/opencv"
    cp -R "$stage/tesseract/android" "$CPP_DIR/tesseract"
    # The opencv-mobile cmake config (jni/) is not used by our CMakeLists.
    rm -rf "$CPP_DIR/opencv/jni"
    echo "$WANT" > "$MARKER"
    echo "installed native libs $WANT into $CPP_DIR"
}

# --- 2. try the published release asset -------------------------------------
if "$ROOT/scripts/native-libs/fetch.sh" "$OPENCV_VERSION" "$TESS_VERSION" android --dest "$TMP" 2>"$TMP/fetch.log"; then
    install_from_stage "$TMP"
    exit 0
fi
echo "no published native-libs release asset yet (see $TMP/fetch.log):"
tail -n 5 "$TMP/fetch.log" || true
echo "falling back to building the libs from source (slow first run)…"

# --- 3. build from source ----------------------------------------------------
: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point at NDK 27.3.13750724 to build the libs}"
"$ROOT/scripts/native-libs/build.sh" "$OPENCV_VERSION" "$TESS_VERSION" android
"$ROOT/scripts/native-libs/package.sh" "$OPENCV_VERSION" "$TESS_VERSION" android
tar -xzf "$ROOT/build/native-libs/out/native-libs-android-opencv$OPENCV_VERSION-tesseract$TESS_VERSION.tar.gz" -C "$TMP"
install_from_stage "$TMP"
