package com.marco.mlplayer.util

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import com.marco.mlplayer.MainActivity

private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

/** Il tocco sulla notifica apre l'app. */
fun Context.openAppIntent(requestCode: Int): PendingIntent =
    PendingIntent.getActivity(this, requestCode, Intent(this, MainActivity::class.java), FLAGS)

/** Un pulsante della notifica manda [action] al servizio stesso. */
fun Service.actionIntent(requestCode: Int, action: String): PendingIntent =
    PendingIntent.getService(this, requestCode, Intent(this, javaClass).setAction(action), FLAGS)

fun Context.ensureChannel(id: String, name: String, importance: Int = NotificationManager.IMPORTANCE_LOW) {
    val nm = getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(id) == null) nm.createNotificationChannel(NotificationChannel(id, name, importance))
}

/** Mette il servizio in primo piano come lavoro di trasferimento dati. */
fun Service.startDataSync(id: Int, notification: Notification) {
    if (Build.VERSION.SDK_INT >= 29) startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    else startForeground(id, notification)
}
