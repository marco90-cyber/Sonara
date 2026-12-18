package com.marco.mlplayer.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.marco.mlplayer.util.Net
import com.marco.mlplayer.yt.YtBlock

/** Avviso quando YouTube blocca la rete, con la finestra per confermare di non essere un bot. */
@Composable
fun YtBlockDialog() {
    val blocked by YtBlock.blocked.collectAsState()
    var browsing by remember { mutableStateOf(false) }
    if (!blocked) {
        browsing = false
        return
    }
    if (!browsing) {
        AlertDialog(
            onDismissRequest = { YtBlock.dismiss() },
            title = { Text("YouTube ha bloccato la rete") },
            text = {
                Text("YouTube chiede di confermare che non sei un bot, quindi i brani non partono. Apri YouTube, conferma (e accedi se richiesto), poi torna qui e tocca Fatto.")
            },
            confirmButton = { Button(onClick = { browsing = true }) { Text("Apri YouTube") } },
            dismissButton = { TextButton(onClick = { YtBlock.dismiss() }) { Text("Più tardi") } },
        )
        return
    }
    Dialog(onDismissRequest = { browsing = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(8.dp)) {
                    TextButton(onClick = { browsing = false }) { Text("Annulla") }
                    Text(
                        "Conferma su YouTube",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f).padding(top = 10.dp),
                    )
                    Button(onClick = { YtBlock.resolved(); browsing = false }) { Text("Fatto") }
                }
                YtWebView(Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun YtWebView(modifier: Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = Net.BROWSER_UA
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                webViewClient = WebViewClient()
                loadUrl("https://www.youtube.com/")
            }
        },
        onRelease = { it.destroy() },
    )
}
