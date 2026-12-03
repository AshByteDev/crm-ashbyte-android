package ru.ashcrm.app.share

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import ru.ashcrm.app.data.Portal
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/** One file of the CRM the page wants to share (docs/ANDROID_CONTRACT.md §7.8). */
data class OutFile(val url: String, val name: String, val type: String, val size: Long)

/** The pure rules of «Поделиться» of a file of the CRM: no Android here, for the tests. */
object ShareOutRules {
    const val MAX_FILES = 10
    const val MAX_BYTES = 200L shl 20

    /**
     * `{t: "share-out", files: [{url, name, type, size}]}` → the files to load: only `/media/…` of the portal itself
     * (the cookies of the page go with the request — never to another site), at most [MAX_FILES].
     */
    fun parse(msg: JsonObject, portal: String, ext: (String) -> String?): List<OutFile> {
        val files = msg["files"] as? JsonArray ?: return emptyList()
        return files.mapNotNull { it as? JsonObject }.mapNotNull { f ->
            val url = (f["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
            if (!media(portal, url)) return@mapNotNull null
            val type = ShareRules.type((f["type"] as? JsonPrimitive)?.contentOrNull)
            val size = (f["size"] as? JsonPrimitive)?.longOrNull?.coerceAtLeast(0) ?: 0
            OutFile(url, ShareRules.name((f["name"] as? JsonPrimitive)?.contentOrNull, type, 0, ext), type, size)
        }.take(MAX_FILES)
    }

    private fun media(portal: String, url: String): Boolean {
        if (!Portal.sameOrigin(portal, url)) return false
        val u = runCatching { URI(url) }.getOrNull() ?: return false
        val path = u.rawPath ?: return false
        return path.startsWith("/media/") && !path.contains("..") && u.normalize().rawPath == path
    }

    fun tooBig(files: List<OutFile>) = files.sumOf { it.size } > MAX_BYTES

    /** The type of the share sheet: the one type, the common «image/any» of several pictures, else any type. */
    fun chooserType(types: List<String>): String {
        val all = types.distinct()
        if (all.size == 1) return all[0]
        val major = all.map { it.substringBefore('/') }.distinct()
        return if (major.size == 1) "${major[0]}/*" else "*/*"
    }

    /** Where each file lies in the folder of the share: one folder per file, so two «Фото.jpg» do not collide. */
    fun paths(names: List<String>) = names.mapIndexed { i, n -> "$i/$n" }
}

/**
 * «Поделиться» of a file of the CRM (§7.8): the WebView has no navigator.share, so the app loads the files with the
 * cookies of the page into its cache and opens the share sheet of Android with them. One share at a time.
 */
class ShareOut(private val ctx: Context, private val portal: String, private val userAgent: () -> String, private val scope: CoroutineScope) {
    private var job: Job? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false) // a redirect to another site would take the cookies along
        .build()

    fun start(msg: JsonObject) {
        val files = ShareOutRules.parse(msg, portal) { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        if (files.isEmpty()) return
        if (ShareOutRules.tooBig(files)) return toast("Слишком большие файлы, чтобы поделиться — скачайте их")
        job?.cancel()
        toast(if (files.size > 1) "Готовим файлы…" else "Готовим файл…")
        val ua = userAgent()
        val cookie = CookieManager.getInstance().getCookie(portal)
        job = scope.launch {
            val got = runCatching { withContext(Dispatchers.IO) { load(files, ua, cookie) } }
            withContext(Dispatchers.Main) {
                got.onSuccess(::open).onFailure {
                    toast(if (it is TooBig) "Слишком большие файлы, чтобы поделиться — скачайте их" else "Не удалось загрузить файл")
                }
            }
        }
    }

    private class TooBig : IOException()

    private fun load(files: List<OutFile>, ua: String, cookie: String?): List<Pair<File, OutFile>> {
        val dir = File(ctx.cacheDir, DIR)
        dir.deleteRecursively() // the files of the share before: the other app had them already
        var total = 0L
        return files.zip(ShareOutRules.paths(files.map { it.name })).map { (f, path) ->
            val out = File(dir, path).apply { parentFile?.mkdirs() }
            val req = Request.Builder().url(f.url).header("User-Agent", ua).apply { if (cookie != null) header("Cookie", cookie) }.build()
            http.newCall(req).execute().use { res ->
                if (res.code != 200) throw IOException("media ${res.code}")
                res.body.byteStream().use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > ShareOutRules.MAX_BYTES) throw TooBig()
                            o.write(buf, 0, n)
                        }
                    }
                }
            }
            out to f
        }
    }

    private fun open(files: List<Pair<File, OutFile>>) {
        val uris = files.map { (file, _) -> FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file) }
        val type = ShareOutRules.chooserType(files.map { it.second.type })
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
        }.apply {
            setType(type)
            clipData = ClipData.newRawUri(files[0].second.name, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { ctx.startActivity(chooser) }.onFailure { toast("Нет приложения, чтобы поделиться файлом") }
    }

    private fun toast(text: String) = Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()

    companion object {
        const val DIR = "outgoing"
    }
}
