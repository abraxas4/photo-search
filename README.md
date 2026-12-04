# Photo Search

온디바이스 사진 검색 앱입니다. 명함 글자(OCR), 사물 태그, 찍은 장소·날짜, 랜드마크를 폰 안에서만 처리하고, 영어와 한글로 검색합니다.

An Android app that searches the photos on the phone. Optical character recognition (business cards), object tags, the place and date a photo was taken, and landmark names are all produced on the device. You can search in English or Korean.

There is no `INTERNET` permission. The app does not upload photos.

Package: `io.github.abraxas4.photosearch`  
Current version: 1.0.10 (versionCode 11)

## What it does

- **OCR** of Korean and other text, including phone numbers and email on business cards (ML Kit Text Recognition, downloaded by Google Play services).
- **Object tags** from a bundled YOLOv11 nano model.
- **Place and date tags** from EXIF, with offline reverse geocoding (GeoNames-derived city and landmark lists packed in the APK).
- **Landmark tags** are the union of two sources: nearby named places from GPS (within 2 km), and a photo-content classifier (Google's on-device landmark models) when the top score is at least 0.9. Either side is enough for a tag to be stored.
- **People** (on-device only): ML Kit face detection (bundled model), 4-point alignment to 112x112, MobileFaceNet embeddings (128-d), incremental clustering by cosine similarity. The People screen lists clusters biggest first; name one ("이 사람은 누구예요?") and the name becomes searchable. Clusters can be merged (also by giving two clusters the same name), renamed, and a wrong face can be removed. New faces close to a named person get that name automatically. Face match threshold is 0.55 cosine (approved in 1.0.10), see `faces/FaceConfig.kt` and `tools/face_threshold/`. Saving a name also pulls in unnamed clusters that match that person at the same threshold (logged `PERSON_AUTO_MERGE`). Tapping a face lets you move it to another person: faces in the same person that are closer to the target than to the rest of their current person come along, after a preview (logged `FACE_REASSIGN`); the picked face is marked user-confirmed. Index Now re-clusters unnamed faces from scratch while named people keep their names and act as anchors.
- **Index Now** = full re-index of every photo (OCR, objects, place/date, landmarks, faces), resumable after a kill; new photos are still indexed automatically.
- **Photo detail** swipes left/right through the current result list.
- **Search** looks at OCR text, tags, place, date, landmark names and person names. Known Korean names are stored as `English/한글` so either language matches.
- **Background indexing** continues after you leave the app; a notification shows progress. Indexing runs when the battery is at least 50% or the phone is charging.
- An in-app **Logs** screen records limit decisions (`PAUSE_REASON`, `LANDMARK_LOW_CONF`, and similar).

The six vision landmark models are not in this git checkout (about 260 MB). Run the fetch script below before a release build that should recognize landmarks from the photo itself. GPS landmark tags, OCR, and YOLO still work without them.

## Build

You need JDK 17 and the Android SDK (compile/target SDK 35, min SDK 29).

```bash
git clone https://github.com/abraxas4/photo-search.git
cd photo-search
./scripts/fetch_landmark_models.sh   # ~260 MB; skip only if you do not need vision landmarks
./gradlew :app:assembleDebug
# or, with a keystore (see Signing):
./gradlew :app:assembleRelease
```

The release build is arm64-v8a only, which covers current phones including the Galaxy S25 Ultra.

Unit tests (no models required):

```bash
./gradlew :app:testDebugUnitTest
```

## Signing

The repository does not contain a keystore or a password. A release build is signed only when you provide the four values below, either as environment variables or as entries in `~/.gradle/gradle.properties` (see `gradle.properties.example`):

| Variable | Meaning |
| --- | --- |
| `PHOTOSEARCH_STORE_FILE` | Absolute path to the keystore |
| `PHOTOSEARCH_STORE_PASSWORD` | Keystore password |
| `PHOTOSEARCH_KEY_ALIAS` | Key alias (defaults to `photo-search` if omitted) |
| `PHOTOSEARCH_KEY_PASSWORD` | Key password (defaults to the store password if omitted) |

Example:

```bash
export PHOTOSEARCH_STORE_FILE="$HOME/keys/photo-search.keystore"
export PHOTOSEARCH_STORE_PASSWORD='...'
export PHOTOSEARCH_KEY_ALIAS=photo-search
export PHOTOSEARCH_KEY_PASSWORD='...'
./gradlew :app:assembleRelease
```

If those values are missing, `assembleRelease` still produces an unsigned APK.

## Licenses of bundled and downloaded components

This repository does not choose a license for the app source itself. Third-party data and models have their own terms. Please read them before you redistribute an APK:

- **GeoNames** city and points-of-interest data (the JSON files under `app/src/main/assets/`, used for offline geocoding and GPS landmark names): [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Attribution: [GeoNames](https://www.geonames.org/).
- **Google landmarks on-device classifiers** (the six TFLite models downloaded by `scripts/fetch_landmark_models.sh`): [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0). Source: [Kaggle — google/landmarks](https://www.kaggle.com/models/google/landmarks).
- **MobileFaceNet** face embedding TFLite model (`app/src/main/assets/face_models/mobilefacenet.tflite`, 5.1 MB): [Apache License 2.0](https://github.com/sirius-ai/MobileFaceNet_TF/blob/master/LICENSE). Source: [sirius-ai/MobileFaceNet_TF](https://github.com/sirius-ai/MobileFaceNet_TF), TFLite file from the Apache-2.0 fork [dangnh0611/MobileFaceNet_TF](https://github.com/dangnh0611/MobileFaceNet_TF). It was trained on the MS1M face dataset (research dataset); check that this is acceptable for your use.
- **YOLO11** nano TFLite model (`app/src/main/assets/yolo11n.tflite`): [AGPL-3.0](https://github.com/ultralytics/ultralytics/blob/main/LICENSE) (Ultralytics). Distributing an app that includes this model may require you to offer the corresponding source under AGPL-3.0. Confirm that this is acceptable before you ship a build.

Other libraries (AndroidX, TensorFlow Lite, ML Kit, Coil, WorkManager, Room, and so on) are pulled in by Gradle and keep their own licenses.
