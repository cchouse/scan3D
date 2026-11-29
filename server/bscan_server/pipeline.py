"""Reconstruction 3D : COLMAP (poses) puis OpenMVS (nuage dense, maillage, texture).

Tout fonctionne sur processeur. Avec BSCAN_USE_GPU=1 et des moteurs en version CUDA,
la carte NVIDIA est utilisée.

Si l'appli a envoyé les positions ARCore des photos, le modèle COLMAP est recalé dessus :
il obtient alors la taille réelle (en mètres) et la verticale (axe Y vers le haut).
"""
import json
import shutil
import subprocess
from pathlib import Path
from typing import Callable

from . import config

Progress = Callable[[float, str], None]


class PipelineError(RuntimeError):
    pass


def engines() -> dict:
    """État des moteurs de calcul (affiché dans /api/health)."""
    def mvs(name: str) -> bool:
        exe = Path(config.OPENMVS_DIR) / name if config.OPENMVS_DIR else Path(name)
        return bool(shutil.which(str(exe)) or shutil.which(str(exe) + ".exe"))

    return {
        "colmap": bool(shutil.which(config.COLMAP_EXE)),
        "openmvs": mvs("DensifyPointCloud") and mvs("ReconstructMesh") and mvs("TextureMesh"),
        "gpu": config.USE_GPU,
    }


def _run(cmd: list, cwd: Path, log: Path) -> None:
    with open(log, "a", encoding="utf-8") as f:
        f.write("\n$ " + " ".join(map(str, cmd)) + "\n")
        f.flush()
        proc = subprocess.run([str(c) for c in cmd], cwd=cwd, stdout=f, stderr=subprocess.STDOUT)
    if proc.returncode != 0:
        raise PipelineError(f"Échec de {Path(str(cmd[0])).name} (voir logs.txt du scan)")


def _mvs(name: str) -> str:
    exe = Path(config.OPENMVS_DIR) / name if config.OPENMVS_DIR else Path(name)
    found = shutil.which(str(exe)) or shutil.which(str(exe) + ".exe")
    if not found:
        raise PipelineError(f"{name} introuvable : installe OpenMVS (voir README)")
    return found


def read_poses(scan_dir: Path) -> dict[str, list[float]]:
    """Positions ARCore envoyées par l'appli : {nom_image: [x, y, z]} en mètres."""
    path = scan_dir / "poses.jsonl"
    poses: dict[str, list[float]] = {}
    if not path.exists():
        return poses
    for line in path.read_text(encoding="utf-8").splitlines():
        try:
            item = json.loads(line)
            t = item["pose"]["t"]
            if len(t) == 3 and all(isinstance(v, (int, float)) for v in t):
                poses[item["image"]] = [float(v) for v in t]
        except (ValueError, KeyError, TypeError):
            continue
    return poses


def write_reference_file(poses: dict[str, list[float]], path: Path) -> int:
    """Fichier « nom x y z » lu par COLMAP model_aligner. Renvoie le nombre de lignes."""
    lines = [f"{name} {x} {y} {z}" for name, (x, y, z) in sorted(poses.items())]
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return len(lines)


