#!/bin/sh
# Run on a PC (NVIDIA GPU recommended), Python 3.10/3.11: sh setup.sh
set -e
cd "$(dirname "$0")"
[ -d TripoSR ] || git clone https://github.com/VAST-AI-Research/TripoSR.git
python -m venv .venv && . .venv/bin/activate
pip install torch torchvision
grep -vE "transformers|gradio" TripoSR/requirements.txt | sed "s/==.*//" > req.txt
pip install -r req.txt "transformers>=4.45,<5" ultralytics fastapi uvicorn python-multipart onnxruntime
PYTHONPATH=TripoSR uvicorn server:app --host 0.0.0.0 --port 8000
