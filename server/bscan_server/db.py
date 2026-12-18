"""Base SQLite : un enregistrement par scan."""
import json
import sqlite3
import threading
import time
import uuid

from . import config

_lock = threading.Lock()


def _conn() -> sqlite3.Connection:
    config.ensure_dirs()
    c = sqlite3.connect(config.DB_PATH, check_same_thread=False)
    c.row_factory = sqlite3.Row
    return c


def init() -> None:
    with _lock, _conn() as c:
        c.execute(
            """CREATE TABLE IF NOT EXISTS scans (
                id TEXT PRIMARY KEY, name TEXT, mode TEXT, quality TEXT,
                status TEXT, progress REAL DEFAULT 0, message TEXT DEFAULT '',
                photos INTEGER DEFAULT 0, created REAL, finished REAL, result TEXT DEFAULT '[]'
            )"""
        )
        # Colonnes ajoutées après la version 0.1.0 (migration sans perte)
        existing = {r["name"] for r in c.execute("PRAGMA table_info(scans)")}
        if "schedule" not in existing:
            c.execute("ALTER TABLE scans ADD COLUMN schedule TEXT DEFAULT 'maintenant'")
        if "scale_known" not in existing:
            c.execute("ALTER TABLE scans ADD COLUMN scale_known INTEGER DEFAULT 0")
        # Un redémarrage interrompt les calculs en cours : on les remet en file
        c.execute("UPDATE scans SET status='en_attente' WHERE status='calcul'")
        # Erreur « COLMAP/OpenMVS introuvable » : problème d'installation, pas du scan.
        # Après correction et redémarrage du serveur, on réessaie tout seul.
        c.execute("UPDATE scans SET status='en_attente', progress=0, message='Nouvel essai' "
                  "WHERE status='erreur' AND message LIKE '%introuvable%'")


def create(name: str, mode: str, quality: str, schedule: str = "maintenant") -> dict:
    sid = uuid.uuid4().hex[:12]
    with _lock, _conn() as c:
        c.execute(
            "INSERT INTO scans (id,name,mode,quality,status,created,schedule) VALUES (?,?,?,?,?,?,?)",
            (sid, name, mode, quality, "envoi", time.time(), schedule),
        )
    return get(sid)


def get(sid: str) -> dict | None:
    with _lock, _conn() as c:
        row = c.execute("SELECT * FROM scans WHERE id=?", (sid,)).fetchone()
    return _to_dict(row)


def list_all() -> list[dict]:
    with _lock, _conn() as c:
        rows = c.execute("SELECT * FROM scans ORDER BY created DESC").fetchall()
    return [_to_dict(r) for r in rows]


def update(sid: str, **fields) -> None:
    if "result" in fields:
        fields["result"] = json.dumps(fields["result"])
    cols = ", ".join(f"{k}=?" for k in fields)
    with _lock, _conn() as c:
        c.execute(f"UPDATE scans SET {cols} WHERE id=?", (*fields.values(), sid))


def retry(sid: str) -> None:
    """Remet un scan en erreur dans la file d'attente (les photos sont déjà sur le serveur)."""
    with _lock, _conn() as c:
        c.execute("UPDATE scans SET status='en_attente', progress=0, message='Nouvel essai' "
                  "WHERE id=? AND status='erreur'", (sid,))


def delete(sid: str) -> None:
    with _lock, _conn() as c:
        c.execute("DELETE FROM scans WHERE id=?", (sid,))


def next_waiting(night_ok: bool) -> dict | None:
    """Prochain scan à calculer. Les scans « de nuit » attendent la plage horaire."""
    with _lock, _conn() as c:
        if night_ok:
            q = "SELECT * FROM scans WHERE status='en_attente' ORDER BY created LIMIT 1"
        else:
            q = ("SELECT * FROM scans WHERE status='en_attente' AND schedule='maintenant' "
                 "ORDER BY created LIMIT 1")
        row = c.execute(q).fetchone()
    return _to_dict(row)


def _to_dict(row) -> dict | None:
    if row is None:
        return None
    d = dict(row)
    d["result"] = json.loads(d.get("result") or "[]")
    d["scale_known"] = bool(d.get("scale_known"))
    return d
