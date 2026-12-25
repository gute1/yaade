package com.espero.yaade.services

import io.vertx.core.Promise
import io.vertx.kotlin.coroutines.coAwait
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Keeps script runs and git syncs apart: a collection never changes under a script
 * that is running, and a script never starts on a half applied sync.
 *
 * Any number of runs go together. A sync waits for the runs that already started,
 * and runs that arrive in the meantime wait for the sync - otherwise a busy server
 * would never get to sync. Runs are limited in time, so nobody waits for long.
 *
 * One gate for the whole server and not one per collection, because a script can
 * execute requests of any other collection.
 */
class RunGate {

    private val lock = Any()
    private var runs = 0
    private var syncs = 0 // waiting or active
    private var syncActive = false
    private val waitingRuns = ArrayDeque<Promise<Unit>>()
    private val waitingSyncs = ArrayDeque<CompletableFuture<Unit>>()

    /** Read whatever the run needs (the script itself too) inside [block]. */
    suspend fun <T> run(block: suspend () -> T): T {
        val turn = synchronized(lock) {
            if (syncs == 0) {
                runs++
                null
            } else {
                Promise.promise<Unit>().also { waitingRuns.addLast(it) }
            }
        }
        turn?.future()?.coAwait()
        try {
            return block()
        } finally {
            val next = synchronized(lock) {
                runs--
                nextSync()
            }
            next?.complete(Unit)
        }
    }

    /** Blocks the calling thread. [block] must not start a run. */
    fun <T> sync(timeoutMs: Long, block: () -> T): T {
        val turn = CompletableFuture<Unit>()
        synchronized(lock) {
            syncs++
            waitingSyncs.addLast(turn)
            nextSync()
        }?.complete(Unit)
        try {
            turn.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            val gaveUp = synchronized(lock) { waitingSyncs.remove(turn) }
            if (gaveUp) {
                leaveSync(wasActive = false)
                throw e
            }
            // our turn came at the very last moment
        }
        try {
            return block()
        } finally {
            leaveSync(wasActive = true)
        }
    }

    private fun leaveSync(wasActive: Boolean) {
        var nextSync: CompletableFuture<Unit>? = null
        val nextRuns = mutableListOf<Promise<Unit>>()
        synchronized(lock) {
            syncs--
            if (wasActive) syncActive = false
            nextSync = nextSync()
            if (syncs == 0) {
                nextRuns.addAll(waitingRuns)
                waitingRuns.clear()
                runs += nextRuns.size
            }
        }
        nextSync?.complete(Unit)
        nextRuns.forEach { it.complete(Unit) }
    }

    private fun nextSync(): CompletableFuture<Unit>? {
        if (runs > 0 || syncActive) return null
        val next = waitingSyncs.removeFirstOrNull() ?: return null
        syncActive = true
        return next
    }
}
