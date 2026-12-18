# Installateur B-Scan (Windows). Lancer par installer.bat.
# Installe Python (uv), les dépendances, COLMAP et OpenMVS, puis crée Lancer-BScan.bat.
# Peut être relancé sans risque : ce qui est déjà installé est conservé.
$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"   # les téléchargements sont bien plus rapides ainsi
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch { }

$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $root
$tools = Join-Path $root "tools"
New-Item -ItemType Directory -Force -Path $tools | Out-Null
$problems = @()
$headers = @{ "User-Agent" = "B-Scan-installer" }

if (($root -match '[^\x00-\x7F]') -or ($root -match ' ')) {
    Write-Host "ATTENTION : le dossier '$root' contient des espaces ou des accents." -ForegroundColor Yellow
    Write-Host "  COLMAP et OpenMVS s'en accommodent mal. Mieux vaut un dossier simple, ex. C:\BScan\server" -ForegroundColor Yellow
}

function Find-Exe([string]$dir, [string]$name) {
    if (-not (Test-Path $dir)) { return $null }
    return Get-ChildItem -Path $dir -Recurse -Filter $name -File -ErrorAction SilentlyContinue | Select-Object -First 1
}

function Get-File([string]$url, [string]$dest) {
    Write-Host "  Téléchargement : $url"
    Invoke-WebRequest -Uri $url -OutFile $dest -UseBasicParsing -Headers $headers
}

# Lance un programme et dit s'il démarre. Crashed = DLL manquante (0xC0000135) ou fichier invalide (0xC000007B).
function Test-Starts([string]$exe, [string[]]$exeArgs, [string]$expect) {
    $saved = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $text = ""
    $code = 0
    try {
        $text = (& $exe @exeArgs 2>&1 | Out-String)
        $code = $LASTEXITCODE
    } catch {
        $text = $_.Exception.Message
        $code = -1
    }
    $ErrorActionPreference = $saved
    $text = $text.Trim()
    if ($text.Length -gt 300) { $text = $text.Substring(0, 300) }
    $crashed = ($code -eq -1073741515) -or ($code -eq -1073741701)
    # 0xC0E90002 : Windows refuse de lancer le programme (Smart App Control / règle de sécurité)
    $blocked = ($code -eq -1058471934)
    $ok = (-not $crashed) -and (-not $blocked) -and ($text.Length -gt 0) -and ((-not $expect) -or ($text -match $expect))
    return @{ Ok = $ok; Crashed = $crashed; Blocked = $blocked; Code = $code; Text = $text }
}

Write-Host "== 1/4 Python (via uv) =="
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
    powershell -ExecutionPolicy ByPass -c "irm https://astral.sh/uv/install.ps1 | iex"
    $env:Path = "$env:USERPROFILE\.local\bin;$env:Path"
}
uv venv --python 3.12 .venv
uv pip install --python .venv\Scripts\python.exe -r requirements.txt
# py7zr : décompresse les archives .7z (utilisées par OpenMVS)
uv pip install --python .venv\Scripts\python.exe py7zr
# Réparation de maillage plus poussée pour l'impression 3D (facultatif : B-Scan fonctionne sans)
uv pip install --python .venv\Scripts\python.exe pymeshfix
if ($LASTEXITCODE -ne 0) { Write-Host "  pymeshfix non installé (facultatif, réparation de base utilisée)." }

