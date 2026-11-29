"""Préparation d'un modèle pour l'impression 3D (Bambu Studio, Cura, PrusaSlicer...).

Étapes : nettoyage, réparation, mise à l'échelle, base à plat, export STL ou 3MF.
Le résultat ne contient que la forme : les couleurs et textures ne sont pas exportées.
"""
from pathlib import Path

import numpy as np
import trimesh

FORMATS = ("stl", "3mf")
AXES = ("longest", "x", "y", "z")
ORIENTS = ("auto", "none")


class PrintError(ValueError):
    pass


def _largest_parts(mesh: trimesh.Trimesh, keep_ratio: float = 0.10) -> tuple[trimesh.Trimesh, int]:
    """Supprime les petits fragments flottants (poussières de reconstruction)."""
    parts = mesh.split(only_watertight=False)
    if len(parts) <= 1:
        return mesh, 0
    biggest = max(len(p.faces) for p in parts)
    kept = [p for p in parts if len(p.faces) >= biggest * keep_ratio]
    return trimesh.util.concatenate(kept), len(parts) - len(kept)


def _repair(mesh: trimesh.Trimesh) -> trimesh.Trimesh:
    """Bouche les trous et rend le maillage étanche. Utilise pymeshfix s'il est installé."""
    try:
        import pymeshfix

        fixer = pymeshfix.MeshFix(np.asarray(mesh.vertices), np.asarray(mesh.faces))
        fixer.repair()
        v, f = fixer.points, fixer.faces
        if len(f) > 0:
            return trimesh.Trimesh(vertices=v, faces=f, process=True)
    except Exception:  # noqa: BLE001 - repli sur la réparation intégrée
        pass
    trimesh.repair.fill_holes(mesh)
    trimesh.repair.fix_winding(mesh)
    trimesh.repair.fix_inversion(mesh)
    trimesh.repair.fix_normals(mesh)
    return mesh


def _put_on_base(mesh: trimesh.Trimesh, scale_known: bool, orient: str, warnings: list) -> None:
    """Redresse le modèle : verticale ARCore (Y haut -> Z haut) ou face la plus stable."""
    if orient == "none":
        return
    if scale_known:
        # Repère ARCore : Y vers le haut. Les slicers veulent Z vers le haut.
        mesh.apply_transform(trimesh.transformations.rotation_matrix(np.pi / 2, [1, 0, 0]))
        return
    try:
        poses, probs = mesh.compute_stable_poses(n_samples=1)
        mesh.apply_transform(poses[int(np.argmax(probs))])
    except Exception:  # noqa: BLE001
        warnings.append("Orientation automatique impossible : vérifie la pose dans le slicer.")


def prepare(source: Path, dest_dir: Path, fmt: str = "stl", target_mm: float | None = None,
            axis: str = "longest", orient: str = "auto", scale_known: bool = False) -> tuple[Path, dict]:
    """Prépare le modèle et renvoie (fichier, rapport)."""
    if fmt not in FORMATS:
        raise PrintError(f"format doit être parmi {FORMATS}")
    if axis not in AXES:
        raise PrintError(f"axe doit être parmi {AXES}")
    if orient not in ORIENTS:
        raise PrintError(f"orientation doit être parmi {ORIENTS}")
    if target_mm is not None and not (1.0 <= target_mm <= 2000.0):
        raise PrintError("la taille doit être comprise entre 1 et 2000 mm")

    mesh = trimesh.load(source, force="mesh", process=False)
    if not isinstance(mesh, trimesh.Trimesh) or len(mesh.faces) == 0:
        raise PrintError("modèle vide ou illisible")

    warnings: list[str] = []
    mesh.merge_vertices()
    mesh.update_faces(mesh.nondegenerate_faces())
    mesh.update_faces(mesh.unique_faces())
    mesh.remove_unreferenced_vertices()

    mesh, removed = _largest_parts(mesh)
    mesh = _repair(mesh)

    _put_on_base(mesh, scale_known, orient, warnings)

    # Mise à l'échelle (le mètre devient 1000 mm quand la taille réelle est connue)
    if target_mm is not None:
        extents = mesh.extents
        ref = float(extents.max() if axis == "longest" else extents["xyz".index(axis)])
        if ref <= 0:
            raise PrintError("modèle sans dimension")
        mesh.apply_scale(target_mm / ref)
    elif scale_known:
        mesh.apply_scale(1000.0)
    else:
        warnings.append("Taille réelle inconnue : indique une dimension pour mettre à l'échelle.")

    # Centré sur le plateau, posé à z = 0
    lo, hi = mesh.bounds
    mesh.apply_translation([-(lo[0] + hi[0]) / 2, -(lo[1] + hi[1]) / 2, -lo[2]])

    if not mesh.is_watertight:
        warnings.append("Maillage non étanche : trous restants, le slicer peut les réparer ou échouer.")

    dest_dir.mkdir(parents=True, exist_ok=True)
    tag = f"{int(target_mm)}mm" if target_mm else "auto"
    out = dest_dir / f"impression_{axis}_{tag}.{fmt}"
    mesh.export(out)

    report = {
        "format": fmt,
        "faces": int(len(mesh.faces)),
        "etanche": bool(mesh.is_watertight),
        "fragments_supprimes": removed,
        "dimensions_mm": [round(float(v), 1) for v in mesh.extents],
        "volume_cm3": round(float(mesh.volume) / 1000.0, 1) if mesh.is_watertight else None,
        "avertissements": warnings,
    }
    return out, report
