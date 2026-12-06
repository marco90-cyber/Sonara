package com.marco.mlplayer.connect

import org.json.JSONArray
import org.json.JSONObject

/**
 * Trasferimento a scelta: i dati sono quelli di Connect ({library, imports, sources, favGenres, favArtists}).
 * Si sceglie cosa passare (voci intere, playlist una per una) e se tenere quello che c'è già o sostituirlo.
 */
object Selective {
    class Selection(
        val favorites: Boolean = false, val saved: Boolean = false, val taste: Boolean = false, val sources: Boolean = false,
        val playlists: Set<String> = emptySet(), val imports: Set<String> = emptySet(),
    ) {
        val isEmpty get() = !favorites && !saved && !taste && !sources && playlists.isEmpty() && imports.isEmpty()

        fun toJson(): JSONObject = JSONObject().put("favorites", favorites).put("saved", saved).put("taste", taste).put("sources", sources)
            .put("playlists", JSONArray(playlists.toList())).put("imports", JSONArray(imports.toList()))

        companion object {
            fun all(d: JSONObject) = Selection(true, true, true, true, catalog(d).playlists.map { it.id }.toSet(), catalog(d).imports.map { it.id }.toSet())
        }
    }

    class Row(val id: String, val label: String, val count: Int)

    /** Cosa c'è da scegliere in [d]. */
    class Catalog(val favorites: Int, val saved: Int, val hasTaste: Boolean, val sources: Int, val playlists: List<Row>, val imports: List<Row>) {
        val isEmpty get() = favorites == 0 && saved == 0 && !hasTaste && sources == 0 && playlists.isEmpty() && imports.isEmpty()
    }

