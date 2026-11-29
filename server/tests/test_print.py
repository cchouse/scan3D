import sys, tempfile
from pathlib import Path
from pathlib import Path; sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import numpy as np, trimesh
from bscan_server import printing

tmp = Path(tempfile.mkdtemp())
# Sphère de 10 cm de diamètre avec un trou, un fragment flottant, orientée de travers
s = trimesh.creation.icosphere(subdivisions=3, radius=0.05)
s.update_faces(np.arange(len(s.faces)) != 0)           # un trou
dust = trimesh.creation.icosphere(subdivisions=1, radius=0.002); dust.apply_translation([0.3, 0, 0])
m = trimesh.util.concatenate([s, dust])
m.apply_transform(trimesh.transformations.rotation_matrix(0.7, [1, 1, 0]))
m.export(tmp / "modele.obj")
print("étanche avant:", s.is_watertight)

for fmt in ("stl", "3mf"):
    out, rep = printing.prepare(tmp / "modele.obj", tmp / "p", fmt=fmt, target_mm=60)
    print(fmt, out.name, out.stat().st_size, rep)
    assert rep["etanche"], rep
    assert rep["fragments_supprimes"] == 1
    assert max(rep["dimensions_mm"]) == 60.0, rep
    back = trimesh.load(out, force="mesh")
    assert abs(back.bounds[0][2]) < 1e-6 and back.is_watertight

# échelle connue : 10 cm -> 100 mm, sans taille cible
out, rep = printing.prepare(tmp / "modele.obj", tmp / "p2", fmt="stl", scale_known=True)
print(rep["dimensions_mm"], rep["avertissements"])
# échelle inconnue sans cible -> avertissement
out, rep = printing.prepare(tmp / "modele.obj", tmp / "p3", fmt="stl")
assert any("inconnue" in w for w in rep["avertissements"])
for bad in (dict(fmt="obj"), dict(target_mm=5000), dict(axis="w")):
    try: printing.prepare(tmp / "modele.obj", tmp / "p4", **bad); raise SystemExit("devrait échouer")
    except printing.PrintError as e: print("refusé:", e)
print("EXPORT OK")
