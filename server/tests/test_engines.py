"""Teste l'enchaînement COLMAP -> OpenMVS avec de FAUX moteurs (scripts Python).

Ce test vérifie notre orchestration : ordre des étapes, choix des options selon la version
de COLMAP (3.x ou 4.x), contrôle des outils avant un long calcul. Il ne vérifie PAS que les
vrais COLMAP/OpenMVS acceptent ces commandes : seul un vrai scan le prouve.
"""
import json
import os
import stat
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
os.environ["BSCAN_DATA"] = tempfile.mkdtemp()

from bscan_server import config, pipeline  # noqa: E402

FAKE = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path

name = os.path.basename(sys.argv[0])
args = sys.argv[1:]
with open(os.environ["FAKE_LOG"], "a") as f:
    f.write(json.dumps({"tool": name, "args": args, "cwd": os.getcwd()}) + "\n")

def val(flag):
    return args[args.index(flag) + 1] if flag in args else None

OLD = ["--ImageReader.single_camera", "--SiftExtraction.max_image_size",
       "--SiftExtraction.use_gpu", "--SiftMatching.use_gpu"]
NEW = ["--ImageReader.single_camera", "--FeatureExtraction.max_image_size",
       "--FeatureExtraction.use_gpu", "--FeatureMatching.use_gpu"]

if name == "colmap":
    sub = args[0]
    if "-h" in args:
        print("\n".join(NEW if os.environ["FAKE_STYLE"] == "new" else OLD))
        sys.exit(0)
    known = NEW if os.environ["FAKE_STYLE"] == "new" else OLD
    for a in args:                       # comme le vrai : option inconnue = échec
        if a.startswith("--") and "." in a and a not in known:
            print("unrecognised option", a); sys.exit(1)
    if sub == "feature_extractor":
        Path(val("--database_path")).write_bytes(b"db")
    elif sub == "mapper":
        (Path(val("--output_path")) / "0").mkdir(parents=True)
    elif sub == "model_aligner":
        (Path(val("--output_path")) / "cameras.bin").write_bytes(b"x")
    elif sub == "image_undistorter":
        (Path(val("--output_path")) / "images").mkdir(parents=True)
elif name == "InterfaceCOLMAP":
    Path(val("-o")).write_bytes(b"mvs")
elif name == "DensifyPointCloud":
    Path("scene_dense.mvs").write_bytes(b"mvs")
elif name == "ReconstructMesh":
    Path("scene_dense_mesh.mvs").write_bytes(b"mvs")
    Path("scene_dense_mesh.ply").write_text(
        "ply\nformat ascii 1.0\nelement vertex 4\nproperty float x\nproperty float y\nproperty float z\n"
        "element face 4\nproperty list uchar int vertex_indices\nend_header\n"
        "0 0 0\n1 0 0\n0 1 0\n0 0 1\n3 0 1 2\n3 0 1 3\n3 0 2 3\n3 1 2 3\n")
elif name == "TextureMesh":
    if os.environ.get("FAKE_TEXTURE_FAIL"):
        sys.exit(1)
    assert Path("scene_dense_mesh.mvs").exists(), "maillage absent"
    Path(val("-o")).write_text(
        "v 0 0 0\nv 1 0 0\nv 1 1 0\nv 0 1 0\nv 0 0 1\nv 1 0 1\nv 1 1 1\nv 0 1 1\n"
        "f 1 2 3\nf 1 3 4\nf 5 7 6\nf 5 8 7\nf 1 5 6\nf 1 6 2\nf 2 6 7\nf 2 7 3\n"
        "f 3 7 8\nf 3 8 4\nf 4 8 5\nf 4 5 1\n")
