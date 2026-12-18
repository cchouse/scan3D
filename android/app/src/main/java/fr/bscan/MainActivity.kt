package fr.bscan

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class Screen { LIST, CAPTURE, SETTINGS, VIEWER }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { App() } } }
    }
}

private tailrec fun Context.findActivity(): Activity = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> error("Pas d'activité")
}

@Composable
private fun App() {
    val ctx = LocalContext.current
    val settings = remember { Settings(ctx) }
    val api = remember { Api(settings) }
    var screen by remember {
        mutableStateOf(if (settings.serverUrl.isBlank()) Screen.SETTINGS else Screen.LIST)
    }
    var viewing by remember { mutableStateOf<Scan?>(null) }
    var printing by remember { mutableStateOf<Scan?>(null) }

    when (screen) {
        Screen.SETTINGS -> SettingsScreen(settings, api) { screen = Screen.LIST }
        Screen.LIST -> ListScreen(api,
            onNew = { screen = Screen.CAPTURE },
            onSettings = { screen = Screen.SETTINGS },
            onView = { viewing = it; screen = Screen.VIEWER },
            onPrint = { printing = it })
        Screen.CAPTURE -> CaptureScreen(api, onDone = { screen = Screen.LIST })
        Screen.VIEWER -> viewing?.let { scan ->
            ViewerScreen(settings, scan, onBack = { screen = Screen.LIST }, onPrint = { printing = scan })
        } ?: run { screen = Screen.LIST }
    }
    printing?.let { ExportDialog(api, it, onClose = { printing = null }) }
}

@Composable
private fun SettingsScreen(settings: Settings, api: Api, onDone: () -> Unit) {
    var url by remember { mutableStateOf(settings.serverUrl) }
    var token by remember { mutableStateOf(settings.token) }
    var info by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(24.dp).statusBarsPadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Connexion au serveur", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(url, { url = it }, label = { Text("Adresse (ex. http://192.168.1.20:8480)") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(token, { token = it }, label = { Text("Jeton affiché par le serveur") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            settings.serverUrl = url
            settings.token = token
            scope.launch {
                val ok = withContext(Dispatchers.IO) { api.health() }
                info = if (ok) "Serveur joignable" else "Serveur injoignable"
                if (ok) onDone()
            }
        }) { Text("Enregistrer et tester") }
        if (info.isNotEmpty()) Text(info)
    }
}

private fun statusLabel(s: Scan): String = when (s.status) {
    "envoi" -> "envoi en cours"
    "en_attente" -> "en attente"
    "calcul" -> "calcul ${(s.progress * 100).toInt()} %"
    "termine" -> "terminé"
    "erreur" -> "erreur"
    else -> s.status
}

@Composable
private fun ListScreen(api: Api, onNew: () -> Unit, onSettings: () -> Unit,
                       onView: (Scan) -> Unit, onPrint: (Scan) -> Unit) {
    var scans by remember { mutableStateOf<List<Scan>>(emptyList()) }
    var info by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        while (true) {  // rafraîchit la liste toutes les 3 secondes
            runCatching { withContext(Dispatchers.IO) { api.list() } }
                .onSuccess { scans = it }
                .onFailure { info = it.message ?: "Erreur réseau" }
            delay(3000)
        }
    }

    Column(Modifier.padding(16.dp).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("B-Scan", style = MaterialTheme.typography.headlineMedium)
            TextButton(onClick = onSettings) { Text("Réglages") }
        }
        Button(onClick = onNew, modifier = Modifier.fillMaxWidth()) { Text("Nouveau scan") }
        if (info.isNotEmpty()) Text(info, color = MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(8.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(scans, key = { it.id }) { s ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${s.name} (${if (s.mode == "piece") "pièce" else "objet"})",
                            style = MaterialTheme.typography.titleMedium)
                        Text("${s.photos} photos · ${statusLabel(s)}" +
                            (if (s.schedule == "nuit") " · nuit" else "") +
                            (if (s.status == "termine" && !s.scaleKnown) " · taille inconnue" else ""))
                        if (s.message.isNotBlank() && s.status != "termine") Text(s.message)
                        if (s.status == "calcul") LinearProgressIndicator(
                            progress = { s.progress.toFloat() }, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (s.status == "erreur") {
                                TextButton(onClick = {
                                    scope.launch { withContext(Dispatchers.IO) { runCatching { api.retry(s.id) } } }
                                }) { Text("Relancer") }
                            }
                            if (s.status == "termine") {
                                TextButton(onClick = { onView(s) }) { Text("Voir en 3D") }
                                TextButton(onClick = { onPrint(s) }) { Text("Imprimer") }
                            }
                            TextButton(onClick = {
                                scope.launch { withContext(Dispatchers.IO) { runCatching { api.delete(s.id) } } }
                            }) { Text("Supprimer") }
                        }
                    }
                }
            }
        }
    }
}

