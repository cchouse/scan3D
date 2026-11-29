# Installateur B-Scan (Windows). Lancer par installer.bat (clic droit > Exécuter).
# Installe uv + Python, les dépendances, COLMAP et OpenMVS, puis crée les raccourcis.
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $root
$tools = Join-Path $root "tools"
New-Item -ItemType Directory -Force -Path $tools | Out-Null

Write-Host "== 1/4 Python (via uv) =="
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
    powershell -ExecutionPolicy ByPass -c "irm https://astral.sh/uv/install.ps1 | iex"
    $env:Path = "$env:USERPROFILE\.local\bin;$env:Path"
}
uv venv --python 3.12 .venv
uv pip install --python .venv\Scripts\python.exe -r requirements.txt
# Réparation de maillage plus poussée pour l'impression 3D (facultatif : B-Scan fonctionne sans)
uv pip install --python .venv\Scripts\python.exe pymeshfix
if ($LASTEXITCODE -ne 0) { Write-Host "  pymeshfix non installé (facultatif, réparation de base utilisée)." }

Write-Host "== 2/4 COLMAP (version processeur) =="
# La version sans CUDA suffit ici. Télécharge-la depuis la page officielle des versions :
#   https://github.com/colmap/colmap/releases  (fichier colmap-x64-windows-nocuda.zip)
# puis dézippe-la dans le dossier tools\colmap
if (-not (Test-Path "$tools\colmap\COLMAP.bat") -and -not (Test-Path "$tools\colmap\bin\colmap.exe")) {
    Write-Host "  -> À faire à la main : dézipper COLMAP dans $tools\colmap"
}

Write-Host "== 3/4 OpenMVS =="
# Versions précompilées : https://github.com/cdcseacave/openMVS/releases
# Dézipper dans tools\openmvs (doit contenir InterfaceCOLMAP.exe, DensifyPointCloud.exe...)
if (-not (Test-Path "$tools\openmvs\DensifyPointCloud.exe")) {
    Write-Host "  -> À faire à la main : dézipper OpenMVS dans $tools\openmvs"
}

Write-Host "== 4/4 Lanceur =="
$launcher = @"
@echo off
cd /d "$root"
set BSCAN_COLMAP=$tools\colmap\bin\colmap.exe
set BSCAN_OPENMVS_DIR=$tools\openmvs
.venv\Scripts\python.exe run_server.py
pause
"@
Set-Content -Path "$root\Lancer-BScan.bat" -Value $launcher -Encoding ASCII

# Autoriser le port sur le réseau local uniquement (l'accès Internet passe par la box, voir README)
try {
    New-NetFirewallRule -DisplayName "B-Scan" -Direction Inbound -Protocol TCP -LocalPort 8480 `
        -Action Allow -Profile Private | Out-Null
    Write-Host "Pare-feu : port 8480 ouvert pour le réseau privé."
} catch {
    Write-Host "Pare-feu non modifié (lance l'installateur en administrateur pour l'ouvrir)."
}
Write-Host "`nTerminé. Double-clique sur Lancer-BScan.bat."
