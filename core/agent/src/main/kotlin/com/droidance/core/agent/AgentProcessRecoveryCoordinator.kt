// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.*

import com.droidance.core.agent.event.AgentEventConflictException
import com.droidance.core.agent.event.AgentEventStore
import com.droidance.core.agent.event.TurnReadModelState
import com.droidance.core.agent.di.ApplicationScope
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/** Ends interrupted Turns before this process accepts new Agent work. */
fun interface InterruptedNoticeProvider {
    fun getNotice(): String
}

@Singleton
class AgentProcessRecoveryCoordinator @Inject constructor(
    private val eventStore: AgentEventStore,
    @ApplicationScope private val applicationScope: CoroutineScope,
    private val noticeProvider: InterruptedNoticeProvider
) {
    @Volatile
    private var recoveryTask: Deferred<Unit>? = null
    private val failedThreads = ConcurrentHashMap<String, Throwable>()

    fun start() {
        task()
    }

    suspend fun awaitReady(threadId: String? = null) {
        task().await()
        if (threadId != null) {
            failedThreads[threadId]?.let { failure ->
                throw AgentEventConflictException(
                    "Thread $threadId has an unrecoverable interrupted Turn",
                    failure
                )
            }
        }
    }

    fun failedThreadIds(): Set<String> = failedThreads.keys.toSet()

    private fun task(): Deferred<Unit> = recoveryTask ?: synchronized(this) {
        recoveryTask ?: applicationScope.async(Dispatchers.IO) {
            try {
                recoverUnfinishedTurns()
            } catch (error: Throwable) {
                synchronized(this@AgentProcessRecoveryCoordinator) {
                    recoveryTask = null
                }
                throw error
            }
        }.also { recoveryTask = it }
    }

    private suspend fun recoverUnfinishedTurns() {
        val unfinished = eventStore.unfinishedTurnScopesForRecovery()
        unfinished.forEach { turnScope ->
            try {
                val turn = eventStore.threadReadModel(turnScope.threadId)
                    ?.turns
                    ?.singleOrNull { it.turnId == turnScope.turnId }
                    ?: throw AgentEventConflictException(
                        "Unfinished Turn ${turnScope.turnId} is missing from its EventStore projection"
                    )
                if (turn.state == TurnReadModelState.TERMINAL) {
                    throw AgentEventConflictException(
                        "Terminal Turn ${turnScope.turnId} was returned for process recovery"
                    )
                }
                val durableAnchor = eventStore.eventsForTurn(turnScope.turnId).last().sequence
                eventStore.terminateInterruptedTurn(
                    scope = turnScope,
                    recoveryId = "process:${turnScope.turnId}:$durableAnchor",
                    notice = noticeProvider.getNotice()
                )
                failedThreads.remove(turnScope.threadId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // Keep a single corrupted historical thread isolated so other threads and storage maintenance stay usable.
                failedThreads[turnScope.threadId] = error
            }
        }
    }
}
