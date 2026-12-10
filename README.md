# Photo Search

온디바이스 사진 검색 앱입니다. 명함 글자(OCR), 사물 태그, 찍은 장소·날짜, 랜드마크를 폰 안에서만 처리하고, 영어와 한글로 검색합니다.

An Android app that searches the photos on the phone. Optical character recognition (business cards), object tags, the place and date a photo was taken, and landmark names are all produced on the device. You can search in English or Korean.

There is no `INTERNET` permission. The app does not upload photos.

Package: `io.github.abraxas4.photosearch`  
Current version: 1.0.15 (versionCode 16)

## What it does

- **OCR** of Korean and other text, including phone numbers and email on business cards (ML Kit Text Recognition, downloaded by Google Play services).
- **Object tags** from a bundled YOLOv11 nano model.
- **Place and date tags** from EXIF, with offline reverse geocoding (GeoNames-derived city and landmark lists packed in the APK).
- **Landmark tags** are the union of two sources: nearby named places from GPS (within 2 km), and a photo-content classifier (Google's on-device landmark models) when the top score is at least 0.9. Either side is enough for a tag to be stored.
- **App Logs**: Share sends the complete log file (plus crash log and limits) as an attachment via FileProvider; failures are logged `LOG_SHARE_FAILED` and shown as a toast. Filter chips All / Faces / Indexing / Errors filter the view (the log file is untouched); Copy copies the filtered entries.
- **Photo grid long-press** (v1.0.14): select photos; 삭제 (system trash, recoverable, Android 11+), 공유, 갤러리에서 열기, 정보. After the system confirms, the photos are removed from the index (logged `PHOTO_DELETE_*`).
- **Viewer zoom** (v1.0.14): pinch and double-tap zoom, pan when zoomed; swipe between photos at 1x.
- **Country aliases** (offline table, `tools/country_aliases/`): place tags also carry the country's ISO codes, common English names and Korean names, e.g. `uk`, `gb`, `gbr`, `britain`, `영국` (and England/Scotland/Wales/Northern Ireland by location), `us`, `usa`, `america`, `미국`. Already indexed photos get them once in the background from their stored place (no re-index), logged `COUNTRY_ALIAS_APPLIED`.
- **People** (on-device only): ML Kit face detection (bundled model), 4-point alignment to 112x112, MobileFaceNet embeddings (128-d), incremental clustering by cosine similarity. The People screen lists clusters biggest first; name one ("이 사람은 누구예요?") and the name becomes searchable. Clusters can be merged (also by giving two clusters the same name), renamed, and a wrong face can be removed. New faces close to a named person get that name automatically. Face match threshold is 0.60 cosine (approved in 1.0.11; 0.55 in 1.0.10), see `faces/FaceConfig.kt` and `tools/face_threshold/`. Saving a name also pulls in unnamed clusters that match that person at the same threshold (logged `PERSON_AUTO_MERGE`). Tapping a face lets you move it to another person: faces in the same person that are closer to the target than to the rest of their current person and at least 0.60 similar to the target come along (others logged `FACE_REASSIGN_SKIP`), after a preview where you can tap faces to leave them out (`FACE_REASSIGN_EXCLUDED`); the picked face and left-out faces are marked user-confirmed, and automatic steps (auto-assign, auto-merge, Index Now for the same detection) never move confirmed faces. Index Now re-clusters unnamed faces from scratch while named people keep their names and act as anchors.
- **Learning from corrections** (1.0.13): every face you take out of a person (빼기, moving it to someone else, or leaving it out of a move preview for that target) is remembered for that person in `face_rejects`, grouped by look-alike. From then on no automatic step (new photos, Index Now, auto-merge after naming, faces that move along) gives that person a face that is at least as similar to those removed faces as to the person itself (`FACE_REJECT_BLOCK`, `PERSON_AUTO_MERGE_REJECT_SKIP`, `FACE_REASSIGN_REJECT_SKIP`). No new threshold: it compares the two. 빼기 first shows the person's other faces that look more like the removed one (at least 0.60), to take out together or tap to keep. **안 맞는 얼굴 정리** on a person finds the biggest group of look-alike faces in it and proposes the faces less than 0.60 similar to that group, or as close to faces already taken out; they go to the most similar other person or a new cluster. Moving a face back forgets it; 잊기 forgets everything learned for a person.
- **Faces without eye landmarks** (mostly profiles; 1.0.13): the crop can only be cut by the box, which measured 85.7% instead of 99.3% on LFW, so these faces are no longer grouped automatically. They go to **자동 분류 안 됨** at the end of the People list, never count as evidence for anyone, and can be moved to a person by hand.
- **Left/right alignment check** (1.0.13): ML Kit documents LEFT_EYE as the subject's own left eye, but developers have reported the opposite. Both readings are fitted to the 112x112 template and the one that fits wins; with the wrong reading the old code shrank the face to about a quarter of the crop. `FACE_ALIGN_LABELS_SWAPPED` in the log means the labels came the other way round on this phone: then run Index Now once. During that Index Now a named face whose embedding changed keeps its name (`FACE_LABEL_CARRIED`); use 정리 afterwards.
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
