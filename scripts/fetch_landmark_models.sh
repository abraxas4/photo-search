#!/usr/bin/env bash
# Download Google's on-device landmark classifier models (Apache 2.0) and write
# the English label files the app loads from assets/landmark_models/.
#
# Usage (from the repository root):
#   ./scripts/fetch_landmark_models.sh
#
# Needs: curl, python3, about 400 MB of free disk while unpacking.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/assets/landmark_models"
TMP="$ROOT/.landmark-download"
mkdir -p "$OUT" "$TMP"

# Kaggle region slug and the asset filename stem used by VisionLandmarkClassifier
regions='europe:europe
asia:asia
north-america:north_america
south-america:south_america
africa:africa
oceania-antarctica:oceania_antarctica'

echo "Downloading landmark models into $OUT"
echo "$regions" | while IFS=: read -r slug stem; do
  [ -n "$slug" ] || continue
  url="https://www.kaggle.com/api/v1/models/google/landmarks/tfLite/classifier-${slug}-v1/1/download"
  archive="$TMP/${slug}.tar.gz"
  echo "  $slug ..."
  curl -fL --retry 3 --retry-delay 2 -o "$archive" "$url"
  size=$(wc -c < "$archive" | tr -d ' ')
  if [ "$size" -lt 1000000 ]; then
    echo "error: $archive is only $size bytes (expected tens of MB). The Kaggle URL may have returned an error page." >&2
    exit 1
  fi
  extract="$TMP/${slug}"
  rm -rf "$extract"
  mkdir -p "$extract"
  tar -xzf "$archive" -C "$extract"
  tflite=$(find "$extract" -name '*.tflite' -print | head -n 1)
  if [ -z "$tflite" ]; then
    echo "error: no .tflite in $archive" >&2
    exit 1
  fi
  cp "$tflite" "$OUT/${stem}.tflite"
  python3 - "$tflite" "$OUT/${stem}_labels.txt" <<'PY'
import sys, zipfile
src, dest = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src) as z:
    name = "probability-labels-en.txt"
    if name not in z.namelist():
        raise SystemExit(f"{src} has no {name}; contents: {z.namelist()}")
    data = z.read(name)
open(dest, "wb").write(data)
PY
  echo "    wrote $OUT/${stem}.tflite ($(wc -c < "$OUT/${stem}.tflite" | tr -d ' ') bytes) and ${stem}_labels.txt"
done

rm -rf "$TMP"
echo "Done. You can now assemble a release APK."
