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

## YOLO11

File: `app/src/main/assets/yolo11n.tflite`

Source: https://github.com/ultralytics/ultralytics
License: GNU Affero General Public License v3.0 (AGPL-3.0)
https://github.com/ultralytics/ultralytics/blob/main/LICENSE
