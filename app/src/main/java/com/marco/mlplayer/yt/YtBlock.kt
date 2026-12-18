package com.marco.mlplayer.yt

import android.webkit.CookieManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * YouTube può rifiutare l'accesso anonimo a questo IP («Sign in to confirm you're not a bot»).
 * Allora si ferma ogni richiesta per un po' (insistere peggiora il blocco) e l'app propone di
 * aprire YouTube in una finestra e confermare: i cookie ottenuti accompagnano poi le richieste.
 */
object YtBlock {
    private val _blocked = MutableStateFlow(false)
    val blocked: StateFlow<Boolean> = _blocked

    @Volatile private var blockedAtMs = 0L

    fun isBlock(error: Throwable?): Boolean {
        var e = error
        var depth = 0
        while (e != null && depth++ < 8) {
            if (e.javaClass.simpleName == "SignInConfirmNotBotException" ||
                e.message?.contains("confirm that you're not a bot", ignoreCase = true) == true
            ) return true
            e = e.cause
        }
        return false
    }

    fun report() {
        blockedAtMs = System.currentTimeMillis()
        _blocked.value = true
    }

    /** Dopo un blocco niente richieste per un minuto, salvo conferma dell'utente. */
    fun coolingDown(): Boolean = _blocked.value && System.currentTimeMillis() - blockedAtMs < COOLDOWN_MS

    /** Chiamato quando l'utente ha finito nella finestra di YouTube. */
    fun resolved() {
        runCatching { CookieManager.getInstance().flush() }
        blockedAtMs = 0L
        _blocked.value = false
    }

    fun dismiss() {
        _blocked.value = false
    }

    /** Cookie di youtube.com raccolti dalla finestra di conferma, se ce ne sono. */
    fun cookieHeader(): String? = runCatching {
        CookieManager.getInstance().getCookie("https://www.youtube.com")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private const val COOLDOWN_MS = 60_000L
}
