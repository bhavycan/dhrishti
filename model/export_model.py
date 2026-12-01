"""Export a YOLO detection model to TFLite for the Dhrishti app (plan §7.3).

Usage (from the repo root, inside a venv with `pip install ultralytics`):

    python model/export_model.py                      # yolo11n, 320, float16
    python model/export_model.py --weights best.pt    # a custom fine-tuned model
    python model/export_model.py --imgsz 416

It writes android/app/src/main/assets/model.tflite and labels.txt. The app reads
the input size and class count from the model tensors and labels file, so a
custom model is a drop-in swap with no code change (goal G6).
"""

import argparse
import shutil
from pathlib import Path

from ultralytics import YOLO

REPO = Path(__file__).resolve().parent.parent
ASSETS = REPO / "android" / "app" / "src" / "main" / "assets"


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", default="yolo11n.pt", help="Ultralytics .pt weights")
    ap.add_argument("--imgsz", type=int, default=320, help="square input size")
    ap.add_argument("--full", action="store_true", help="float32 instead of float16")
    args = ap.parse_args()

    model = YOLO(args.weights)
    out = Path(model.export(format="tflite", imgsz=args.imgsz, half=not args.full, nms=False))
    print(f"exported: {out}")

    ASSETS.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(out, ASSETS / "model.tflite")

    names = model.names  # {id: name}
    labels = [names[i] for i in range(len(names))]
    (ASSETS / "labels.txt").write_text("\n".join(labels) + "\n", encoding="utf-8")

    size_mb = (ASSETS / "model.tflite").stat().st_size / 1e6
    print(f"wrote {ASSETS / 'model.tflite'} ({size_mb:.1f} MB) and labels.txt ({len(labels)} classes)")


if __name__ == "__main__":
    main()