def run(scan: dict, scan_dir: Path, progress: Progress) -> dict:
    """Lance la reconstruction. Renvoie {"files": [...], "scale_known": bool}."""
    out = scan_dir / "result"
    out.mkdir(exist_ok=True)
    poses = read_poses(scan_dir)

    if config.DRY_RUN:
        return _dry_run(out, progress, len(poses) >= 3)

    colmap = shutil.which(config.COLMAP_EXE)
    if not colmap:
        raise PipelineError("COLMAP introuvable : installe-le ou renseigne BSCAN_COLMAP")

    gpu = "1" if config.USE_GPU else "0"
    q = config.QUALITY[scan["quality"]]
    images = scan_dir / "photos"
    work = scan_dir / "work"
    work.mkdir(exist_ok=True)
    log = scan_dir / "logs.txt"
    db = work / "colmap.db"
    sparse = work / "sparse"
    sparse.mkdir(exist_ok=True)

    progress(0.05, "Extraction des points de repère")
    _run([colmap, "feature_extractor", "--database_path", db, "--image_path", images,
          "--ImageReader.single_camera", "1",
          "--SiftExtraction.max_image_size", q["max_image_size"],
          "--SiftExtraction.use_gpu", gpu], work, log)

    progress(0.20, "Mise en correspondance des photos")
    # Pièce : photos prises en séquence -> appariement par voisinage (bien plus rapide)
    matcher = "sequential_matcher" if scan["mode"] == "piece" else "exhaustive_matcher"
    _run([colmap, matcher, "--database_path", db, "--SiftMatching.use_gpu", gpu], work, log)

    progress(0.40, "Calcul des positions de caméra")
    _run([colmap, "mapper", "--database_path", db, "--image_path", images,
          "--output_path", sparse], work, log)
    model = sparse / "0"
    if not model.exists():
        raise PipelineError("Reconstruction impossible : pas assez de recoupement entre les photos")

    scale_known = False
    if len(poses) >= 3:
        progress(0.50, "Mise à l'échelle réelle (ARCore)")
        ref = work / "ref_positions.txt"
        write_reference_file(poses, ref)
        aligned = sparse / "aligned"
        aligned.mkdir(exist_ok=True)
        try:
            _run([colmap, "model_aligner", "--input_path", model, "--output_path", aligned,
                  "--ref_images_path", ref, "--ref_is_gps", "0", "--alignment_type", "custom",
                  "--min_common_images", "3"], work, log)
            model, scale_known = aligned, True
        except PipelineError:
            # Pas bloquant : le modèle reste valide, simplement sans taille réelle
            with open(log, "a", encoding="utf-8") as f:
                f.write("\n[B-Scan] Recalage ARCore impossible : échelle inconnue.\n")

    progress(0.55, "Préparation OpenMVS")
    _run([colmap, "image_undistorter", "--image_path", images, "--input_path", model,
          "--output_path", work / "dense", "--output_type", "COLMAP"], work, log)
    scene = work / "scene.mvs"
    _run([_mvs("InterfaceCOLMAP"), "-i", work / "dense", "-o", scene,
          "--image-folder", work / "dense" / "images"], work, log)

    progress(0.62, "Nuage de points dense")
    _run([_mvs("DensifyPointCloud"), scene, "--resolution-level", q["resolution_level"]],
         work, log)

    progress(0.80, "Création du maillage")
    _run([_mvs("ReconstructMesh"), work / "scene_dense.mvs"], work, log)

    progress(0.90, "Application des textures")
    _run([_mvs("TextureMesh"), work / "scene_dense_mesh.mvs",
          "--export-type", "obj", "-o", out / "modele.obj"], work, log)

    files = _export_glb(out)
    progress(1.0, "Terminé")
    return {"files": files, "scale_known": scale_known}


def _export_glb(out: Path) -> list[str]:
    try:
        import trimesh

        scene = trimesh.load(out / "modele.obj", force="scene")
        scene.export(out / "modele.glb")
    except Exception:  # le GLB est un confort : l'OBJ reste disponible
        pass
    return sorted(p.name for p in out.iterdir() if p.is_file())


def _dry_run(out: Path, progress: Progress, scale_known: bool) -> dict:
    import time

    import trimesh

    for i, label in enumerate(["Extraction", "Correspondance", "Positions", "Maillage"]):
        progress(0.1 + i * 0.2, f"[test] {label}")
        time.sleep(0.2)
    box = trimesh.creation.box(extents=(0.1, 0.1, 0.1))  # 10 cm
    box.export(out / "modele.obj")
    box.export(out / "modele.glb")
    box.export(out / "modele.ply")
    progress(1.0, "Terminé (cube de test)")
    return {"files": ["modele.glb", "modele.obj", "modele.ply"], "scale_known": scale_known}
