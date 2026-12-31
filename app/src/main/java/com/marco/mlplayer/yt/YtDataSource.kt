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
            source.open(DataSpec.Builder().setUri(uri).setLength(length).build())
            val buffer = ByteArray(16 * 1024)
            while (source.read(buffer, 0, buffer.size) >= 0) { /* la cache scrive mentre si legge */ }
        } finally {
            source.close()
        }
    }

    private const val WARM_BYTES = 256 * 1024L

    fun factory(context: Context, cacheMb: Int): DataSource.Factory {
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
            // con la sorgente cambiata il file scaricato (dell'audio sbagliato) non si usa e la cache segue il video scelto
            val overridden = YtOverrides.has(id)
            if (!overridden) YtDownloads.fileUri(id)?.let { return@Resolver spec.withUri(it) }
            // l'analisi (frammento "low") legge il flusso più leggero: meno da scaricare e decodificare
            val quality = if (spec.uri.fragment == "low") 2 else Yt.currentQuality()
            val r = Yt.resolve(id, quality = quality)
            spec.buildUpon().setUri(Uri.parse(r.url)).setKey("yt:${YtOverrides.target(id)}:${r.mime}:${r.bitrateKbps}").build()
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
