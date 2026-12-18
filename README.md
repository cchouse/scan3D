# B-Scan 0.2.1

Scan 3D par photos : l'appli Android capture, le PC calcule. Deux modes dès le départ : **objet** et **pièce**.

```
bscan/
├── server/     Serveur Python (FastAPI), visualiseur 3D web, export impression, installateur Windows
└── android/    Appli Android (Kotlin, Compose, ARCore, CameraX)
```

## Ce que fait B-Scan

- **Capture guidée** (Android) : ARCore enregistre la position de chaque photo ; un anneau (objet) ou une carte
  des directions et du trajet (pièce) montre ce qui est couvert. Les photos floues sont écartées.
- **Reconstruction** (PC) : COLMAP puis OpenMVS, sur processeur. Le modèle est recalé sur les positions ARCore :
  il obtient sa **taille réelle** (mètres) et sa verticale.
- **File d'attente** : les scans se calculent un par un ; l'option **calcul de nuit** les retient jusqu'à la plage
  horaire (22 h à 7 h par défaut).
- **Visualiseur 3D** : rotation, zoom, mesure de distances, mode filaire, étalonnage de la taille. Disponible dans
  l'appli et dans un navigateur (`http://adresse:8480/`).
- **Export impression 3D** : STL ou 3MF réparé (trous bouchés, fragments supprimés), à l'échelle voulue, posé à
  plat. Se partage depuis l'appli vers Bambu Studio, Cura, PrusaSlicer.

## Serveur (PC)

**Installation (première fois)**

1. Dézipper le serveur dans un dossier **simple, sans espaces ni accents** (ex. `C:\BScan\server`).
2. Double-cliquer sur `installer\installer.bat`. Il installe Python, les dépendances, **COLMAP 3.12.6** et
   **OpenMVS** (téléchargés depuis leurs publications officielles, environ 300 Mo, quelques minutes), puis crée
   `Lancer-BScan.bat`. Sur un PC neuf, il installe aussi le « Visual C++ Redistributable » de Microsoft, dont COLMAP
   a besoin sans le fournir : Windows demande alors une autorisation, il faut l'accepter (sans lui,
   COLMAP « ne démarre pas »). Si quelque chose n'a pas pu être installé, il l'écrit en rouge avec la marche à suivre.
3. Double-cliquer sur `Lancer-BScan.bat` : la fenêtre affiche l'adresse, le **jeton**, et si COLMAP et OpenMVS
   sont bien **trouvés**. Pour arrêter le serveur : Ctrl+C dans cette fenêtre ou la fermer.

