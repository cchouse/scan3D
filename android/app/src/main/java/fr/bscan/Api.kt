package fr.bscan

import android.content.Context
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class Scan(
    val id: String, val name: String, val mode: String, val status: String,
    val progress: Double, val message: String, val photos: Int, val result: List<String>,
    val scaleKnown: Boolean, val schedule: String,
)

/** Fichier prêt pour l'impression et résumé du rapport de réparation. */
data class ExportResult(val file: File, val summary: String)

/** Réglages de connexion (adresse du serveur + jeton), gardés sur le téléphone. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("bscan", Context.MODE_PRIVATE)
    var serverUrl: String
        get() = prefs.getString("url", "") ?: ""
        set(v) = prefs.edit().putString("url", v.trim().trimEnd('/')).apply()
    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(v) = prefs.edit().putString("token", v.trim()).apply()
}

class ApiException(message: String) : Exception(message)

class Api(private val settings: Settings) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private fun request(path: String) = Request.Builder()
        .url(settings.serverUrl + path)
        .header("Authorization", "Bearer ${settings.token}")

    private fun errorOf(code: Int, body: String): ApiException {
        val detail = runCatching { JSONObject(body).getString("detail") }.getOrDefault(body)
        return ApiException(if (code == 401) "Jeton refusé" else detail.ifBlank { "Erreur $code" })
    }

    private fun exec(req: Request): String =
        http.newCall(req).execute().use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw errorOf(r.code, body)
            body
        }

    fun health(): Boolean = runCatching {
        http.newCall(Request.Builder().url(settings.serverUrl + "/api/health").build())
            .execute().use { it.isSuccessful }
    }.getOrDefault(false)

    fun createScan(name: String, mode: String, quality: String, schedule: String): Scan {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("name", name).addFormDataPart("mode", mode)
            .addFormDataPart("quality", quality).addFormDataPart("schedule", schedule).build()
        return parse(JSONObject(exec(request("/api/scans").post(form).build())))
    }

    /** Envoie une photo avec, si ARCore est actif, sa position {"t":[x,y,z]}. */
    fun uploadPhoto(scanId: String, file: File, poseJson: String? = null) {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, file.asRequestBody("image/jpeg".toMediaType()))
            .apply { if (poseJson != null) addFormDataPart("pose", poseJson) }
            .build()
        exec(request("/api/scans/$scanId/photos").post(form).build())
    }

    fun start(scanId: String) {
        exec(request("/api/scans/$scanId/start").post("".toRequestBody()).build())
    }

    /** Relance un scan en erreur : les photos sont déjà sur le serveur, rien à renvoyer. */
    fun retry(scanId: String) {
        exec(request("/api/scans/$scanId/retry").post("".toRequestBody()).build())
    }

    fun list(): List<Scan> {
        val arr = JSONArray(exec(request("/api/scans").build()))
        return (0 until arr.length()).map { parse(arr.getJSONObject(it)) }
    }

    fun delete(scanId: String) {
        exec(request("/api/scans/$scanId").delete().build())
    }

    /** Télécharge le modèle (GLB) dans [dest]. */
    fun downloadModel(scanId: String, file: String, dest: File): File {
        http.newCall(request("/api/scans/$scanId/model?file=$file").build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException("Modèle indisponible")
            dest.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
        }
        return dest
    }

    /**
     * Demande au serveur un fichier STL ou 3MF prêt pour le slicer (réparé, à l'échelle, posé à plat).
     * [targetMm] : taille voulue sur l'axe [axis] ("longest" ou "z" pour la hauteur) ; nul = taille réelle si connue.
     */
    fun exportForPrint(scan: Scan, format: String, targetMm: Double?, axis: String, dir: File): ExportResult {
        val form = FormBody.Builder().add("format", format).add("axis", axis)
            .apply { if (targetMm != null) add("target_mm", targetMm.toString()) }.build()
        // Le calcul de réparation peut durer un moment sur un gros modèle
        val longHttp = http.newBuilder().readTimeout(10, TimeUnit.MINUTES).build()
        longHttp.newCall(request("/api/scans/${scan.id}/export").post(form).build()).execute().use { r ->
            if (!r.isSuccessful) throw errorOf(r.code, r.body?.string().orEmpty())
            val report = JSONObject(r.header("X-BScan-Report") ?: "{}")
            dir.mkdirs()
            val safe = scan.name.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "scan" }
            val file = File(dir, "$safe.$format")
            file.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
            return ExportResult(file, summarize(report))
        }
    }

    private fun summarize(rep: JSONObject): String {
        val dims = rep.optJSONArray("dimensions_mm")
        val size = if (dims != null) (0 until dims.length()).joinToString(" × ") { dims.get(it).toString() } else "?"
        val lines = mutableListOf("Dimensions : $size mm")
        val watertight = rep.optBoolean("etanche")
        val volume = if (rep.isNull("volume_cm3")) "" else " · ${rep.optDouble("volume_cm3")} cm³"
        lines += "Étanche : ${if (watertight) "oui" else "non"}$volume"
        lines += "Fragments supprimés : ${rep.optInt("fragments_supprimes")}"
        rep.optJSONArray("avertissements")?.let { w ->
            for (i in 0 until w.length()) lines += "⚠ ${w.getString(i)}"
        }
        return lines.joinToString("\n")
    }

    private fun parse(o: JSONObject): Scan {
        val res = o.optJSONArray("result") ?: JSONArray()
        return Scan(
            id = o.getString("id"), name = o.optString("name"), mode = o.optString("mode"),
            status = o.optString("status"), progress = o.optDouble("progress", 0.0),
            message = o.optString("message"), photos = o.optInt("photos"),
            result = (0 until res.length()).map { res.getString(it) },
            scaleKnown = o.optBoolean("scale_known"), schedule = o.optString("schedule", "maintenant"),
        )
    }
}
