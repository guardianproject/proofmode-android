package org.witness.proofmode.octet

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SharedSessionTest {

    private var opened = 0
    private var closed = 0
    private val camera = Any()

    private fun TestScope.session(open: suspend () -> String = { "sdk" }) = SharedSession(
        scope = this,
        lingerMs = 1_000,
        open = { open().also { opened++ } },
        close = { closed++ },
    )

    @Test
    fun opensWhenHeldAndClosesAfterLinger() = runTest {
        val s = session()
        advanceUntilIdle()
        assertEquals(0, opened)

        s.hold(camera)
        runCurrent()
        assertEquals(1, opened)

        s.release(camera)
        advanceTimeBy(999)
        assertEquals(0, closed)
        advanceUntilIdle()
        assertEquals(1, closed)
    }

    @Test
    fun reacquiringWithinLingerKeepsItOpen() = runTest {
        val s = session()
        s.hold(camera)
        s.release(camera)
        advanceTimeBy(500)
        s.hold(camera)
        advanceUntilIdle()
        assertEquals(1, opened)
        assertEquals(0, closed)
    }

    @Test
    fun staysOpenForUseThatOutlivesTheCamera() = runTest {
        val s = session()
        val finish = CompletableDeferred<Unit>()
        s.hold(camera)
        val job = launch { s.use { finish.await() } }
        runCurrent()
        s.release(camera)
        advanceTimeBy(60_000)
        assertEquals(0, closed)

        finish.complete(Unit)
        job.join()
        advanceUntilIdle()
        assertEquals(1, opened)
        assertEquals(1, closed)
    }

    @Test
    fun useOpensOnDemandAndReopensAfterClose() = runTest {
        val s = session()
        repeat(2) {
            assertEquals("sdk", s.use { it })
            advanceUntilIdle()
        }
        assertEquals(2, opened)
        assertEquals(2, closed)
    }

    @Test
    fun closesWhenReleasedWhileStillOpening() = runTest {
        val s = session { delay(30_000); "sdk" }
        s.hold(camera)
        runCurrent()
        s.release(camera)
        advanceUntilIdle()
        assertEquals(1, opened)
        assertEquals(1, closed)
    }

    @Test
    fun failedOpenYieldsNullAndIsRetried() = runTest {
        var fail = true
        val s = session { if (fail) error("offline") else "sdk" }
        assertNull(s.use { it })
        fail = false
        assertEquals("sdk", s.use { it })
    }
}