**Mise à jour** : télécharger `B-Scan-serveur.zip` (GitHub > Releases > « Serveur B-Scan (dernière version) »),
le dézipper **par-dessus** le dossier du serveur (le dossier `data`, avec les scans et le jeton, n'est pas touché),
relancer `installer.bat`, puis `Lancer-BScan.bat`.

**Scan en erreur** : si le message est « COLMAP introuvable » ou « OpenMVS introuvable », installer les moteurs
puis redémarrer le serveur : le scan est repris tout seul. Pour une autre erreur, le bouton **Relancer** de
l'appli (ou `POST /api/scans/{id}/retry`) relance le calcul sans renvoyer les photos. Le détail du calcul est dans
`data/scans/<id>/logs.txt`.

**« Windows BLOQUE COLMAP » (code 0xC0E90002)** : Smart App Control (Windows 11) refuse les programmes non signés,
et COLMAP comme OpenMVS ne le sont pas. Réglage : Sécurité Windows > Contrôle des applications et du navigateur >
Paramètres de Smart App Control. Le désactiver baisse la protection de tout le PC (Microsoft ne propose pas
d'exception par programme) ; les mises à jour récentes de Windows 11 permettent de le réactiver ensuite.

`http://adresse:8480/api/health` indique aussi si COLMAP et OpenMVS sont trouvés.
Test sans moteurs installés : `BSCAN_DRY_RUN=1` produit un cube à la place du calcul.

**Versions de COLMAP** : COLMAP 4.x a renommé des options (`SiftExtraction.*` devient `FeatureExtraction.*`).
Le serveur lit l'aide du programme installé et emploie les noms qu'il connaît, mais seule la 3.12.6 est celle
que l'installateur fournit.

### Accès depuis l'extérieur

Le serveur écoute sur le port 8480 et exige le jeton à chaque requête de données. Pour y accéder hors de la maison :
- rediriger le port 8480 sur la box vers le PC, **et** activer HTTPS (`BSCAN_TLS_CERT` / `BSCAN_TLS_KEY`),
  ou placer un reverse proxy HTTPS devant (même principe que B-Drive) ;
- ne jamais exposer le port en HTTP simple sur Internet : le jeton circulerait en clair.

### Réglages (variables d'environnement)

| Variable | Rôle |
| --- | --- |
| `BSCAN_PORT` | Port (8480 par défaut) |
| `BSCAN_DATA` | Dossier des scans et de la base |
| `BSCAN_COLMAP`, `BSCAN_OPENMVS_DIR` | Chemins des moteurs |
| `BSCAN_NIGHT` | Plage du calcul de nuit, ex. `22-7` |
| `BSCAN_USE_GPU=1` | Utilise une carte NVIDIA (COLMAP et OpenMVS en version CUDA requis) |
| `BSCAN_TLS_CERT`, `BSCAN_TLS_KEY` | HTTPS direct |
| `BSCAN_DRY_RUN=1` | Mode test |

## Appli Android

**Pas besoin d'Android Studio** : GitHub compile l'APK à chaque envoi de code dans `android/`
(onglet *Actions* du dépôt, workflow « Construire l'appli Android »).

1. Sur le téléphone, ouvrir le dépôt sur GitHub > **Releases** > publication **B-Scan (dernière version)**.
2. Télécharger `B-Scan.apk` et l'installer (autoriser les sources inconnues pour le navigateur si demandé).
3. Au premier lancement : saisir l'adresse du serveur et le jeton.

L'APK est signé avec une clé de debug fixe rangée dans le dépôt privé (`android/debug.keystore`) : une nouvelle
version s'installe par-dessus l'ancienne. Usage personnel uniquement : ne pas distribuer cet APK.

- **ARCore** (« Services Google Play pour la RA ») est proposé à l'installation s'il manque. Sans ARCore ou sur un
  téléphone non compatible, l'appli bascule sur CameraX : les photos partent sans positions, donc sans taille
  réelle ni carte de couverture.
- Le visualiseur utilise une WebView : il faut une version récente d'Android System WebView (mise à jour par le Play Store).

## Impression 3D : à savoir

- Une taille réelle exige les positions ARCore. Sinon, indique la dimension voulue à l'export.
- Le STL/3MF ne contient que la forme : **couleurs et textures ne sont pas exportées**.
- Les trous importants du maillage ne sont pas tous réparables : le rapport d'export indique si le modèle est étanche.
- Une pièce entière ne s'imprime pas telle quelle ; l'export sert surtout aux objets (ou à une maquette réduite).

## Licences des composants

| Composant | Licence | Remarque |
| --- | --- | --- |
| three.js (visualiseur, inclus dans `web/vendor`) | MIT | Texte de licence conservé |
| COLMAP | BSD-3 | Non redistribué : à dézipper par l'utilisateur |
| OpenMVS | AGPL-3.0 | Non redistribué ; à examiner avant toute distribution ou vente [à vérifier] |
| trimesh, numpy, scipy, FastAPI | MIT / BSD | |
| pymeshfix (facultatif) | GPL [à vérifier] | Basé sur MeshFix, usage non commercial [à vérifier avant vente] |
| ARCore | Conditions Google | Service Google Play requis sur le téléphone |

## Pas encore fait

- Calcul sur un GPU loué en ligne : le serveur gère un GPU local (`BSCAN_USE_GPU`), pas encore un GPU distant.
- Export 3MF en couleurs (impression multicolore).
- Découpe d'une pièce pour en imprimer une maquette.
