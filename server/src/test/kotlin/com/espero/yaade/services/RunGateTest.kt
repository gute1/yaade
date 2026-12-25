package com.espero.yaade.services

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RunGateTest {

    private val gate = RunGate()
    private val pool = Executors.newCachedThreadPool()

    private fun startRun(started: CountDownLatch, release: CountDownLatch): Future<*> =
        pool.submit {
            runBlocking {
                gate.run {
                    started.countDown()
                    release.await()
                }
            }
        }

    @Test
    fun `a sync waits for running scripts and new runs wait for the sync`() {
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val runs = List(2) { startRun(started, release) }
        assertTrue(started.await(5, TimeUnit.SECONDS), "runs should go together")

        val synced = AtomicBoolean(false)
        val sync = pool.submit { gate.sync(5_000) { synced.set(true) } }
        Thread.sleep(100)
        assertFalse(synced.get(), "synced in the middle of a run")

        val lateRunSawSync = pool.submit(Callable { runBlocking { gate.run { synced.get() } } })
        Thread.sleep(100)
        assertFalse(lateRunSawSync.isDone, "a new run overtook the waiting sync")

        release.countDown()
        sync.get(5, TimeUnit.SECONDS)
        assertTrue(lateRunSawSync.get(5, TimeUnit.SECONDS))
        runs.forEach { it.get(5, TimeUnit.SECONDS) }
    }

    @Test
    fun `a sync that gives up lets the waiting runs go`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val run = startRun(started, release)
        started.await()
        val sync = pool.submit { gate.sync(200) { fail<Unit>("must not run") } }
        Thread.sleep(50)
        val late = pool.submit(Callable { runBlocking { gate.run { "ran" } } })
        val e = assertThrows(ExecutionException::class.java) { sync.get(5, TimeUnit.SECONDS) }
        assertTrue(e.cause is TimeoutException)
        assertEquals("ran", late.get(5, TimeUnit.SECONDS))
        release.countDown()
        run.get(5, TimeUnit.SECONDS)
        assertEquals("ok", gate.sync(1_000) { "ok" })
    }

    @Test
    fun `failures release the gate`() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { gate.run { throw IllegalStateException() } }
        }
        assertThrows(IllegalStateException::class.java) {
            gate.sync(1_000) { throw IllegalStateException() }
        }
        assertEquals(1, runBlocking { gate.run { 1 } })
        assertEquals(2, gate.sync(1_000) { 2 })
    }

    @Test
    fun `runs and syncs never overlap under load`() {
        val runs = AtomicInteger()
        val syncs = AtomicInteger()
        val violations = AtomicInteger()
        val tasks = (0 until 400).map { i ->
            pool.submit {
                if (i % 5 == 0) gate.sync(30_000) {
                    if (syncs.incrementAndGet() != 1 || runs.get() != 0) violations.incrementAndGet()
                    Thread.sleep(1)
                    if (runs.get() != 0) violations.incrementAndGet()
                    syncs.decrementAndGet()
                } else runBlocking {
                    gate.run {
                        runs.incrementAndGet()
                        if (syncs.get() != 0) violations.incrementAndGet()
                        delay(1)
                        if (syncs.get() != 0) violations.incrementAndGet()
                        runs.decrementAndGet()
                    }
                }
            }
        }
        tasks.forEach { it.get(30, TimeUnit.SECONDS) }
        assertEquals(0, violations.get())
    }
}
