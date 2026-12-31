# Third-Party Licenses & Model Attributions

Snapshot uses exclusively permissive, commercially distributable open-source models and libraries (MIT / Apache-2.0 — zero AGPL/GPL dependencies).

---

## 1. Object Detector — YOLOv9-T (`yolov9t_320.tflite`)

* **Upstream Architecture & Weights:** [MultimediaTechLab/YOLO](https://github.com/MultimediaTechLab/YOLO) (`v9-t`) via [LibreYOLO](https://github.com/LibreYOLO/libreyolo) (`LibreYOLO9t.pt`)
* **License:** MIT License
* **Copyright:** Copyright (c) 2024 Kin-Yiu, Wong and Hao-Tang, Tsui; LibreYOLO Contributors
* **Commercial Use:** Permitted (closed-source redistribution and commercial sale allowed with copyright notice).
* **Export Contract:** Input `[1, 320, 320, 3]` FLOAT32 RGB `[0..1]` NHWC; Output `[1, 2100, 84]` FLOAT32 channels-last (`cx, cy, w, h` in input pixels + 80 sigmoid COCO class scores).

```text
Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

## 2. Re-Identification Embedder — Intel OmniScaleNet (`reid_osnet_0287.tflite`)

* **Upstream Model:** [OpenVINO Open Model Zoo — `person-reidentification-retail-0287`](https://github.com/openvinotoolkit/open_model_zoo/tree/master/models/intel/person-reidentification-retail-0287) (`person-reidentification-retail-0267.onnx`)
* **License:** Apache License, Version 2.0
* **Copyright:** Copyright (c) 2023-2024 Intel Corporation
* **Commercial Use:** Permitted (closed-source redistribution and commercial sale allowed under Apache-2.0).
* **Export Contract:** Input `[1, 256, 128, 3]` FLOAT32 ImageNet-normalized RGB NHWC; Output `[1, 256]` FLOAT32 embedding vector (L2-normalized in `OsNetEmbedder`).

---

## 3. Android Libraries

* **Jetpack Media3 (`1.5.1`)**, **AndroidX WorkManager (`2.10.0`)**, **Jetpack Compose Material 3**, **LiteRT (`1.0.1`)**: Apache License, Version 2.0 (Google LLC / The Android Open Source Project).
