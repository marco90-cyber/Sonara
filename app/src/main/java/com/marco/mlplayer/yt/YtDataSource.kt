package com.marco.mlplayer.yt

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.marco.mlplayer.util.Net
import java.io.IOException

/**
 * I brani YouTube hanno come indirizzo "yt:<idVideo>" (stabile): il link vero, che scade,
 * si ricava solo quando Media3 apre il flusso. Il flusso passa dalla cache su disco ([YtCache]),
 * con una chiave che non dipende dal link (cambia a ogni richiesta) ma dal brano e dal formato scelto.
 */
@UnstableApi
object YtDataSource {
    /**
     * Mette in cache l'inizio del brano (circa 12 secondi), così al passaggio o a un salto parte dal disco.
     * Senza cache non fa niente. Bloccante.
     */
    fun warm(context: Context, cacheMb: Int, uri: Uri) {
        if (YtCache.get(context, cacheMb) == null) return
        val length = if (Yt.currentQuality() == 2) WARM_BYTES / 2 else WARM_BYTES
        val source = factory(context, cacheMb).createDataSource()
        try {
            // si apre tutto il file e se ne legge solo l'inizio: così la cache ne conosce la lunghezza vera
            source.open(DataSpec.Builder().setUri(uri).build())
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (total < length) {
                val n = source.read(buffer, 0, buffer.size)
                if (n < 0) break
                total += n
            }
        } finally {
            source.close()
        }
    }

    private const val WARM_BYTES = 256 * 1024L

    /**
     * Cosa si è aperto per un brano. Media3 riapre il flusso più volte (salti, blocchi, errori): se intanto cambiano
     * la sorgente, la qualità o arriva il file scaricato, deve continuare con lo stesso, o si mescolano due file.
     */
    class Pin(val target: String, val file: Uri?, val quality: Int)

    /** [pins]: scelte fissate da un lettore, per id del brano; senza, ogni apertura decide da capo. */
    fun factory(context: Context, cacheMb: Int, pins: MutableMap<String, Pin>? = null): DataSource.Factory {
        // stesso client di ricerche e link: le connessioni restano aperte e un blocco nuovo non rifà la stretta di mano
        val http = OkHttpDataSource.Factory(Net.client).setUserAgent(Net.BROWSER_UA)
        // i flussi di YouTube si scaricano a blocchi, con attesa e nuovo tentativo su 429 e 5xx
        val chunkedHttp = DataSource.Factory { ChunkedRangeDataSource(http.createDataSource()) }
        val upstream = DefaultDataSource.Factory(context, chunkedHttp)
        val cache = YtCache.get(context, cacheMb)
        val source: DataSource.Factory = if (cache == null) upstream else {
            val cached = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            DataSource.Factory { WebCachedDataSource(cached.createDataSource(), upstream.createDataSource()) }
        }
        return ResolvingDataSource.Factory(source, ResolvingDataSource.Resolver { spec: DataSpec ->
            if (spec.uri.scheme != "yt") return@Resolver spec
            val id = spec.uri.schemeSpecificPart.orEmpty()
            if (id.isBlank()) throw IOException("Indirizzo YouTube non valido")
            val pin = pins?.get(id) ?: run {
                val target = YtOverrides.target(id)
                // con la sorgente cambiata il file scaricato (dell'audio sbagliato) non si usa e la cache segue il video scelto
                val file = if (target == id) YtDownloads.fileUri(id) else null
                // la forma d'onda (frammento "low") legge il flusso più leggero: meno da scaricare e decodificare
                Pin(target, file, if (spec.uri.fragment == "low") 2 else Yt.currentQuality()).also { pins?.put(id, it) }
            }
            pin.file?.let { return@Resolver spec.withUri(it) }
            val r = Yt.resolve(pin.target, quality = pin.quality, followOverride = false)
            val url = Uri.parse(r.url)
            val key = "yt:${pin.target}:${r.mime}:${r.bitrateKbps}"
            // con l'inizio già in cache la lunghezza resterebbe ignota e l'analisi si fermerebbe subito
            val length = url.getQueryParameter("clen")?.toLongOrNull() ?: 0L
            if (cache != null && length > 0) runCatching {
                if (ContentMetadata.getContentLength(cache.getContentMetadata(key)) < 0) {
                    val change = ContentMetadataMutations()
                    ContentMetadataMutations.setContentLength(change, length)
                    cache.applyContentMetadataMutations(key, change)
                }
            }
            spec.buildUpon().setUri(url).setKey(key).build()
        })
    }
}

/** Solo gli indirizzi web passano dalla cache; i file (scaricati o della libreria) si leggono direttamente. */
@UnstableApi
private class WebCachedDataSource(private val web: DataSource, private val direct: DataSource) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        web.addTransferListener(transferListener)
        direct.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val scheme = dataSpec.uri.scheme
        val source = if (scheme == "http" || scheme == "https") web else direct
        active = source
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = active?.read(buffer, offset, length) ?: -1

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()

    override fun close() {
        try {
            active?.close()
        } finally {
            active = null
        }
    }
}
