package com.bandeja.movil

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Actualización automática del móvil desde las versiones publicadas en GitHub.
 * Cada compilación lleva como versionCode el número de la compilación de GitHub (prueba-apps-rutina-N o v1.0.N);
 * al abrir la app se mira si hay una más nueva con Bandeja-movil.apk y se ofrece instalarla.
 * Para que Android la instale encima, todas las versiones tienen que salir firmadas con la misma clave.
 */
object Actualizar {
    private const val API = "https://api.github.com/repos/soyjavito-arch/bandeja/releases?per_page=15"
    private const val APK = "Bandeja-movil.apk"
    private val NUMERO = Regex("""^(?:prueba-apps-rutina-|v1\.0\.)(\d+)$""")

    data class Nueva(val numero: Int, val url: String)

    /** null = nada que hacer; si no, la versión nueva y, mientras se descarga, el porcentaje. */
    val nueva = MutableStateFlow<Nueva?>(null)
    val progreso = MutableStateFlow<Int?>(null)

    fun instalada(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** Busca en GitHub una versión más nueva que la instalada. Sin conexión, no hace nada. */
    suspend fun comprobar(ctx: Context) = withContext(Dispatchers.IO) {
        runCatching {
            val c = (URL(API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            val arr = c.inputStream.use { JSONArray(it.readBytes().decodeToString()) }
            var mejor: Nueva? = null
            for (i in 0 until arr.length()) {
                val r = arr.getJSONObject(i)
                if (r.optBoolean("draft")) continue
                val n = NUMERO.find(r.optString("tag_name"))?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val assets = r.optJSONArray("assets") ?: continue
                val url = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .firstOrNull { it.optString("name") == APK }?.optString("browser_download_url") ?: continue
                if (mejor == null || n > mejor.numero) mejor = Nueva(n, url)
            }
            nueva.value = mejor?.takeIf { it.numero > instalada(ctx) }
        }
    }

    /** Descarga la versión nueva y abre el instalador de Android (pide confirmar con un toque). */
    suspend fun instalar(ctx: Context) {
        val n = nueva.value ?: return
        // La primera vez Android pide permitir instalar apps desde esta app: se abre ese ajuste.
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val archivo = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(ctx.cacheDir, "actualizar").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val f = File(dir, "entrenar-${n.numero}.apk")
                progreso.value = 0
                var c = URL(n.url).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = true
                c.connectTimeout = 15000; c.readTimeout = 30000
                // GitHub redirige a otro servidor: se sigue a mano por si cambia de protocolo.
                var saltos = 0
                while (c.responseCode in 300..399 && saltos++ < 5) {
                    val dest = c.getHeaderField("Location")
                    c.disconnect()
                    c = URL(dest).openConnection() as HttpURLConnection
                    c.connectTimeout = 15000; c.readTimeout = 30000
                }
                val total = c.contentLengthLong
                c.inputStream.use { inp ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var leido = 0L
                        while (true) {
                            val k = inp.read(buf); if (k < 0) break
                            out.write(buf, 0, k); leido += k
                            if (total > 0) progreso.value = (leido * 100 / total).toInt()
                        }
                    }
                }
                f
            }.getOrNull()
        }
        progreso.value = null
        if (archivo == null) return
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.actualizar", archivo)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
