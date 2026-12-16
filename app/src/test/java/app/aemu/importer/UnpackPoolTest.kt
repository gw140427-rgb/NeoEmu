package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Added for NeoEmu (2026-12-15): the pool that unpacks independent firmware pieces at the same time. What matters for the
 * import is that pieces really run together, that the caller still takes each one by its key, and that a failure of one
 * piece ends the import with that piece's own message instead of being swallowed.
 */
class UnpackPoolTest {
    @Test fun piecesRunTogetherAndAreTakenByKey() {
        val started = CountDownLatch(4)
        val pool = UnpackPool(4)
        try {
            for (i in 0 until 4) {
                pool.submit("p$i") {
                    started.countDown()
                    // all four must be running at the same time, or this never opens
                    started.await(5, TimeUnit.SECONDS)
                    i * 10
                }
            }
            for (i in 0 until 4) assertEquals(i * 10, pool.take("p$i"))
        } finally { pool.close() }
    }

    @Test fun oneWorkerUnpacksOnTheCallingThread() {
        val pool = UnpackPool(1)
        try {
            val thread = Thread.currentThread().name
            pool.submit("one") { Thread.currentThread().name }
            assertEquals(thread, pool.take("one"))
            assertEquals(false, pool.parallel)
        } finally { pool.close() }
    }

    @Test fun aPieceNobodySubmittedIsNull() {
        val pool = UnpackPool(2)
        try {
            assertNull(pool.take("nothing"))
        } finally { pool.close() }
    }

    @Test fun aFailingPieceIsRethrownWithItsOwnMessage() {
        val pool = UnpackPool(2)
        try {
            pool.submit("bad") { throw java.io.IOException("vendor.img: truncated lz4 frame") }
            val t = runCatching { pool.take("bad") }.exceptionOrNull()
            assertTrue("expected the piece's own failure, got $t", t is java.io.IOException)
            assertEquals("vendor.img: truncated lz4 frame", t!!.message)
        } finally { pool.close() }
    }

    @Test fun waitingForAPieceReportsAndCanCancel() {
        // NeoEmu (2026-12-16): taking a member that was decoding ahead blocked in silence - the
        // import screen kept showing the previous small member and cancel did nothing. The wait
        // must report itself and honour a cancel thrown from the callback, leaving the job in the
        // pool so close() still drops its temp file.
        val dropped = AtomicInteger()
        val pool = UnpackPool(2) { dropped.incrementAndGet() }
        val gate = CountDownLatch(1)
        try {
            pool.submit("system.img.lz4") { gate.await(10, TimeUnit.SECONDS); "done" }
            val waits = AtomicInteger()
            val t = runCatching {
                pool.take("system.img.lz4") {
                    if (waits.incrementAndGet() >= 2) throw java.io.IOException("cancelled")
                }
            }.exceptionOrNull()
            assertEquals("cancelled", t!!.message)
            assertTrue("the wait must report itself, got ${waits.get()} reports", waits.get() >= 2)
        } finally {
            gate.countDown()
            pool.close()
        }
        assertEquals(1, dropped.get())
    }

    @Test fun leftoversAreDroppedWhenThePoolCloses() {
        val dropped = AtomicInteger()
        val pool = UnpackPool(2) { dropped.incrementAndGet() }
        val gate = CountDownLatch(1)
        try {
            pool.submit("kept") { "kept" }
            assertEquals("kept", pool.take("kept"))
            // never taken: the pipeline picked another image of that partition, so its temp file must be deleted
            pool.submit("unused") { gate.countDown(); "unused" }
            assertTrue(gate.await(5, TimeUnit.SECONDS))
            Thread.sleep(50)
        } finally { pool.close() }
        assertEquals(1, dropped.get())
    }
}
