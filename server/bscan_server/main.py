"""Serveur B-Scan : API REST, file d'attente de calcul, visualiseur 3D web."""
import json
import secrets as _secrets
import shutil
import threading
import time
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import Depends, FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from fastapi.staticfiles import StaticFiles

from . import __version__, config, db, pipeline, printing

bearer = HTTPBearer(auto_error=False)


def require_token(cred: HTTPAuthorizationCredentials | None = Depends(bearer)) -> None:
    if cred is None or not _secrets.compare_digest(cred.credentials, config.get_token()):
        raise HTTPException(status_code=401, detail="Jeton invalide")


def scan_dir(sid: str) -> Path:
    return config.SCANS_DIR / sid


def _worker(stop: threading.Event) -> None:
    """Calcule les scans un par un. Les scans « de nuit » attendent la plage horaire."""
    while not stop.is_set():
        scan = db.next_waiting(night_ok=config.is_night())
        if scan is None:
            stop.wait(2)
            continue
        sid = scan["id"]
        db.update(sid, status="calcul", progress=0.0, message="Démarrage")

        def progress(p: float, msg: str, _sid=sid) -> None:
            db.update(_sid, progress=p, message=msg)

        try:
            res = pipeline.run(scan, scan_dir(sid), progress)
            db.update(sid, status="termine", progress=1.0, message="Terminé",
                      finished=time.time(), result=res["files"],
                      scale_known=int(res["scale_known"]))
        except Exception as e:  # noqa: BLE001 - on veut remonter toute erreur à l'appli
            db.update(sid, status="erreur", message=str(e))


@asynccontextmanager
async def lifespan(app: FastAPI):
    config.ensure_dirs()
    db.init()
    config.get_token()
    stop = threading.Event()
    t = threading.Thread(target=_worker, args=(stop,), daemon=True)
    t.start()
    yield
    stop.set()


app = FastAPI(title="B-Scan", version=__version__, lifespan=lifespan)
# Page du visualiseur et bibliothèque three.js (hébergée localement, aucune dépendance externe)
app.mount("/static", StaticFiles(directory=config.WEB_DIR), name="static")


@app.get("/api/health")
def health():
    return {"app": "B-Scan", "version": __version__, "dry_run": config.DRY_RUN,
            "engines": pipeline.engines(), "night": config.NIGHT}


@app.get("/")
def home():
    return FileResponse(config.WEB_DIR / "viewer.html")


@app.get("/viewer")
def viewer():
    return FileResponse(config.WEB_DIR / "viewer.html")


@app.post("/api/scans", dependencies=[Depends(require_token)])
def create_scan(name: str = Form("Sans nom"), mode: str = Form("objet"),
                quality: str = Form("normale"), schedule: str = Form("maintenant")):
    if mode not in config.MODES:
        raise HTTPException(400, f"mode doit être parmi {config.MODES}")
    if quality not in config.QUALITY:
        raise HTTPException(400, f"quality doit être parmi {tuple(config.QUALITY)}")
    if schedule not in config.SCHEDULES:
        raise HTTPException(400, f"schedule doit être parmi {config.SCHEDULES}")
    scan = db.create(name.strip()[:80] or "Sans nom", mode, quality, schedule)
    (scan_dir(scan["id"]) / "photos").mkdir(parents=True, exist_ok=True)
    return scan


@app.post("/api/scans/{sid}/photos", dependencies=[Depends(require_token)])
async def upload_photo(sid: str, file: UploadFile = File(...), pose: str = Form("")):
    scan = db.get(sid)
    if not scan:
        raise HTTPException(404, "Scan inconnu")
    if scan["status"] != "envoi":
        raise HTTPException(409, "Ce scan n'accepte plus de photos")
    name = Path(file.filename or "photo.jpg").name  # pas de chemin venant du client
    if not name.lower().endswith((".jpg", ".jpeg", ".png")):
        raise HTTPException(400, "Format de photo non pris en charge")
    pose_data = None
    if pose:  # position ARCore de la photo : {"t": [x, y, z]} en mètres
        try:
            pose_data = json.loads(pose)
            t = pose_data["t"]
            if len(t) != 3 or not all(isinstance(v, (int, float)) for v in t):
                raise ValueError
        except (ValueError, KeyError, TypeError):
            raise HTTPException(400, "pose invalide")
    folder = scan_dir(sid)
    with open(folder / "photos" / name, "wb") as f:
        shutil.copyfileobj(file.file, f)
    if pose_data is not None:
        with (folder / "poses.jsonl").open("a", encoding="utf-8") as pf:
            pf.write(json.dumps({"image": name, "pose": {"t": pose_data["t"]}}) + "\n")
    count = len(list((folder / "photos").iterdir()))
    db.update(sid, photos=count)
    return {"photos": count}