Write-Host "== Prérequis Windows : bibliothèques Visual C++ =="
# COLMAP en a besoin et ne les fournit pas : sur un PC neuf il refuse de démarrer sans elles.
$sys32 = Join-Path $env:SystemRoot "System32"
$vcFiles = @("msvcp140.dll", "vcruntime140.dll", "vcruntime140_1.dll", "vcomp140.dll")
$vcMissing = @($vcFiles | Where-Object { -not (Test-Path (Join-Path $sys32 $_)) })
if ($vcMissing.Count -gt 0) {
    $vcList = $vcMissing -join ", "
    Write-Host "  Manque : $vcList. Installation du Visual C++ Redistributable (Microsoft)..."
    try {
        $vc = Join-Path $tools "vc_redist.x64.exe"
        Get-File "https://aka.ms/vs/17/release/vc_redist.x64.exe" $vc
        Write-Host "  Windows peut demander une autorisation : accepte."
        $proc = Start-Process -FilePath $vc -ArgumentList "/install", "/quiet", "/norestart" -Verb RunAs -Wait -PassThru
        Remove-Item $vc -Force -ErrorAction SilentlyContinue
        if ($proc.ExitCode -eq 3010) {
            $problems += "Visual C++ installé : REDÉMARRE le PC, puis relance installer.bat."
        } elseif (($proc.ExitCode -ne 0) -and ($proc.ExitCode -ne 1638)) {
            $problems += "L'installation de Visual C++ a échoué (code $($proc.ExitCode)). Installe-le à la main : https://aka.ms/vs/17/release/vc_redist.x64.exe"
        }
    } catch {
        $problems += "Visual C++ non installé ($($_.Exception.Message)). Installe-le à la main : https://aka.ms/vs/17/release/vc_redist.x64.exe puis relance installer.bat"
    }
} else {
    Write-Host "  Déjà présentes."
}
$vcOk = (@($vcFiles | Where-Object { -not (Test-Path (Join-Path $sys32 $_)) })).Count -eq 0

Write-Host "== 2/4 COLMAP (version processeur) =="
# Version figée : les options de COLMAP changent d'une version à l'autre (testé avec la 3.12.6).
$colmapVersion = "3.12.6"
$colmapDir = Join-Path $tools "colmap"
$colmapExe = Find-Exe $colmapDir "colmap.exe"
if (-not $colmapExe) {
    try {
        $zip = Join-Path $tools "colmap.zip"
        Get-File "https://github.com/colmap/colmap/releases/download/$colmapVersion/colmap-x64-windows-nocuda.zip" $zip
        Write-Host "  Décompression (quelques minutes)..."
        Expand-Archive -Path $zip -DestinationPath $colmapDir -Force
        Remove-Item $zip -Force
        $colmapExe = Find-Exe $colmapDir "colmap.exe"
    } catch {
        Write-Host "  Échec : $($_.Exception.Message)" -ForegroundColor Red
    }
}
if ($colmapExe) {
    Write-Host "  COLMAP : $($colmapExe.FullName)"
    # Vérifie que le programme démarre (bibliothèques trouvées)
    $env:Path = "$($colmapExe.DirectoryName);$colmapDir\lib;$env:Path"
    if ($vcOk) {
        $t = Test-Starts $colmapExe.FullName @("help") "COLMAP"
        if ($t.Ok) { Write-Host "  COLMAP démarre correctement." }
        elseif ($t.Blocked) { $problems += "Windows BLOQUE COLMAP (code 0xC0E90002) : c'est Smart App Control, qui refuse les programmes non signés. Windows Sécurité > Contrôle des applications et du navigateur > Paramètres de Smart App Control > Désactivé, puis relance installer.bat." }
        else { $problems += "COLMAP est installé mais ne démarre pas (code $($t.Code)). Message : $($t.Text)" }
    } else {
        Write-Host "  (démarrage de COLMAP non vérifié : Visual C++ manque encore)"
    }
} else {
    $problems += "COLMAP non installé : télécharge colmap-x64-windows-nocuda.zip (version $colmapVersion) sur github.com/colmap/colmap/releases et dézippe-le dans $colmapDir"
}

