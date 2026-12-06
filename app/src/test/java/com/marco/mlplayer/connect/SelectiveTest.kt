package com.marco.mlplayer.connect

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SelectiveTest {
    private fun item(id: String) = JSONObject().put("id", id).put("title", "t$id").put("artist", "a").put("dur", 100).put("thumb", "")
    private fun playlist(id: String, vararg songs: String) =
        JSONObject().put("id", id).put("name", "Nome $id").put("items", JSONArray(songs.map { item(it) }))

    private fun data(favorites: List<String> = emptyList(), playlists: List<JSONObject> = emptyList(), genres: String = ""): JSONObject =
        JSONObject(Selective.filter(JSONObject(), Selective.Selection()).toString()).also {
            it.getJSONObject("library").put("favorites", JSONArray(favorites.map { f -> item(f) })).put("playlists", JSONArray(playlists))
            it.put("favGenres", genres)
        }

    private fun ids(d: JSONObject, key: String) = (0 until d.getJSONObject("library").getJSONArray(key).length())
        .map { d.getJSONObject("library").getJSONArray(key).getJSONObject(it).getString("id") }

    @Test
    fun keepAddsAndLeavesTheRest() {
        val mine = data(listOf("a", "b"), listOf(playlist("p1", "x")))
        val theirs = data(listOf("c"), listOf(playlist("p1", "y"), playlist("p2", "z")))
        var r = Selective.overlay(mine, theirs, Selective.Selection(playlists = setOf("p2")), false)
        assertEquals(listOf("a", "b"), ids(r, "favorites"))
        assertEquals(listOf("p2", "p1"), ids(r, "playlists"))
        r = Selective.overlay(mine, theirs, Selective.Selection(playlists = setOf("p1")), false)
        assertEquals(listOf("p1"), ids(r, "playlists"))
        assertEquals(listOf("x", "y"), r.getJSONObject("library").getJSONArray("playlists").getJSONObject(0).getJSONArray("items").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } })
    }

    @Test
    fun replaceTouchesOnlyWhatIsChosen() {
        val mine = data(listOf("a", "b"), listOf(playlist("p1", "x")))
        val theirs = data(listOf("c"), listOf(playlist("p1", "y")))
        val r = Selective.overlay(mine, theirs, Selective.Selection(favorites = true), true)
        assertEquals(listOf("c"), ids(r, "favorites"))
        assertEquals(listOf("p1"), ids(r, "playlists"))
        val p = Selective.overlay(mine, theirs, Selective.Selection(playlists = setOf("p1")), true)
        assertEquals(listOf("a", "b"), ids(p, "favorites"))
        assertEquals("y", p.getJSONObject("library").getJSONArray("playlists").getJSONObject(0).getJSONArray("items").getJSONObject(0).getString("id"))
    }

    @Test
    fun filterKeepsOnlyChosenPlaylists() {
        val d = data(listOf("a"), listOf(playlist("p1", "x"), playlist("p2", "y")))
        val f = Selective.filter(d, Selective.Selection(playlists = setOf("p2")))
        assertEquals(emptyList<String>(), ids(f, "favorites"))
        assertEquals(listOf("p2"), ids(f, "playlists"))
    }

    @Test
    fun countsAddedAndRemoved() {
        val a = data(listOf("a", "b"))
        val b = data(listOf("b", "c", "d"))
        assertEquals(2 to 1, Selective.count(a, b))
    }

    @Test
    fun backupFileRoundTripAndGenres() {
        val d = data(listOf("a"), listOf(playlist("p1", "x")), genres = "rock,pop")
        val back = Selective.unpack(Selective.pack(d))!!
        assertEquals(listOf("a"), ids(back, "favorites"))
        assertEquals("rock,pop", back.getString("favGenres"))
        assertNull(Selective.unpack("{}"))
        assertNotNull(Selective.catalog(back))
        assertEquals(1, Selective.catalog(back).playlists.size)
    }

    @Test
    fun likedWinsOverDisliked() {
        val mine = data(listOf("a"))
        val theirs = data()
        theirs.getJSONObject("library").put("dislikes", JSONArray().put(item("a")).put(item("z")))
        val r = Selective.overlay(mine, theirs, Selective.Selection(taste = true), false)
        assertEquals(listOf("z"), ids(r, "dislikes"))
    }
}
