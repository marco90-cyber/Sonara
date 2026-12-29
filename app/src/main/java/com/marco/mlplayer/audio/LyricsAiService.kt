package com.marco.mlplayer.audio

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import com.marco.mlplayer.ai.LyricsAi
import com.marco.mlplayer.util.actionIntent
import com.marco.mlplayer.util.ensureChannel
import com.marco.mlplayer.util.openAppIntent
import com.marco.mlplayer.util.startDataSync

/** Tiene vivo l'app mentre l'AI genera un testo e mostra l'avanzamento in una notifica. */
@UnstableApi
class LyricsAiService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            LyricsAi.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(CHANNEL, "Testi con AI")
        ensureChannel(CHANNEL_DONE, "Testi con AI: esito", NotificationManager.IMPORTANCE_DEFAULT)
        startDataSync(ID, build(LyricsAi.state as? LyricsAi.State.Working))
        LyricsAi.onChange = { refresh() }
        if (LyricsAi.state !is LyricsAi.State.Working) refresh()
        return START_NOT_STICKY
    }

    private fun refresh() {
        val st = LyricsAi.state
        val nm = getSystemService(NotificationManager::class.java)
        if (st is LyricsAi.State.Working) {
            nm.notify(ID, build(st))
            return
        }
        LyricsAi.onChange = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        // esito: una notifica normale, così lo sai anche con lo schermo spento
        val text = when (st) {
            is LyricsAi.State.Done -> "Testo pronto: ${LyricsAi.title}"
            is LyricsAi.State.Failed -> "Testo non generato: ${st.message}"
            else -> return
        }
        nm.notify(ID_DONE, NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle("Testo con AI")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(3))
            .build())
    }

    private fun build(st: LyricsAi.State.Working?): Notification {
        val pct = st?.percent ?: 0
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Genero il testo: ${LyricsAi.title}")
            .setContentText(if (st == null) "Preparo" else "${st.stage}${if (pct > 0) " · $pct%" else ""}")
            .setProgress(100, pct, pct == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(3))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Annulla", actionIntent(4, ACTION_STOP))
            .build()
    }

    override fun onDestroy() {
        LyricsAi.onChange = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "lyrics_ai"
        private const val CHANNEL_DONE = "lyrics_ai_done"
        // numeri diversi da quelli di ImportService (4202-4204): le notifiche non devono sovrascriversi
        private const val ID = 4205
        private const val ID_DONE = 4206
        private const val ACTION_STOP = "com.marco.sonara.STOP_LYRICS_AI"
    }
}