Write-Host "== 3/4 OpenMVS (version processeur) =="
$mvsDir = Join-Path $tools "openmvs"
$mvsNames = @("InterfaceCOLMAP", "DensifyPointCloud", "ReconstructMesh", "TextureMesh")
$mvsExe = Find-Exe $mvsDir "DensifyPointCloud.exe"
if (-not $mvsExe) {
    try {
        # Les binaires Windows sont attachés aux publications officielles : on cherche la plus récente qui en a un
        $releases = Invoke-RestMethod -Uri "https://api.github.com/repos/cdcseacave/openMVS/releases?per_page=10" -Headers $headers
        $asset = $null
        foreach ($r in $releases) {
            $asset = $r.assets | Where-Object { ($_.name -match "win") -and ($_.name -notmatch "cuda|darwin|mac") -and ($_.name -match "\.(zip|7z)$") } | Select-Object -First 1
            if ($asset) { Write-Host "  OpenMVS $($r.tag_name) : $($asset.name)"; break }
        }
        if (-not $asset) { throw "aucun fichier Windows sans CUDA dans les 10 dernières publications" }
        $archive = Join-Path $tools $asset.name
        Get-File $asset.browser_download_url $archive
        New-Item -ItemType Directory -Force -Path $mvsDir | Out-Null
        Write-Host "  Décompression..."
        if ($archive -match "\.7z$") {
            & (Join-Path $root ".venv\Scripts\python.exe") -c "import py7zr,sys; py7zr.SevenZipFile(sys.argv[1]).extractall(sys.argv[2])" $archive $mvsDir
            if ($LASTEXITCODE -ne 0) { throw "décompression du .7z impossible" }
        } else {
            Expand-Archive -Path $archive -DestinationPath $mvsDir -Force
        }
        Remove-Item $archive -Force
        $mvsExe = Find-Exe $mvsDir "DensifyPointCloud.exe"
    } catch {
        Write-Host "  Échec : $($_.Exception.Message)" -ForegroundColor Red
    }
}
if ($mvsExe) {
    Write-Host "  OpenMVS : $($mvsExe.DirectoryName)"
    foreach ($n in $mvsNames) {
        if (-not (Test-Path (Join-Path $mvsExe.DirectoryName "$n.exe"))) { $problems += "OpenMVS incomplet : $n.exe manque dans $($mvsExe.DirectoryName)" }
    }
    if ($vcOk) {
        $t = Test-Starts (Join-Path $mvsExe.DirectoryName "DensifyPointCloud.exe") @("-h") ""
        if ($t.Blocked) { $problems += "Windows BLOQUE aussi OpenMVS (même cause : Smart App Control)." }
        elseif ($t.Crashed) { $problems += "OpenMVS est installé mais ne démarre pas (code $($t.Code)) : il manque une bibliothèque. $($t.Text)" }
    }
} else {
    $problems += "OpenMVS non installé : télécharge la version Windows (sans CUDA) sur github.com/cdcseacave/openMVS/releases et dézippe-la dans $mvsDir"
}

Write-Host "== 4/4 Lanceur =="
$colmapPath = if ($colmapExe) { $colmapExe.FullName } else { "$colmapDir\bin\colmap.exe" }
$colmapBin = if ($colmapExe) { $colmapExe.DirectoryName } else { "$colmapDir\bin" }
$mvsBin = if ($mvsExe) { $mvsExe.DirectoryName } else { $mvsDir }
$launcher = @"
@echo off
cd /d "$root"
set "PATH=$colmapBin;$colmapDir\lib;$mvsBin;%PATH%"
set "BSCAN_COLMAP=$colmapPath"
set "BSCAN_OPENMVS_DIR=$mvsBin"
.venv\Scripts\python.exe run_server.py
pause
"@
# cmd.exe veut des fins de ligne Windows
$launcher = $launcher -replace "`r?`n", "`r`n"
Set-Content -Path "$root\Lancer-BScan.bat" -Value $launcher -Encoding ASCII

# Autoriser le port sur le réseau local uniquement (l'accès Internet passe par la box, voir README)
try {
    New-NetFirewallRule -DisplayName "B-Scan" -Direction Inbound -Protocol TCP -LocalPort 8480 `
        -Action Allow -Profile Private | Out-Null
    Write-Host "Pare-feu : port 8480 ouvert pour le réseau privé."
} catch {
    Write-Host "Pare-feu non modifié (lance l'installateur en administrateur pour l'ouvrir)."
}

if ($problems.Count -gt 0) {
    Write-Host ""
    Write-Host "A REGLER AVANT DE SCANNER :" -ForegroundColor Red
    foreach ($p in $problems) { Write-Host " - $p" -ForegroundColor Red }
    Write-Host "Relance ensuite installer.bat : il reprend là où il s'est arrêté." -ForegroundColor Red
} else {
    Write-Host ""
    Write-Host "Tout est installé. Ferme le serveur s'il tourne, puis double-clique sur Lancer-BScan.bat." -ForegroundColor Green
}