    private fun lib(d: JSONObject) = d.optJSONObject("library") ?: JSONObject()
    private fun list(o: JSONObject, k: String) = o.optJSONArray(k) ?: JSONArray()
    private fun objs(a: JSONArray) = (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    private fun overrides(d: JSONObject) = list(d.optJSONObject("sources") ?: JSONObject(), "overrides")
    private fun importItems(d: JSONObject) = list(d.optJSONObject("imports") ?: JSONObject(), "items")
    private fun importId(o: JSONObject) = o.optJSONObject("entry")?.optString("id").orEmpty()

    fun catalog(d: JSONObject): Catalog {
        val l = lib(d)
        val taste = listOf("dislikes", "history", "searches", "plays").any { list(l, it).length() > 0 } ||
            d.optString("favGenres").isNotBlank() || list(d, "favArtists").length() > 0
        return Catalog(
            list(l, "favorites").length(), list(l, "saved").length(), taste, overrides(d).length(),
            objs(list(l, "playlists")).map { Row(it.optString("id"), it.optString("name", "Playlist"), list(it, "items").length()) },
            objs(importItems(d)).map { Row(importId(it), it.optJSONObject("entry")?.optString("title").orEmpty(), list(it, "tracks").length()) },
        )
    }

    private fun empty(): JSONObject = JSONObject()
        .put("library", JSONObject().put("favorites", JSONArray()).put("history", JSONArray()).put("searches", JSONArray()).put("saved", JSONArray())
            .put("dislikes", JSONArray()).put("playlists", JSONArray()).put("skips", JSONObject()).put("trackGenres", JSONObject())
            .put("artistGenres", JSONObject()).put("plays", JSONArray()))
        .put("imports", JSONObject().put("items", JSONArray()))
        .put("sources", JSONObject().put("overrides", JSONArray()))
        .put("favGenres", "").put("favArtists", JSONArray())

    private fun copy(o: JSONObject) = JSONObject(o.toString())

    /** Solo le parti scelte; il resto è vuoto. */
    fun filter(d: JSONObject, s: Selection): JSONObject {
        val out = empty()
        val src = lib(d)
        val dst = out.getJSONObject("library")
        if (s.favorites) dst.put("favorites", list(src, "favorites"))
        if (s.saved) dst.put("saved", list(src, "saved"))
        if (s.taste) {
            for (k in listOf("dislikes", "history", "searches", "plays")) dst.put(k, list(src, k))
            for (k in listOf("skips", "trackGenres", "artistGenres")) dst.put(k, src.optJSONObject(k) ?: JSONObject())
            out.put("favGenres", d.optString("favGenres")).put("favArtists", list(d, "favArtists"))
        }
        if (s.sources) out.put("sources", d.optJSONObject("sources") ?: JSONObject().put("overrides", JSONArray()))
        dst.put("playlists", JSONArray(objs(list(src, "playlists")).filter { it.optString("id") in s.playlists }))
        out.put("imports", JSONObject().put("items", JSONArray(objs(importItems(d)).filter { importId(it) in s.imports })))
        return out
    }

    private fun keyOf(x: Any?): String = when (x) {
        is JSONObject -> x.optString("id")
        else -> x.toString().lowercase()
    }

    private fun union(a: JSONArray?, b: JSONArray?, key: (Any?) -> String = ::keyOf): JSONArray {
        val out = JSONArray()
        val seen = HashSet<String>()
        for (arr in listOf(a, b)) if (arr != null) for (i in 0 until arr.length()) { val x = arr.get(i); if (seen.add(key(x))) out.put(x) }
        return out
    }

    private fun take(a: JSONArray, n: Int) = JSONArray().also { o -> for (i in 0 until minOf(n, a.length())) o.put(a.get(i)) }

    private fun mergePlays(a: JSONArray?, b: JSONArray?): JSONArray {
        val m = LinkedHashMap<String, JSONObject>()
        for (arr in listOf(a, b)) if (arr != null) for (o in objs(arr)) {
            val cur = m[o.optString("id")]
            if (cur == null) { m[o.optString("id")] = copy(o); continue }
            cur.put("n", maxOf(cur.optInt("n"), o.optInt("n")))
            val f1 = cur.optLong("first"); val f2 = o.optLong("first")
            cur.put("first", if (f1 > 0 && f2 > 0) minOf(f1, f2) else maxOf(f1, f2))
            cur.put("last", maxOf(cur.optLong("last"), o.optLong("last")))
        }
        return JSONArray(m.values.sortedByDescending { it.optLong("last") }.take(2000))
    }

    private fun mergeMap(base: JSONObject?, add: JSONObject?, max: Boolean): JSONObject {
        val out = copy(base ?: JSONObject())
        if (add != null) for (k in add.keys()) {
            if (!out.has(k)) out.put(k, add.get(k))
            else if (max) out.put(k, maxOf(out.optInt(k), add.optInt(k)))
        }
        return out
    }

    private fun csv(a: String, b: String) = (a.split(',') + b.split(',')).map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")

    /**
     * Mette in [current] le parti scelte di [incoming]: con [replace] al posto di quelle che ci sono, altrimenti aggiungendole
     * (quello che c'è già resta). Le parti non scelte non cambiano.
     */
    fun overlay(current: JSONObject, incoming: JSONObject, s: Selection, replace: Boolean): JSONObject {
        val out = copy(current)
        val dst = out.optJSONObject("library") ?: JSONObject().also { out.put("library", it) }
        val src = lib(incoming)
        fun part(k: String, cap: Int = Int.MAX_VALUE) {
            dst.put(k, take(if (replace) list(src, k) else union(list(dst, k), list(src, k)), cap))
        }
        if (s.favorites) part("favorites")
        if (s.saved) part("saved")
        if (s.taste) {
            part("dislikes"); part("history", 300); part("searches", 15)
            dst.put("plays", if (replace) list(src, "plays") else mergePlays(list(dst, "plays"), list(src, "plays")))
            dst.put("skips", if (replace) src.optJSONObject("skips") ?: JSONObject() else mergeMap(dst.optJSONObject("skips"), src.optJSONObject("skips"), true))
            for (k in listOf("trackGenres", "artistGenres"))
                dst.put(k, if (replace) src.optJSONObject(k) ?: JSONObject() else mergeMap(dst.optJSONObject(k), src.optJSONObject(k), false))
            out.put("favGenres", if (replace) incoming.optString("favGenres") else csv(current.optString("favGenres"), incoming.optString("favGenres")))
            out.put("favArtists", if (replace) list(incoming, "favArtists") else union(list(current, "favArtists"), list(incoming, "favArtists")))
        }
        if (s.sources) {
            val key = { x: Any? -> (x as? JSONObject)?.optJSONObject("orig")?.optString("id").orEmpty() }
            val a = overrides(current); val b = overrides(incoming)
            out.put("sources", JSONObject().put("overrides", if (replace) b else union(a, b, key)))
        }
        // playlist tue: quelle scelte, una per una (se ci sono già e si tengono, i brani si uniscono)
        val have = objs(list(dst, "playlists")).toMutableList()
        val fresh = ArrayList<JSONObject>()
        for (p in objs(list(src, "playlists")).filter { it.optString("id") in s.playlists }) {
            val i = have.indexOfFirst { it.optString("id") == p.optString("id") }
            when {
                i < 0 -> fresh.add(copy(p))
                replace -> have[i] = copy(p)
                else -> have[i] = copy(have[i]).put("items", union(list(have[i], "items"), list(p, "items")))
            }
        }
        dst.put("playlists", JSONArray(fresh + have))
        // playlist importate
        val imp = objs(importItems(out)).toMutableList()
        val newImp = ArrayList<JSONObject>()
        for (p in objs(importItems(incoming)).filter { importId(it) in s.imports }) {
            val i = imp.indexOfFirst { importId(it) == importId(p) }
            if (i < 0) newImp.add(copy(p)) else if (replace) imp[i] = copy(p)
        }
        out.put("imports", JSONObject().put("items", JSONArray(newImp + imp)))
        // «mi piace» e «non mi piace» insieme: resta il «mi piace»
        val liked = objs(list(dst, "favorites")).map { it.optString("id") }.toSet()
        dst.put("dislikes", JSONArray(objs(list(dst, "dislikes")).filter { it.optString("id") !in liked }))
        return out
    }

    private fun keys(d: JSONObject): Set<String> {
        val l = lib(d)
        val s = HashSet<String>()
        objs(list(l, "favorites")).forEach { s.add("f " + it.optString("id")) }
        objs(list(l, "dislikes")).forEach { s.add("d " + it.optString("id")) }
        objs(list(l, "saved")).forEach { s.add("s " + it.optString("id")) }
        for (p in objs(list(l, "playlists"))) {
            s.add("p " + p.optString("id"))
            objs(list(p, "items")).forEach { s.add("pt ${p.optString("id")} ${it.optString("id")}") }
        }
        objs(importItems(d)).forEach { s.add("i " + importId(it)) }
        objs(overrides(d)).forEach { s.add("o " + it.optJSONObject("orig")?.optString("id")) }
        d.optString("favGenres").split(',').filter { it.isNotBlank() }.forEach { s.add("g $it") }
        objs(list(d, "favArtists")).forEach { s.add("a " + it.optString("id")) }
        return s
    }

    /** Quanti elementi si aggiungono e quanti si tolgono passando da [from] a [to]. */
    fun count(from: JSONObject, to: JSONObject): Pair<Int, Int> {
        val a = keys(from); val b = keys(to)
        return b.count { it !in a } to a.count { it !in b }
    }

    // ------------------------------------------------------------------ file

    /** Un file di backup (lo stesso formato di «Esporta») con solo le parti scelte. */
    fun pack(d: JSONObject): String {
        val settings = JSONObject()
        if (d.optString("favGenres").isNotBlank()) settings.put("fav_genres", d.optString("favGenres"))
        if (list(d, "favArtists").length() > 0) settings.put("fav_artists", list(d, "favArtists").toString())
        return JSONObject().put("kind", "sonara-backup").put("version", 1)
            .put("library", lib(d).toString()).put("imports", (d.optJSONObject("imports") ?: JSONObject()).toString())
            .put("sources", (d.optJSONObject("sources") ?: JSONObject()).toString()).put("settings", settings).toString()
    }

    /** I dati di un file di backup (di Android o di Windows); null se non è un backup di Sonara. */
    fun unpack(text: String): JSONObject? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.optString("kind") != "sonara-backup") return null
        fun obj(k: String) = o.optString(k).takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
        val out = empty()
        obj("library")?.let { out.put("library", it) }
        obj("imports")?.let { out.put("imports", it) }
        obj("sources")?.let { out.put("sources", it) }
        o.optJSONObject("settings")?.let { s ->
            out.put("favGenres", s.optString("fav_genres", s.optString("FavGenres")))
            val fa = s.opt("fav_artists") ?: s.opt("FavArtists")
            val arr = when (fa) { is JSONArray -> fa; is String -> runCatching { JSONArray(fa) }.getOrNull(); else -> null }
            if (arr != null) out.put("favArtists", arr)
        }
        return out
    }
}
