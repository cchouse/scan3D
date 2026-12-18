import os, sys, time, tempfile, json
os.environ["BSCAN_DRY_RUN"] = "1"
os.environ["BSCAN_DATA"] = tempfile.mkdtemp()
from pathlib import Path; sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from fastapi.testclient import TestClient
from bscan_server.main import app
from bscan_server import config, pipeline
from datetime import datetime

# plage de nuit
config.NIGHT = "22-7"
assert config.is_night(datetime(2026,1,1,23)) and config.is_night(datetime(2026,1,1,3)) and not config.is_night(datetime(2026,1,1,12))

def wait(c, h, sid, ok=("termine","erreur")):
    for _ in range(40):
        st = c.get(f"/api/scans/{sid}", headers=h).json()
        if st["status"] in ok: return st
        time.sleep(0.3)
    return st

with TestClient(app) as c:
    health = c.get("/api/health").json()
    assert health["app"] == "B-Scan" and "engines" in health, health
    assert c.get("/viewer").status_code == 200 and c.get("/").status_code == 200
    assert c.get("/static/vendor/three/build/three.module.js").status_code == 200
    assert c.get("/static/vendor/three/addons/loaders/GLTFLoader.js").status_code == 200
    assert c.get("/api/scans").status_code == 401
    h = {"Authorization": "Bearer " + config.get_token()}
    assert c.get("/api/scans", headers={"Authorization": "Bearer faux"}).status_code == 401

    # --- scan avec poses ARCore -> taille réelle connue
    s = c.post("/api/scans", data={"name": "Test é", "mode": "piece", "quality": "rapide"}, headers=h).json()
    sid = s["id"]
    assert s["schedule"] == "maintenant" and s["scale_known"] is False
    assert c.post("/api/scans", data={"schedule": "jamais"}, headers=h).status_code == 400
    assert c.post(f"/api/scans/{sid}/start", headers=h).status_code == 400
    for i in range(10):
        r = c.post(f"/api/scans/{sid}/photos", files={"file": (f"p{i}.jpg", b"x")},
                   data={"pose": json.dumps({"t": [i*0.1, 0.0, 1.0]})}, headers=h)
        assert r.status_code == 200, r.text
    assert c.post(f"/api/scans/{sid}/photos", files={"file": ("a.jpg", b"x")}, data={"pose": "pas du json"}, headers=h).status_code == 400
    assert c.post(f"/api/scans/{sid}/photos", files={"file": ("a.jpg", b"x")}, data={"pose": '{"t":[1,2]}'}, headers=h).status_code == 400
    r = c.post(f"/api/scans/{sid}/photos", files={"file": ("../../evil.jpg", b"x")}, headers=h)
    assert r.json()["photos"] == 11
    poses = pipeline.read_poses(config.SCANS_DIR / sid)
    assert len(poses) == 10, len(poses)
    ref = config.SCANS_DIR / sid / "ref.txt"
    assert pipeline.write_reference_file(poses, ref) == 10 and ref.read_text().splitlines()[0].startswith("p0.jpg 0.0 0.0 1.0")
    assert c.post(f"/api/scans/{sid}/start", headers=h).status_code == 200
    st = wait(c, h, sid); print(st["status"], st["message"], st["result"], "échelle:", st["scale_known"])
    assert st["status"] == "termine" and st["scale_known"] is True
    assert c.get(f"/api/scans/{sid}/model", headers=h).status_code == 200
    assert c.get(f"/api/scans/{sid}/model?file=../token.txt", headers=h).status_code == 404

    # --- export impression
    r = c.post(f"/api/scans/{sid}/export", data={"format": "stl"}, headers=h)
    assert r.status_code == 200, r.text
    rep = json.loads(r.headers["X-BScan-Report"]); print("export:", rep)
    assert rep["dimensions_mm"] == [100.0, 100.0, 100.0] and rep["etanche"]     # cube de 10 cm, taille réelle
    r = c.post(f"/api/scans/{sid}/export", data={"format": "3mf", "target_mm": "50", "axis": "z"}, headers=h)
    assert r.status_code == 200 and json.loads(r.headers["X-BScan-Report"])["dimensions_mm"] == [50.0]*3
    assert c.post(f"/api/scans/{sid}/export", data={"format": "obj"}, headers=h).status_code == 400
    assert c.post(f"/api/scans/{sid}/export", data={"format": "stl"}).status_code == 401

    # --- calcul de nuit : en journée le scan reste en attente
    config.NIGHT = "3-4"; 
    if config.is_night(): config.NIGHT = "5-6"
    s2 = c.post("/api/scans", data={"name": "Nuit", "schedule": "nuit"}, headers=h).json()
    for i in range(8):
        c.post(f"/api/scans/{s2['id']}/photos", files={"file": (f"n{i}.jpg", b"x")}, headers=h)
    r = c.post(f"/api/scans/{s2['id']}/start", headers=h).json()
    assert r["status"] == "en_attente" and "nuit" in r["message"].lower(), r
    time.sleep(3)
    assert c.get(f"/api/scans/{s2['id']}", headers=h).json()["status"] == "en_attente"
    config.NIGHT = "0-24" if False else "0-23"   # simule la nuit : plage couvrant l'heure actuelle
    if not config.is_night(): config.NIGHT = "0-24"
    st2 = wait(c, h, s2["id"]); print("nuit ->", st2["status"], "échelle:", st2["scale_known"])
    assert st2["status"] == "termine" and st2["scale_known"] is False
    # sans échelle : export sans taille -> avertissement
    r = c.post(f"/api/scans/{s2['id']}/export", data={"format": "stl"}, headers=h)
    assert any("inconnue" in w for w in json.loads(r.headers["X-BScan-Report"])["avertissements"])
    assert c.delete(f"/api/scans/{sid}", headers=h).json()["ok"]

    # --- relance d'un scan en erreur (sans renvoyer les photos)
    from bscan_server import db
    s3 = c.post("/api/scans", data={"name": "Erreur"}, headers=h).json()["id"]
    assert c.post(f"/api/scans/{s3}/retry", headers=h).status_code == 409        # pas en erreur
    assert c.post(f"/api/scans/{s3}/retry").status_code == 401
    assert c.post("/api/scans/inconnu/retry", headers=h).status_code == 404
    db.update(s3, status="erreur", message="Échec de colmap.exe (voir logs.txt du scan)")
    r = c.post(f"/api/scans/{s3}/retry", headers=h)
    assert r.status_code == 200 and r.json()["status"] == "en_attente", r.text
    st3 = wait(c, h, s3); print("relance ->", st3["status"])
    assert st3["status"] == "termine"

    # --- erreur « introuvable » : reprise automatique au redémarrage du serveur
    s4 = c.post("/api/scans", data={"name": "Moteur absent"}, headers=h).json()["id"]
    s5 = c.post("/api/scans", data={"name": "Vraie erreur"}, headers=h).json()["id"]
    db.update(s4, status="erreur", message="COLMAP introuvable : lance installer.bat")
    db.update(s5, status="erreur", message="Reconstruction impossible : pas assez de recoupement")
    db.init()                                                   # = redémarrage du serveur
    assert db.get(s5)["status"] == "erreur"                      # une vraie erreur reste une erreur
    assert db.get(s4)["status"] in ("en_attente", "calcul", "termine")
    assert wait(c, h, s4)["status"] == "termine"
print("TOUS LES TESTS OK")
