package com.marco.mlplayer.connect

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.marco.mlplayer.MLPlayerApp
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject

/** Una finestra «scegli cosa passare» aperta: da dove si sceglie, e cosa fare con la scelta. */
class TransferRequest(
    val title: String,
    val intro: String,
    val data: JSONObject,
    /** Chiede anche se tenere quello che c'è già o sostituirlo (importazioni). */
    val askMode: Boolean,
    val ok: String,
    val onCancel: () -> Unit,
    val onPick: (Selective.Selection, Boolean) -> Unit,
)

/** Esporta e importa a scelta (file) e finestra di scelta condivisa con Sonara Connect. */
object Transfers {
    var request by mutableStateOf<TransferRequest?>(null)

    /** Apre la finestra e restituisce la scelta, o null se si annulla. */
    suspend fun ask(title: String, intro: String, data: JSONObject, askMode: Boolean, ok: String): Connect.Choice? =
        suspendCancellableCoroutine { cont ->
            request = TransferRequest(
                title, intro, data, askMode, ok,
                onCancel = { request = null; if (cont.isActive) cont.resume(null) {} },
                onPick = { sel, replace -> request = null; if (cont.isActive) cont.resume(Connect.Choice(sel, replace)) {} },
            )
            cont.invokeOnCancellation { request = null }
        }

    /** Il testo del file con le parti scelte tra i dati di questo telefono; null se si annulla. */
    suspend fun exportText(app: MLPlayerApp): String? {
        val all = Connect.snapshot(app)
        val c = ask("Esporta a scelta", "Scegli cosa mettere nel file.", all, false, "Esporta") ?: return null
        return Selective.pack(Selective.filter(all, c.selection))
    }

    /** Importa dal testo di un file le parti scelte; restituisce il messaggio da mostrare. */
    suspend fun importText(app: MLPlayerApp, text: String): String {
        val incoming = Selective.unpack(text) ?: return "Non è un file di backup di Sonara"
        val c = ask("Importa a scelta", "Scegli cosa prendere dal file.", incoming, true, "Importa") ?: return "Importazione annullata"
        val now = Connect.snapshot(app)
        val result = Selective.overlay(now, incoming, c.selection, c.replace)
        val (added, removed) = Selective.count(now, result)
        Connect.applyData(app, result)
        return "Importati: $added aggiunti, $removed tolti"
    }
}
