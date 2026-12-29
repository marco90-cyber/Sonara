package com.marco.mlplayer.util

import org.json.JSONArray
import org.json.JSONObject

/** Gli oggetti dell'elenco (vuoto se manca); le voci che non sono oggetti si saltano. */
fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** Le voci dell'elenco come testo (vuoto se manca). */
fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { getString(it) }

/** L'oggetto come mappa chiave -> testo (vuota se manca). */
fun JSONObject?.stringMap(): Map<String, String> =
    if (this == null) emptyMap() else keys().asSequence().associateWith { optString(it) }