/** Export STL/3MF pour Bambu Studio, Cura, PrusaSlicer... puis partage du fichier. */
@Composable
private fun ExportDialog(api: Api, scan: Scan, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var format by remember { mutableStateOf("stl") }
    var axis by remember { mutableStateOf("longest") }
    var size by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ExportResult?>(null) }
    var error by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Exporter pour impression 3D") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(format == "stl", { format = "stl" }, { Text("STL") })
                    FilterChip(format == "3mf", { format = "3mf" }, { Text("3MF") })
                }
                OutlinedTextField(
                    size, { v -> size = v.filter { it.isDigit() || it == '.' } },
                    label = { Text("Taille en mm" + if (scan.scaleKnown) " (vide = taille réelle)" else "") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(axis == "longest", { axis = "longest" }, { Text("Plus grande côte") })
                    FilterChip(axis == "z", { axis = "z" }, { Text("Hauteur") })
                }
                if (!scan.scaleKnown) Text("Taille réelle inconnue : indique la dimension voulue.",
                    style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                result?.let { Text(it.summary, style = MaterialTheme.typography.bodySmall) }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            val res = result
            if (res == null) {
                Button(enabled = !busy, onClick = {
                    val mm = size.toDoubleOrNull()
                    if (size.isNotEmpty() && mm == null) {
                        error = "Taille invalide"
                    } else {
                        busy = true
                        error = ""
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    api.exportForPrint(scan, format, mm, axis, File(ctx.cacheDir, "export"))
                                }
                            }.onSuccess { result = it }.onFailure { error = it.message ?: "Échec de l'export" }
                            busy = false
                        }
                    }
                }) { Text("Préparer") }
            } else {
                Button(onClick = {
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", res.file)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "application/octet-stream"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(send, "Ouvrir avec Bambu Studio, Cura..."))
                }) { Text("Envoyer vers le slicer") }
            }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !busy) { Text("Fermer") } },
    )
}

