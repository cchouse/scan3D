"""Lance le serveur B-Scan et affiche le jeton à saisir dans l'appli."""
import uvicorn

from bscan_server import config, pipeline


def main() -> None:
    token = config.get_token()
    scheme = "https" if config.TLS_CERT else "http"
    print("=" * 60)
    print(" B-Scan serveur")
    print(f" Adresse locale : {scheme}://<ip-du-pc>:{config.PORT}")
    print(f" Jeton d'accès  : {token}")
    print(" (à saisir dans l'appli Android, avec l'adresse)")
    eng = pipeline.engines()
    if config.DRY_RUN:
        print(" Moteurs        : MODE TEST (cube à la place du calcul)")
    else:
        print(f" COLMAP         : {'trouvé' if eng['colmap'] else 'INTROUVABLE -> lance installer.bat'}")
        print(f" OpenMVS        : {'trouvé' if eng['openmvs'] else 'INTROUVABLE -> lance installer.bat'}")
    print("=" * 60)
    kwargs = {}
    if config.TLS_CERT and config.TLS_KEY:
        kwargs = {"ssl_certfile": config.TLS_CERT, "ssl_keyfile": config.TLS_KEY}
    uvicorn.run("bscan_server.main:app", host=config.HOST, port=config.PORT, **kwargs)


if __name__ == "__main__":
    main()
