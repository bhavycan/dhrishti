# YOLO model for the app

The app loads `android/app/src/main/assets/model.tflite` and `labels.txt`. It reads the
input size and class count from the model and labels file, so you can swap in another
YOLOv8/YOLO11 detection model by replacing those two files (G6). Optionally add
`assets/announce.txt` (one class per line) to choose which classes are spoken; otherwise
the default list from plan §7.4 is used.

Without these files the app still runs: it says "Object detection unavailable" and
keeps working with the sensor only.

## Export (Windows, Python 3.10)

The current Ultralytics release can't export TFLite on Windows, so it's pinned to
**8.4.82**. The TensorFlow export dependencies must be installed **before** exporting:
installing them from inside the export fails on Windows (a running process locks
protobuf's `.pyd`).

```
python -m venv model/.venv
model/.venv/Scripts/python -m pip install -r model/requirements.txt
model/.venv/Scripts/python -m pip install "tensorflow>=2.0.0,<=2.19.0" "tf_keras<=2.19.0" "sng4onnx>=1.0.1" "onnx_graphsurgeon>=0.3.26" "ai-edge-litert>=1.2.0" "onnx>=1.12.0,<2.0.0" "onnxslim>=0.1.82" onnxruntime "protobuf>=5"
model/.venv/Scripts/python -m pip install --no-deps "onnx2tf>=1.26.3,<1.29.0"
mkdir model/work && cd model/work
../.venv/Scripts/python ../export_model.py            # yolo11n, 320 px, float16
```

TensorFlow needs a few GB of RAM during the export: close other heavy programs first.

**Alternative (no local install):** in Google Colab, run `pip install ultralytics==8.4.82`,
then `yolo export model=yolo11n.pt format=tflite imgsz=320 half=True`. Download
`yolo11n_saved_model/yolo11n_float16.tflite` as `model.tflite`, and write the 80 COCO
class names (one per line, in order) to `labels.txt`.

## Options

```
python ../export_model.py --imgsz 416          # bigger input: more accurate, slower
python ../export_model.py --weights best.pt    # custom fine-tuned model (phase 2)
```
