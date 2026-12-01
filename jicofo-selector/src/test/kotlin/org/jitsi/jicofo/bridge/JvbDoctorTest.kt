/*
 * Jicofo, the Jitsi Conference Focus.
 *
 * Copyright @ 2026-Present 8x8, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jitsi.jicofo.bridge

import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.core.test.TestCase
import io.kotest.core.test.TestResult
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.jitsi.jicofo.TaskPools
import org.jitsi.jicofo.xmpp.XmppProvider
import org.jivesoftware.smack.AbstractXMPPConnection
import org.jxmpp.jid.impl.JidCreate
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class JvbDoctorTest : ShouldSpec() {
    override fun isolationMode() = IsolationMode.InstancePerLeaf

    /** The periodic tasks that [JvbDoctor] schedules, one for each bridge, in the order of [JvbDoctor.bridgeAdded]. */
    private val ticks = mutableListOf<Runnable>()
    private val scheduledFuture = mockk<ScheduledFuture<*>>(relaxed = true)
    private val scheduledPool = mockk<ScheduledExecutorService> {
        every { scheduleWithFixedDelay(capture(ticks), any(), any(), any()) } returns scheduledFuture
    }
    private val ioPool = QueueingExecutor()

    /** Models one health check interval for a bridge. */
    private fun tick(bridgeIndex: Int = 0) = ticks[bridgeIndex].run()

    override suspend fun beforeAny(testCase: TestCase) = super.beforeAny(testCase).also {
        TaskPools.ioPool = ioPool
        TaskPools.scheduledPool = scheduledPool
    }

    override suspend fun afterAny(testCase: TestCase, result: TestResult) = super.afterAny(testCase, result).also {
        TaskPools.resetIoPool()
        TaskPools.resetScheduledPool()
    }

    init {
        // The health check reads the state of the connection first, so each read is one health check that ran.
        val connection = mockk<AbstractXMPPConnection> {
            every { isConnected } returns false
        }
        val xmppProvider = mockk<XmppProvider> {
            every { xmppConnection } returns connection
        }
        val doctor = JvbDoctor(mockk<HealthCheckListener>(relaxed = true), xmppProvider)
        val bridge = Bridge(JidCreate.from("jvbbrewery@example.com/jvb1"))

        context("When a health check takes longer than the interval") {
            doctor.bridgeAdded(bridge)
            // The first interval starts a health check. It stays in the queue, which models a health check that
            // waits for a bridge that does not respond.
            repeat(5) { tick() }

            should("not start another health check") {
                ioPool.queue.size shouldBe 1
            }
            should("start the next health check on the first interval after it completes") {
                ioPool.runAll()
                verify(exactly = 1) { connection.isConnected }

                tick()
                ioPool.queue.size shouldBe 1
                ioPool.runAll()
                verify(exactly = 2) { connection.isConnected }
            }
        }
        context("When each health check completes within the interval") {
            doctor.bridgeAdded(bridge)

            should("start a health check on each interval") {
                repeat(3) {
                    tick()
                    ioPool.queue.size shouldBe 1
                    ioPool.runAll()
                }
                verify(exactly = 3) { connection.isConnected }
            }
        }
        context("When a health check ends with an exception") {
            // The health check task does not catch an Error, so the Error ends the task on the IO pool.
            every { connection.isConnected } throws Error("test")
            doctor.bridgeAdded(bridge)
            tick()
            ioPool.runAll()

            should("start a health check on the next interval") {
                tick()
                ioPool.queue.size shouldBe 1
            }
        }
        context("When a health check for one bridge is in progress") {
            val otherBridge = Bridge(JidCreate.from("jvbbrewery@example.com/jvb2"))
            doctor.bridgeAdded(bridge)
            doctor.bridgeAdded(otherBridge)
            repeat(3) { tick(0) }

            should("start the health check of another bridge") {
                tick(1)
                ioPool.queue.size shouldBe 2
            }
        }
        context("When the bridge is removed") {
            doctor.bridgeAdded(bridge)
            tick()
            doctor.bridgeRemoved(bridge)

            should("stop the periodic task") {
                verify { scheduledFuture.cancel(any()) }
            }
            should("not run the health check that is in the queue") {
                ioPool.runAll()
                verify(exactly = 0) { connection.isConnected }
            }
        }
    }
}

/**
 * An executor that keeps each task in a queue until the test runs it. The [java.util.concurrent.Future] of a task is
 * done only after the task ran (the one of `PendingExecutor` is done from the start).
 */
private class QueueingExecutor : AbstractExecutorService() {
    val queue = ArrayDeque<Runnable>()

    override fun execute(command: Runnable) {
        queue.add(command)
    }

    fun runAll() {
        while (queue.isNotEmpty()) {
            queue.removeFirst().run()
        }
    }

    override fun shutdown() = Unit
    override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
    override fun isShutdown() = false
    override fun isTerminated() = false
    override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
}
