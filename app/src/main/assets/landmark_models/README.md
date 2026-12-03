This folder is empty in the git checkout.

Run `./scripts/fetch_landmark_models.sh` from the repository root before
building. That script downloads Google's six on-device landmark classifiers
and writes:

- `europe.tflite`, `asia.tflite`, `north_america.tflite`,
  `south_america.tflite`, `africa.tflite`, `oceania_antarctica.tflite`
- a matching `*_labels.txt` (English names, one per output index) extracted
  from each model's embedded `probability-labels-en.txt`

The models are not committed because each file is around 20–50 MB (about
260 MB together), over GitHub's recommended file size and awkward to clone.
