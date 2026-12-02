#!/usr/bin/env bash
# Puts the OCR models into app/src/main/assets/ocr (det.mnn, rec.mnn, keys.txt), each checked
# against its SHA-256:
#  - PP-OCRv6 small, official MNN conversion: the release asset "ocr-models-ppocrv6-small-mnn"
#    of this repository (uploaded once; see README "构建");
#  - the recognizer's dictionary from PaddleOCR at a pinned commit (18708 entries; the recognizer
#    has entries + blank + space classes).
# Whether the pair really reads text is checked afterwards by the host test (tools/masktest), which
# runs the very native code of the app on rendered screens.
#
#   .github/scripts/fetch-ocr-models.sh [DEST]
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT=${1:-app/src/main/assets/ocr}
REPO=${GITHUB_REPOSITORY:-capsopasme/Assistant}
TAG=ocr-models-ppocrv6-small-mnn
PADDLE_COMMIT=dab3fe35379033fdcb2d0e9572fac0b36c9a9ebf
mkdir -p "$OUT"

fetch() { # url dest sha256
  if [ -s "$2" ] && echo "$3  $2" | sha256sum -c --status; then return 0; fi
  rm -f "$2"
  if ! curl -fSL --retry 4 --retry-delay 5 -o "$2.part" "$1"; then
    echo "::error title=OCR models::download failed: $1" >&2
    if [[ "$1" == *"/releases/download/"* ]]; then
      echo "::error title=OCR models::Create the release '$TAG' in $REPO and upload PP-OCRv6_det_small.mnn and PP-OCRv6_rec_small.mnn to it (README, 构建)." >&2
    fi
    exit 1
  fi
  if ! echo "$3  $2.part" | sha256sum -c --status; then
    echo "::error title=OCR models::checksum mismatch for $1 (got $(sha256sum "$2.part" | cut -d' ' -f1))" >&2
    exit 1
  fi
  mv "$2.part" "$2"
}

fetch "https://github.com/$REPO/releases/download/$TAG/PP-OCRv6_det_small.mnn" "$OUT/det.mnn" \
  a41bcf051c24b67c46172005915f8b8f6a0272cb30b11bf9f16cca4231d21ee1
fetch "https://github.com/$REPO/releases/download/$TAG/PP-OCRv6_rec_small.mnn" "$OUT/rec.mnn" \
  3ed704bdc5495002225237444384437617777bd962fa048d5d09d1444b98564b
fetch "https://raw.githubusercontent.com/PaddlePaddle/PaddleOCR/$PADDLE_COMMIT/ppocr/utils/dict/ppocrv6_dict.txt" "$OUT/keys.txt" \
  b5f2bfe2bdd9448429e3e82b51c789775d9b42f2403d082b00662eb77e401c5d
n=$(grep -c '' "$OUT/keys.txt")
[ "$n" -eq 18708 ] || { echo "::error title=OCR models::dictionary has $n entries, expected 18708" >&2; exit 1; }
# the old ONNX models must not linger in a cached assets directory
rm -f "$OUT"/*.onnx
ls -l "$OUT"
