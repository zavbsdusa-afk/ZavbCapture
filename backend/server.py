import io, json, uuid, zipfile, threading
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
import cv2, numpy as np, torch, trimesh
from PIL import Image, ImageOps
from fastapi import FastAPI, File, UploadFile, HTTPException
from fastapi.responses import FileResponse, HTMLResponse, Response
from ultralytics import YOLO, SAM
from transformers import pipeline
from tsr.system import TSR
from tsr.utils import resize_foreground

dev = "cuda" if torch.cuda.is_available() else "cpu"
yolo, live_yolo = YOLO("yolo11n.pt"), YOLO("yolo11n.pt")
sam = SAM("sam2.1_b.pt")
depth = pipeline("depth-estimation", model="depth-anything/Depth-Anything-V2-Small-hf", device=dev)
tsr = TSR.from_pretrained("stabilityai/TripoSR", config_name="config.yaml", weight_name="model.ckpt")
tsr.renderer.set_chunk_size(8192); tsr.to(dev)

app, jobs, pool, live_lock = FastAPI(), {}, ThreadPoolExecutor(1), threading.Lock()
ROOT = Path("jobs"); ROOT.mkdir(exist_ok=True)

async def read(file):
    data = await file.read()
    if len(data) > 10_000_000: raise HTTPException(413, "Image too large")
    try: return ImageOps.exif_transpose(Image.open(io.BytesIO(data))).convert("RGB")
    except Exception: raise HTTPException(400, "Not an image")

def objects(model, img):
    r = model(img, verbose=False)[0]
    return [{"label": r.names[int(b.cls)], "confidence": float(b.conf), "box": b.xyxyn[0].tolist()} for b in r.boxes]

@app.get("/", response_class=HTMLResponse)
def home(): return (Path(__file__).parent / "index.html").read_text()

@app.post("/detect")
async def detect(file: UploadFile = File(...)):
    img = await read(file)
    with live_lock: return {"objects": objects(live_yolo, img)}

def shape_of(mask):
    cs = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)[0]
    c = max(cs, key=cv2.contourArea); p = cv2.arcLength(c, True)
    n = len(cv2.approxPolyDP(c, 0.02 * p, True))
    if 4 * np.pi * cv2.contourArea(c) / (p * p + 1e-9) > 0.82: return "circle-like"
    return {3: "triangle-like", 4: "quadrilateral"}.get(n, f"irregular ({n} corners)")

def run(job, img, box=""):
    d = ROOT / job
    def stage(s): jobs[job]["stage"] = s
    try:
        stage("Detecting objects"); found = objects(yolo, img); w, h = img.size
        stage("Segmenting")
        if box or found:  # chosen box, else the largest detection
            x = [float(v) for v in box.split(",")] if box else max(found, key=lambda o: (o["box"][2]-o["box"][0]) * (o["box"][3]-o["box"][1]))["box"]
            r = sam(img, bboxes=[[x[0]*w, x[1]*h, x[2]*w, x[3]*h]], verbose=False)[0]
        else:
            r = sam(img, points=[[w/2, h/2]], labels=[1], verbose=False)[0]
        if r.masks is None: raise ValueError("No object found. Use a centred subject on a plain background.")
        mask = cv2.resize(r.masks.data[0].cpu().numpy().astype(np.uint8) * 255, (w, h), interpolation=cv2.INTER_NEAREST)
        if not mask.any(): raise ValueError("Empty segmentation")
        stage("Estimating depth and edges")
        depth(img)["depth"].save(d / "depth.png")
        cv2.imwrite(str(d / "edges.png"), cv2.Canny(cv2.cvtColor(np.array(img), cv2.COLOR_RGB2GRAY), 80, 160) & mask)
        stage("Reconstructing mesh")
        cut = img.convert("RGBA"); cut.putalpha(Image.fromarray(mask))
        a = np.array(resize_foreground(cut, 0.85)).astype(np.float32) / 255
        square = Image.fromarray(((a[..., :3] * a[..., 3:] + (1 - a[..., 3:]) * 0.5) * 255).astype(np.uint8))
        with torch.no_grad():
            mesh = tsr.extract_mesh(tsr([square], device=dev), True, resolution=256)[0]
        mesh.apply_transform(trimesh.transformations.rotation_matrix(-np.pi/2, [1, 0, 0]))
        mesh.apply_transform(trimesh.transformations.rotation_matrix(np.pi/2, [0, 1, 0]))
        stage("Cleaning mesh")
        mesh.merge_vertices()
        mesh.update_faces(mesh.nondegenerate_faces()); mesh.update_faces(mesh.unique_faces())
        mesh.remove_unreferenced_vertices()
        trimesh.smoothing.filter_taubin(mesh, iterations=8); mesh.fix_normals()
        mesh.export(d / "model.glb")
        info = {"objects": [o["label"] for o in found], "outline": shape_of(mask),
                "vertices": len(mesh.vertices), "faces": len(mesh.faces),
                "flat_surfaces": int((mesh.facets_area > 0.01 * mesh.area).sum())}
        (d / "info.json").write_text(json.dumps(info))
        jobs[job] = {"state": "done", "stage": "Done"}
    except Exception as e:
        jobs[job] = {"state": "error", "stage": f"Failed: {e}"}

@app.post("/jobs")
async def create(file: UploadFile = File(...), box: str = ""):
    img = await read(file); job = uuid.uuid4().hex
    (ROOT / job).mkdir(); jobs[job] = {"state": "queued", "stage": "Queued"}
    pool.submit(run, job, img, box)
    return {"id": job}

def check(job):
    if job not in jobs: raise HTTPException(404, "Unknown job")
    return ROOT / job

@app.get("/jobs/{job}")
def status(job: str): check(job); return jobs[job]

@app.get("/files/{job}/{name}")
def files(job: str, name: str):
    if name not in ("model.glb", "info.json", "depth.png", "edges.png"): raise HTTPException(404)
    return FileResponse(check(job) / name)

@app.get("/export/{job}/{fmt}")
def export(job: str, fmt: str, m: str = ""):
    if fmt not in ("glb", "gltf", "obj", "stl"): raise HTTPException(400, "Unknown format")
    mesh = trimesh.load(check(job) / "model.glb", force="mesh")
    if m:  # editor transform, column-major from Three.js
        mesh.apply_transform(np.array([float(v) for v in m.split(",")]).reshape(4, 4).T)
    name = f"model.{fmt}"
    if fmt == "gltf":
        buf = io.BytesIO(); name = "model-gltf.zip"
        with zipfile.ZipFile(buf, "w") as z:
            for n, data in trimesh.Scene(mesh).export(file_type="gltf").items(): z.writestr(n, data)
        data = buf.getvalue()
    else:
        data = mesh.export(file_type=fmt)
    return Response(data, media_type="application/octet-stream",
                    headers={"Content-Disposition": f'attachment; filename="{name}"'})

@app.get("/viewer/{job}", response_class=HTMLResponse)
def viewer(job: str):
    check(job)
    return (Path(__file__).parent / "viewer.html").read_text().replace("JOB", job)
