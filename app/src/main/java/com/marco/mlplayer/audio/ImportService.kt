package com.marco.mlplayer.audio

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.marco.mlplayer.util.actionIntent
import com.marco.mlplayer.util.ensureChannel
import com.marco.mlplayer.util.openAppIntent
import com.marco.mlplayer.util.startDataSync
import com.marco.mlplayer.yt.ImportRunner

/** Tiene vivo l'app mentre una playlist si importa o si aggiorna e mostra l'avanzamento in una notifica. */
class ImportService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ImportRunner.cancelAll()
            return START_NOT_STICKY
        }
        ImportNotify.ensureChannels(this)
        startDataSync(ID, build())
        ImportRunner.onChange = { refresh() }
        // se il lavoro è già finito prima che il servizio partisse, la notifica non deve restare appesa
        if (!ImportRunner.active) refresh()
        return START_NOT_STICKY
    }

    private fun refresh() {
        if (!ImportRunner.active) {
            ImportRunner.onChange = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        getSystemService(NotificationManager::class.java).notify(ID, build())
    }

    private fun build(): Notification {
        val s = ImportRunner.snapshot()
        val more = (s.queued - 1).coerceAtLeast(0)
        return NotificationCompat.Builder(this, ImportNotify.CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (s.name.isBlank()) "Importazione in corso" else "Importo «${s.name}»")
            .setContentText(if (s.total > 0) "${s.done}/${s.total} brani" else "Leggo la playlist…")
            .setSubText(if (more > 0) "+$more in coda" else null)
            .setProgress(s.total.coerceAtLeast(1), s.done, s.total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(4))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Interrompi", actionIntent(3, ACTION_STOP))
            .build()
    }

    override fun onDestroy() {
        ImportRunner.onChange = null
        super.onDestroy()
    }

    companion object {
        private const val ID = 4202
        private const val ACTION_STOP = "com.marco.sonara.STOP_IMPORT"
    }
}

/** Notifiche a lavoro finito (importazione completata, playlist aggiornate). */
object ImportNotify {
    const val CHANNEL_PROGRESS = "imports"
    private const val CHANNEL_DONE = "imports_done"

    fun ensureChannels(ctx: Context) {
        ctx.ensureChannel(CHANNEL_PROGRESS, "Importazione playlist")
        ctx.ensureChannel(CHANNEL_DONE, "Playlist importate", NotificationManager.IMPORTANCE_DEFAULT)
    }

    private fun post(ctx: Context, id: Int, title: String, text: String) {
        ensureChannels(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(ctx.openAppIntent(5))
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(id, n) }
    }

    /** Una playlist è stata importata mentre l'app non era visibile. */
    fun imported(ctx: Context, title: String, sub: String) = post(ctx, 4203, "Playlist importata", "«$title» · $sub")

    /** Le playlist cambiate al controllo periodico. */
    fun updated(ctx: Context, changes: List<ImportRunner.Change>) {
        val c = changes.filter { it.any }
        if (c.isEmpty()) return
        val text = c.joinToString("\n") { x ->
            val parts = listOfNotNull(x.added.takeIf { it > 0 }?.let { "+$it" }, x.removed.takeIf { it > 0 }?.let { "−$it" }, "riordinata".takeIf { x.reordered })
            "«${x.title}» ${parts.joinToString(" ")}"
        }
        post(ctx, 4204, if (c.size == 1) "Playlist aggiornata" else "${c.size} playlist aggiornate", text)
    }
}
