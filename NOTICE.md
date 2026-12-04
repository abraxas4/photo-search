# Third-party notices

The app source in this repository has no project license file. The following
components are bundled or downloaded separately and keep their own terms.

## GeoNames data

Files: `app/src/main/assets/geocoding_data.json`,
`app/src/main/assets/geocoding_data_full.json`,
`app/src/main/assets/landmarks.json`,
`app/src/main/assets/pois_data.json`,
and Korean name hints in `app/src/main/assets/landmark_labels_lookup.json`.

Source: https://www.geonames.org/
License: Creative Commons Attribution 4.0 International (CC BY 4.0)
https://creativecommons.org/licenses/by/4.0/

## Google on-device landmark classifiers

Files (after `./scripts/fetch_landmark_models.sh`):
`app/src/main/assets/landmark_models/*.tflite` and `*_labels.txt`.

Source: https://www.kaggle.com/models/google/landmarks
License: Apache License 2.0
https://www.apache.org/licenses/LICENSE-2.0

## MobileFaceNet (face embeddings)

File: `app/src/main/assets/face_models/mobilefacenet.tflite`
SHA-256: 3b6c938672daa5e86a0c30bdf2afb46a9e25716bf81ae615679c1afb1fca44b2

Source: https://github.com/sirius-ai/MobileFaceNet_TF (Apache License 2.0);
file downloaded from https://raw.githubusercontent.com/dangnh0611/MobileFaceNet_TF/master/arch/pretrained_model/MobileFaceNet_TFLite/MobileFaceNet.tflite
(Apache-2.0 fork of the same project).
License: Apache License 2.0
https://www.apache.org/licenses/LICENSE-2.0
Note: the weights were trained on MS1M (InsightFace dataset zoo), a research face dataset.

## ML Kit face detection

Bundled model from `com.google.mlkit:face-detection` (Google ML Kit terms:
https://developers.google.com/ml-kit/terms). Runs fully on the device.

## YOLO11

File: `app/src/main/assets/yolo11n.tflite`

Source: https://github.com/ultralytics/ultralytics
License: GNU Affero General Public License v3.0 (AGPL-3.0)
https://github.com/ultralytics/ultralytics/blob/main/LICENSE
