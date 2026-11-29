package fr.bscan

import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.net.URLEncoder

/**
 * Visualiseur 3D : affiche la page du serveur dans une WebView (rotation au doigt, zoom à deux doigts,
 * mesure, filaire). Le jeton passe dans la partie # de l'adresse : il n'est jamais envoyé au serveur
 * ni écrit dans ses journaux.
 *
 * Demande une WebView récente (Chrome 89 ou plus) pour les modules JavaScript ; elle se met à jour
 * toute seule via le Play Store.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ViewerScreen(appSettings: Settings, scan: Scan, onBack: () -> Unit, onPrint: () -> Unit) {
    BackHandler(onBack = onBack)
    val url = "${appSettings.serverUrl}/viewer?scan=${URLEncoder.encode(scan.id, "UTF-8")}&embed=1" +
        "#token=${URLEncoder.encode(appSettings.token, "UTF-8")}"

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("← Retour") }
            Text(scan.name, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
            Button(onClick = onPrint) { Text("Imprimer") }
        }
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { ctx ->
                WebView(ctx).apply {
                    this.settings.javaScriptEnabled = true
                    this.settings.domStorageEnabled = true
                    this.settings.allowFileAccess = false
                    this.settings.allowContentAccess = false
                    webViewClient = WebViewClient()      // les liens restent dans la vue
                    loadUrl(url)
                }
            },
            onRelease = { it.destroy() },
        )
    }
}
