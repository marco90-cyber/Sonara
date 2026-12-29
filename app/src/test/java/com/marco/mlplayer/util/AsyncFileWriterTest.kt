package com.marco.mlplayer.util

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AsyncFileWriterTest {

    private fun waitFor(file: File, expected: String) {
        val end = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < end && !(file.exists() && file.readText() == expected)) Thread.sleep(10)
        assertEquals(expected, file.readText())
    }

    @Test
    fun lastWriteWinsAndNoTempFileLeft() {
        val dir = File(System.getProperty("java.io.tmpdir"), "sonara_writer_" + System.nanoTime()).apply { mkdirs() }
        val file = File(dir, "store.json")
        val w = AsyncFileWriter(file, "test-writer")
        for (i in 1..50) w.write { "v$i" }
        waitFor(file, "v50")
        assertFalse(File(dir, "store.json.tmp").exists())
        dir.deleteRecursively()
    }

    @Test
    fun closeRequestsBecomeOneWrite() {
        val dir = File(System.getProperty("java.io.tmpdir"), "sonara_writer_" + System.nanoTime()).apply { mkdirs() }
        val file = File(dir, "store.json")
        val w = AsyncFileWriter(file, "test-writer")
        val gate = CountDownLatch(1)
        val prepared = AtomicInteger()
        w.write { gate.await(); "first" }
        Thread.sleep(50)   // la prima scrittura è partita: le altre aspettano il loro turno
        for (i in 1..20) w.write { prepared.incrementAndGet(); "v$i" }
        gate.countDown()
        waitFor(file, "v20")
        assertEquals(1, prepared.get())
        dir.deleteRecursively()
    }
}