'''


def make_engines(root: Path, tools=("colmap",) + pipeline.MVS_TOOLS) -> None:
    root.mkdir(parents=True, exist_ok=True)
    for t in tools:
        p = root / t
        p.write_text(FAKE)
        p.chmod(p.stat().st_mode | stat.S_IEXEC)


def calls(log: Path) -> list[dict]:
    return [json.loads(l) for l in log.read_text().splitlines()]


def run_scan(style: str, mode: str, with_poses: bool):
    tmp = Path(tempfile.mkdtemp())
    bin_dir = tmp / "bin"
    make_engines(bin_dir)
    log = tmp / "calls.jsonl"
    os.environ["FAKE_LOG"] = str(log)
    os.environ["FAKE_STYLE"] = style
    config.COLMAP_EXE = str(bin_dir / "colmap")
    config.OPENMVS_DIR = str(bin_dir)
    pipeline._help_cache.clear()
    scan_dir = tmp / "scan"
    (scan_dir / "photos").mkdir(parents=True)
    if with_poses:
        lines = [json.dumps({"image": f"p{i}.jpg", "pose": {"t": [i * 0.1, 0.0, 1.0]}}) for i in range(5)]
        (scan_dir / "poses.jsonl").write_text("\n".join(lines) + "\n")
    steps = []
    res = pipeline.run({"quality": "rapide", "mode": mode}, scan_dir, lambda p, m: steps.append(m))
    return res, calls(log), steps, scan_dir


def sequence(cs):
    return [c["args"][0] if c["tool"] == "colmap" else c["tool"]
            for c in cs if "-h" not in c["args"]]


# 1. COLMAP 3.x, objet, avec positions ARCore
res, cs, steps, scan_dir = run_scan("old", "objet", True)
print("3.x objet :", sequence(cs))
assert sequence(cs) == ["feature_extractor", "exhaustive_matcher", "mapper", "model_aligner",
                        "image_undistorter", "InterfaceCOLMAP", "DensifyPointCloud",
                        "ReconstructMesh", "TextureMesh"], sequence(cs)
fe = next(c for c in cs if c["tool"] == "colmap" and c["args"][0] == "feature_extractor" and "-h" not in c["args"])
assert "--SiftExtraction.use_gpu" in fe["args"] and "--FeatureExtraction.use_gpu" not in fe["args"]
assert res["scale_known"] is True and "modele.obj" in res["files"] and "modele.glb" in res["files"], res
assert steps[-1] == "Terminé"

# 2. COLMAP 4.x : mêmes étapes, options renommées
res, cs, steps, _ = run_scan("new", "objet", False)
fe = next(c for c in cs if c["tool"] == "colmap" and c["args"][0] == "feature_extractor" and "-h" not in c["args"])
assert "--FeatureExtraction.use_gpu" in fe["args"] and "--FeatureExtraction.max_image_size" in fe["args"], fe["args"]
assert "--SiftExtraction.use_gpu" not in fe["args"]
assert "model_aligner" not in sequence(cs) and res["scale_known"] is False   # sans positions : pas de recalage
print("4.x objet :", sequence(cs)[:3], "... échelle inconnue")

# 3. Pièce : appariement séquentiel, option de correspondance renommée en 4.x
res, cs, _, _ = run_scan("new", "piece", True)
m = next(c for c in cs if c["tool"] == "colmap" and c["args"][0] == "sequential_matcher" and "-h" not in c["args"])
assert "--FeatureMatching.use_gpu" in m["args"], m["args"]
assert "exhaustive_matcher" not in sequence(cs)
print("4.x pièce : sequential_matcher OK")

# 3b. TextureMesh plante : on garde le maillage sans texture au lieu d'échouer
os.environ["FAKE_TEXTURE_FAIL"] = "1"
res, cs, steps, scan_dir = run_scan("old", "piece", True)
del os.environ["FAKE_TEXTURE_FAIL"]
assert "modele.ply" in res["files"] and "modele.glb" in res["files"] and "modele.obj" not in res["files"], res
assert steps[-1] == "Terminé (sans texture)", steps
assert "TextureMesh a échoué" in (scan_dir / "logs.txt").read_text(encoding="utf-8")
print("texture KO : maillage livré sans texture")

# 4. Outil OpenMVS manquant : échec IMMÉDIAT, avant tout calcul COLMAP
tmp = Path(tempfile.mkdtemp())
bin_dir = tmp / "bin"
make_engines(bin_dir, tools=("colmap", "InterfaceCOLMAP", "DensifyPointCloud", "ReconstructMesh"))  # TextureMesh absent
os.environ["FAKE_LOG"] = str(tmp / "calls.jsonl")
config.COLMAP_EXE = str(bin_dir / "colmap")
config.OPENMVS_DIR = str(bin_dir)
(tmp / "scan").mkdir()
try:
    pipeline.run({"quality": "rapide", "mode": "objet"}, tmp / "scan", lambda p, m: None)
    raise SystemExit("devait échouer")
except pipeline.PipelineError as e:
    assert "TextureMesh introuvable" in str(e) and "introuvable" in str(e)
    print("outil manquant :", e)
assert not (tmp / "calls.jsonl").exists(), "COLMAP ne doit pas démarrer si OpenMVS est incomplet"

# 5. COLMAP absent
config.COLMAP_EXE = str(tmp / "nulle-part" / "colmap")
try:
    pipeline.run({"quality": "rapide", "mode": "objet"}, tmp / "scan", lambda p, m: None)
    raise SystemExit("devait échouer")
except pipeline.PipelineError as e:
    assert "COLMAP introuvable" in str(e)
assert pipeline.engines()["colmap"] is False

# 6. pick_flag : aide illisible -> noms 3.x ; option absente -> None
assert pipeline.pick_flag("/nexiste/pas", "x", "--A", "--B") == "--A"
print("MOTEURS (faux) OK")