@app.post("/api/scans/{sid}/start", dependencies=[Depends(require_token)])
def start_scan(sid: str):
    scan = db.get(sid)
    if not scan:
        raise HTTPException(404, "Scan inconnu")
    if scan["photos"] < config.MIN_PHOTOS:
        raise HTTPException(400, f"Il faut au moins {config.MIN_PHOTOS} photos")
    if scan["status"] != "envoi":
        raise HTTPException(409, "Scan déjà lancé")
    msg = (f"En attente de la nuit ({config.NIGHT.split('-')[0]} h)"
           if scan["schedule"] == "nuit" else "En file d'attente")
    db.update(sid, status="en_attente", message=msg)
    return db.get(sid)


@app.post("/api/scans/{sid}/retry", dependencies=[Depends(require_token)])
def retry_scan(sid: str):
    """Relance un scan en erreur sans renvoyer les photos."""
    scan = db.get(sid)
    if not scan:
        raise HTTPException(404, "Scan inconnu")
    if scan["status"] != "erreur":
        raise HTTPException(409, "Seul un scan en erreur peut être relancé")
    db.retry(sid)
    return db.get(sid)


@app.get("/api/scans", dependencies=[Depends(require_token)])
def list_scans():
    return db.list_all()


@app.get("/api/scans/{sid}", dependencies=[Depends(require_token)])
def get_scan(sid: str):
    scan = db.get(sid)
    if not scan:
        raise HTTPException(404, "Scan inconnu")
    return scan


@app.get("/api/scans/{sid}/model", dependencies=[Depends(require_token)])
def get_model(sid: str, file: str = "modele.glb"):
    scan = db.get(sid)
    if not scan or scan["status"] != "termine":
        raise HTTPException(404, "Modèle non disponible")
    if file not in scan["result"]:  # seuls les fichiers produits sont servis
        raise HTTPException(404, "Fichier inconnu")
    return FileResponse(scan_dir(sid) / "result" / file, filename=file)


@app.post("/api/scans/{sid}/export", dependencies=[Depends(require_token)])
def export_for_print(sid: str, format: str = Form("stl"), target_mm: float | None = Form(None),
                     axis: str = Form("longest"), orient: str = Form("auto")):
    """Fichier prêt pour un slicer (Bambu Studio, Cura...). Rapport dans l'en-tête X-BScan-Report."""
    scan = db.get(sid)
    if not scan or scan["status"] != "termine":
        raise HTTPException(404, "Modèle non disponible")
    res = scan_dir(sid) / "result"
    source = res / "modele.obj" if (res / "modele.obj").exists() else res / "modele.ply"
    if not source.exists():
        raise HTTPException(404, "Modèle non disponible")
    try:
        path, report = printing.prepare(
            source, scan_dir(sid) / "print", fmt=format, target_mm=target_mm, axis=axis,
            orient=orient, scale_known=scan["scale_known"])
    except printing.PrintError as e:
        raise HTTPException(400, str(e))
    return FileResponse(path, filename=f"{scan['name']}.{format}",
                        headers={"X-BScan-Report": json.dumps(report)})


@app.delete("/api/scans/{sid}", dependencies=[Depends(require_token)])
def delete_scan(sid: str):
    if not db.get(sid):
        raise HTTPException(404, "Scan inconnu")
    db.delete(sid)
    shutil.rmtree(scan_dir(sid), ignore_errors=True)
    return {"ok": True}