@Composable
private fun CaptureScreen(api: Api, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val activity = remember { ctx.findActivity() }
    val scope = rememberCoroutineScope()
    var hasCamera by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCamera = it }
    LaunchedEffect(Unit) { if (!hasCamera) launcher.launch(Manifest.permission.CAMERA) }

    var name by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("objet") }
    var quality by remember { mutableStateOf("normale") }
    var night by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var arNote by remember { mutableStateOf("") }
    var tracking by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var capturer by remember { mutableStateOf<Capturer?>(null) }
    val shots = remember { mutableStateListOf<Shot>() }
    val coverage = remember(mode) { Coverage(mode) }
    val target = if (mode == "piece") 80 else 40

    // Libère la caméra en quittant l'écran
    val currentCapturer by rememberUpdatedState(capturer)
    DisposableEffect(Unit) { onDispose { currentCapturer?.close() } }

    // Au démarrage : ARCore si le téléphone le permet, sinon CameraX (sans positions)
    LaunchedEffect(started, hasCamera) {
        if (started && hasCamera && capturer == null) {
            val folder = File(ctx.cacheDir, "scan_${System.currentTimeMillis()}").apply { mkdirs() }
            val ar = ArCapturer(activity, folder)
            val err = ar.open()
            if (err == null) {
                ar.onTrackingChanged = { tracking = it }
                capturer = ar
            } else {
                ar.close()
                arNote = "$err. Mode sans positions : pas de taille réelle ni de carte de couverture."
                capturer = CameraController(ctx)
            }
        }
    }

    fun handleShot(s: Shot) {
        when {
            s.error != null -> status = s.error
            s.file == null -> {}
            !s.sharp -> { s.file?.delete(); status = "Image floue, ralentis" }
            else -> {
                shots.add(s)
                status = ""
                s.sample?.let { coverage.add(it) }
            }
        }
    }

    // Prise automatique toutes les 1,5 s : on tourne lentement autour de l'objet / dans la pièce
    LaunchedEffect(auto, started, capturer) {
        while (auto && started && capturer != null) {
            capturer?.capture { handleShot(it) }
            delay(1500)
        }
    }

    fun cancel() {
        shots.forEach { it.file?.delete() }
        onDone()
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(12.dp)) {
        if (!started) {
            Text("Nouveau scan", style = MaterialTheme.typography.headlineSmall)
            OutlinedTextField(name, { name = it }, label = { Text("Nom") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            Text("Type")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(mode == "objet", { mode = "objet" }, { Text("Objet") })
                FilterChip(mode == "piece", { mode = "piece" }, { Text("Pièce") })
            }
            Text("Qualité du calcul")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("rapide", "normale", "haute").forEach {
                    FilterChip(quality == it, { quality = it }, { Text(it) })
                }
            }
            FilterChip(night, { night = !night }, { Text("Calculer de nuit") })
            Text(
                if (mode == "objet") "Tourne autour de l'objet en trois passages : à hauteur, d'en haut, puis d'en bas. L'anneau se remplit au fil des angles couverts."
                else "Place-toi au centre et tourne lentement, puis longe les murs. Évite les murs blancs unis : ajoute des objets dans le champ.",
                style = MaterialTheme.typography.bodyMedium)
            Button(enabled = hasCamera, onClick = { started = true }) { Text("Commencer") }
            TextButton(onClick = onDone) { Text("Annuler") }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (val c = capturer) {
                    is ArCapturer -> ArCameraView(activity, c)
                    is CameraController -> CameraPreview(c)
                    else -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
                if (capturer?.hasPoses == true) {
                    CoverageView(coverage, Modifier.align(Alignment.TopStart).padding(8.dp))
                }
                CircularProgressIndicator(
                    progress = { (shots.size / target.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).size(48.dp))
            }
            Text("${shots.size} photos (objectif ≈ $target)" +
                (if (capturer?.hasPoses == true) " · couverture ${(coverage.fraction * 100).toInt()} %" +
                    (if (tracking) "" else " · suivi en attente") else "") +
                (if (status.isNotEmpty()) " · $status" else ""),
                style = MaterialTheme.typography.bodyMedium)
            if (arNote.isNotEmpty()) Text(arNote, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = !sending && capturer != null, onClick = { capturer?.capture { handleShot(it) } }) { Text("Photo") }
                FilterChip(auto, { auto = !auto }, { Text("Auto") })
                Button(enabled = shots.size >= 8 && !sending, onClick = {
                    auto = false
                    sending = true
                    val toSend = shots.toList()
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                val scan = api.createScan(name.ifBlank { "Scan" }, mode, quality,
                                    if (night) "nuit" else "maintenant")
                                toSend.forEachIndexed { i, shot ->
                                    withContext(Dispatchers.Main) { status = "Envoi ${i + 1}/${toSend.size}" }
                                    api.uploadPhoto(scan.id, shot.file!!, shot.poseJson)
                                }
                                api.start(scan.id)
                            }
                        }.onSuccess {
                            toSend.forEach { it.file?.delete() }
                            onDone()
                        }.onFailure {
                            status = it.message ?: "Échec de l'envoi"
                            sending = false
                        }
                    }
                }) { Text("Envoyer") }
                TextButton(enabled = !sending, onClick = { cancel() }) { Text("Annuler") }
            }
        }
    }
}
