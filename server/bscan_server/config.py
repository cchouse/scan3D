"""Configuration de B-Scan : dossiers, jeton d'accès, réglages de qualité."""
import os
import secrets
from datetime import datetime
from pathlib import Path

DATA_DIR = Path(os.environ.get("BSCAN_DATA", Path(__file__).resolve().parent.parent / "data"))
SCANS_DIR = DATA_DIR / "scans"
DB_PATH = DATA_DIR / "bscan.db"
TOKEN_FILE = DATA_DIR / "token.txt"
WEB_DIR = Path(__file__).resolve().parent / "web"

HOST = os.environ.get("BSCAN_HOST", "0.0.0.0")
PORT = int(os.environ.get("BSCAN_PORT", "8480"))
# Pour l'accès depuis Internet : indiquer un certificat HTTPS (ou passer par un reverse proxy)
TLS_CERT = os.environ.get("BSCAN_TLS_CERT")
TLS_KEY = os.environ.get("BSCAN_TLS_KEY")

# Chemins des moteurs (sinon recherchés dans le PATH)
COLMAP_EXE = os.environ.get("BSCAN_COLMAP", "colmap")
OPENMVS_DIR = os.environ.get("BSCAN_OPENMVS_DIR", "")
# Pour tester sans moteurs installés : produit un cube à la place du vrai calcul
DRY_RUN = os.environ.get("BSCAN_DRY_RUN") == "1"
# Carte NVIDIA : mettre BSCAN_USE_GPU=1 (nécessite COLMAP et OpenMVS en version CUDA)
USE_GPU = os.environ.get("BSCAN_USE_GPU") == "1"
# Plage horaire des calculs « de nuit », ex. "22-7" (de 22 h à 7 h)
NIGHT = os.environ.get("BSCAN_NIGHT", "22-7")

# Qualité : taille max des images et niveau de résolution OpenMVS
QUALITY = {
    "rapide": {"max_image_size": 1000, "resolution_level": 2},
    "normale": {"max_image_size": 1600, "resolution_level": 1},
    "haute": {"max_image_size": 3200, "resolution_level": 0},
}
MODES = ("objet", "piece")
SCHEDULES = ("maintenant", "nuit")
MIN_PHOTOS = 8


def is_night(now: datetime | None = None) -> bool:
    """Vrai si l'heure courante est dans la plage de nuit."""
    now = now or datetime.now()
    try:
        start, end = (int(x) for x in NIGHT.split("-"))
    except ValueError:
        start, end = 22, 7
    h = now.hour
    return (start <= h < end) if start < end else (h >= start or h < end)


def ensure_dirs() -> None:
    SCANS_DIR.mkdir(parents=True, exist_ok=True)


def get_token() -> str:
    """Jeton d'accès unique, créé au premier lancement. À saisir dans l'appli Android."""
    ensure_dirs()
    if not TOKEN_FILE.exists():
        TOKEN_FILE.write_text(secrets.token_urlsafe(24), encoding="utf-8")
    return TOKEN_FILE.read_text(encoding="utf-8").strip()
