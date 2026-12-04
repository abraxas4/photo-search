# Face similarity measurement (box, Dec 2026)

`measure.py` embeds LFW pairs (`logasja/lfw`, `pairs/test` split on Hugging Face: 1100 same-person and 1100
different-person pairs) with the app's model and the same 4-point alignment, using OpenCV YuNet as a stand-in
for ML Kit's landmarks, and prints cosine-similarity distributions.

Results (MobileFaceNet, RGB, (v-127.5)/128, 4-point alignment):

| | median | 5th pct | 95th pct | 99th pct | max |
|---|---|---|---|---|---|
| same person | 0.768 | 0.569 | | | |
| different people | ~0.00 | | 0.278 | 0.399 | 0.460 |

| threshold | same-person pairs matched | different-person pairs matched |
|---|---|---|
| 0.40 | 99.4% | 1.00% |
| 0.45 | 98.6% | 0.18% |
| 0.50 | 98.0% | 0.00% |
| 0.55 | 96.5% | 0.00% |
| 0.60 | 91.5% | 0.00% |

Best accuracy 99.32% at 0.46. Box-only crops without alignment are much worse (85.7%), so alignment matters.
LFW is adult celebrity photos; family photos of children over the years will look different.
