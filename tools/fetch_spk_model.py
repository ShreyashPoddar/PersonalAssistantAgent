"""Fetch the WeSpeaker ResNet34 speaker-verification model (ONNX, 26 MB; WeSpeaker, trained on VoxCeleb, CC BY 4.0)
into the app's assets for the voice lock (core/audio/SpeakerNet.kt). Run once before building:
    python tools/fetch_spk_model.py
"""
import shutil
from pathlib import Path

from huggingface_hub import hf_hub_download

dst = Path(__file__).resolve().parent.parent / "app/src/main/assets/spk/wespeaker_resnet34.onnx"
dst.parent.mkdir(parents=True, exist_ok=True)
src = hf_hub_download("Wespeaker/wespeaker-voxceleb-resnet34-LM", "voxceleb_resnet34_LM.onnx")
shutil.copyfile(src, dst)
print("saved", dst, dst.stat().st_size // 1024 // 1024, "MB")
