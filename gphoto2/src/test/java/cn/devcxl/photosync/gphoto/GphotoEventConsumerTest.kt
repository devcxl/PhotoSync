package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.startCoroutine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pins the shared event consumer contract for issues 09/11/12:
 * pre-wait capability/permission/staging gating, lease-bound wait and stage, ingest outside the
 * native monitor, pending-transient stage retry without a second wait, ingest cancellation
 * recovery, one-consumer-per-lease, and token-only dedupe.
 */
class GphotoEventConsumerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUpStagedFile() {
        STAGED_FILE = tempFolder.newFile("staged.bin")
    }

    @Test
    fun shouldDenyEventChannelByDefault_withoutCallingSource() {
        val source = FakeSource()

        val outcome = runSuspend { consumer(policy = GphotoEventPolicy(), source = source).consumeNext() }

        assertEquals(
            GphotoEventStopReason.EVENTS_NOT_PERMITTED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
    }

    @Test
    fun shouldNotWait_whenSessionCapabilityIsUnknown() {
        val source = FakeSource()
        val handoff = FakeHandoff()

        val outcome = runSuspend {
            consumer(
                policy = storagePolicy(),
                capability = unknownCapability(),
                source = source,
                handoff = handoff,
            ).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.CAPABILITY_UNKNOWN,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
        assertEquals(0, handoff.readyChecks)
    }

    @Test
    fun shouldNotTreatBlankModelAsStorageOnly() {
        val source = FakeSource()
        val capability = GphotoEventSessionCapability(
            eventChannelAvailable = true,
            objectCapability = GphotoEventObjectCapability.STORAGE_ONLY,
            model = null,
        )

        val outcome = runSuspend {
            consumer(policy = storagePolicy(), capability = capability, source = source).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.CAPABILITY_UNKNOWN,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
    }

    @Test
    fun shouldNotWait_whenSessionDoesNotAdvertiseEvents() {
        val source = FakeSource()
        val capability = GphotoEventSessionCapability(
            eventChannelAvailable = false,
            objectCapability = GphotoEventObjectCapability.STORAGE_ONLY,
        )

        val outcome = runSuspend {
            consumer(policy = storagePolicy(), capability = capability, source = source).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.EVENT_CHANNEL_UNAVAILABLE,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
    }

    @Test
    fun shouldNotWait_whenTransientCapableButHandoffIsNotPermitted() {
        val source = FakeSource()
        val handoff = FakeHandoff()

        val outcome = runSuspend {
            consumer(
                policy = storagePolicy(allowTransientHandoff = false),
                capability = transientCapability(),
                source = source,
                handoff = handoff,
            ).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.TRANSIENT_HANDOFF_NOT_PERMITTED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
        assertEquals(0, handoff.readyChecks)
    }

    @Test
    fun shouldNotWait_whenTransientCapableButStagingIsNotReady() {
        val source = FakeSource()
        val handoff = FakeHandoff(ready = false)

        val outcome = runSuspend {
            consumer(
                policy = storagePolicy(),
                capability = transientCapability(),
                source = source,
                handoff = handoff,
            ).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.STAGING_NOT_READY,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
        assertEquals(1, handoff.readyChecks)
    }

    @Test
    fun shouldWait_whenTransientCapableAndStagingIsReady() {
        val source = FakeSource().apply {
            enqueue { envelope(type = GphotoEventType.TIMEOUT, scope = GphotoObjectScope.NONE) }
        }
        val handoff = FakeHandoff()

        val outcome = runSuspend {
            consumer(
                policy = storagePolicy(),
                capability = transientCapability(),
                source = source,
                handoff = handoff,
            ).consumeNext()
        }

        assertOutcome<GphotoEventOutcome.Idle>(outcome)
        assertEquals(1, source.timeouts.size)
        assertEquals(1, handoff.readyChecks)
    }

    @Test
    fun shouldNotWait_whenSonyCardlessModeHasStorageOnlyCapability() {
        val source = FakeSource()

        val outcome = runSuspend {
            consumer(
                policy = cardlessPolicy(allowSonyCardlessEvents = true),
                capability = storageCapability(),
                source = source,
            ).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.CAPABILITY_MODE_MISMATCH,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
    }

    @Test
    fun shouldNotWait_whenCanonEosModeHasStorageOnlyCapability() {
        val source = FakeSource()

        val outcome = runSuspend {
            consumer(
                policy = eosPolicy(allowCanonEosPrepare = true),
                capability = storageCapability(),
                source = source,
            ).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.CAPABILITY_MODE_MISMATCH,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
    }

    @Test
    fun shouldDenyCanonEosPrepareMode_withoutExplicitPermission() {
        val source = FakeSource()

        val outcome = runSuspend {
            consumer(
                policy = eosPolicy(allowCanonEosPrepare = false),
                capability = transientCapability(),
                source = source,
            ).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.CANON_EOS_PREPARE_NOT_PERMITTED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
    }

    @Test
    fun shouldAllowCanonEosPrepare_whenExplicitlyPermitted() {
        val source = FakeSource().apply {
            enqueue { envelope(type = GphotoEventType.TIMEOUT, scope = GphotoObjectScope.NONE) }
        }

        val outcome = runSuspend {
            consumer(
                policy = eosPolicy(allowCanonEosPrepare = true),
                capability = transientCapability(),
                source = source,
            ).consumeNext()
        }

        assertOutcome<GphotoEventOutcome.Idle>(outcome)
        assertEquals(1, source.timeouts.size)
    }

    @Test
    fun shouldDenySonyCardlessMode_withoutExplicitPermission() {
        val source = FakeSource()

        val outcome = runSuspend {
            consumer(
                policy = cardlessPolicy(allowSonyCardlessEvents = false),
                capability = transientCapability(),
                source = source,
            ).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.SONY_CARDLESS_NOT_PERMITTED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
    }

    @Test
    fun shouldKeepWaitAndStageInOneLeaseLock_andIngestOutsideIt() {
        val lease = FakeLease()
        val log = mutableListOf<String>()
        val source = FakeSource(log = log, lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    name = "capt_IMG_0001.ARW",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(log = log, lease = lease)
        val ingest = FakeIngest(log = log, lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        val staged = assertOutcome<GphotoEventOutcome.TransientStaged>(
            runSuspend { consumer.consumeNext() },
        )

        assertEquals(listOf("await", "stage", "ingest"), log)
        assertEquals(1, source.observedLockDepth)
        assertEquals(1, handoff.observedLockDepth)
        assertEquals(0, ingest.observedLockDepth)
        assertEquals(1, lease.lockEntries)
        assertEquals(1L, staged.sequence)
        assertTrue(staged.hadIdentityToken)
        assertEquals(STAGED_FILE, staged.stagingFile)
        assertEquals(1, handoff.items.size)
        assertEquals("/", handoff.items.single().event.folder)
    }

    @Test
    fun shouldNotHoldTheLeaseMonitor_whileIngestRuns() {
        val lease = FakeLease()
        val ingestEntered = CountDownLatch(1)
        val releaseIngest = CountDownLatch(1)
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(lease = lease)
        val ingest = FakeIngest(
            lease = lease,
            block = {
                ingestEntered.countDown()
                releaseIngest.await(5, TimeUnit.SECONDS)
            },
        )
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        val worker = thread { runSuspend { consumer.consumeNext() } }
        assertTrue("ingest did not start", ingestEntered.await(5, TimeUnit.SECONDS))
        assertTrue("lease monitor was held across ingest", lease.tryLockNow())

        releaseIngest.countDown()
        worker.join(5_000)
        assertFalse("consumeNext did not finish", worker.isAlive)
    }

    @Test
    fun shouldRejectAConcurrentConsumeWithBusy_andNotTouchSourceOrCallbacks() {
        val lease = FakeLease()
        val ingestEntered = CountDownLatch(1)
        val releaseIngest = CountDownLatch(1)
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
            enqueue { envelope(type = GphotoEventType.TIMEOUT, scope = GphotoObjectScope.NONE) }
        }
        val handoff = FakeHandoff(lease = lease)
        val ingest = FakeIngest(
            lease = lease,
            block = {
                ingestEntered.countDown()
                releaseIngest.await(5, TimeUnit.SECONDS)
            },
        )
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        val worker = thread { runSuspend { consumer.consumeNext() } }
        assertTrue("ingest did not start", ingestEntered.await(5, TimeUnit.SECONDS))
        assertTrue(consumer.status.running)

        val busy = runSuspend { consumer.consumeNext() }

        assertEquals(GphotoEventOutcome.Busy(GENERATION), busy)
        assertEquals(1, source.timeouts.size)
        assertEquals(1, handoff.items.size)
        assertEquals(1, ingest.files.size)

        releaseIngest.countDown()
        worker.join(5_000)
        assertFalse(consumer.status.running)

        val idle = runSuspend { consumer.consumeNext() }
        assertOutcome<GphotoEventOutcome.Idle>(idle)
        assertEquals(2, source.timeouts.size)
    }

    @Test
    fun shouldPreserveTransientAndNotIngest_whenStopArrivesDuringWait() {
        val lease = FakeLease()
        val consumerRef = AtomicReference<GphotoEventConsumer>()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                consumerRef.get().stop()
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(lease = lease)
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )
        consumerRef.set(consumer)

        val outcome = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.CONSUMER_STOPPED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertEquals(1, handoff.items.size)
        assertTrue(ingest.files.isEmpty())
        assertEquals(STAGED_FILE, consumer.status.retainedStagingFile)
        assertTrue(consumer.status.completeFileRetained)
        assertNull(consumer.status.pendingTransient)
        assertFalse(consumer.status.running)
    }

    @Test
    fun shouldNotDispatchStorageSink_whenStopArrivesDuringWait() {
        val lease = FakeLease()
        val consumerRef = AtomicReference<GphotoEventConsumer>()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                consumerRef.get().stop()
                envelope(identity = GphotoEventIdentity.Persistent("storage:1:0x10"))
            }
        }
        val sink = FakeSink(lease = lease)
        val consumer = consumer(policy = storagePolicy(), source = source, lease = lease, sink = sink)
        consumerRef.set(consumer)

        val outcome = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.CONSUMER_STOPPED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(sink.candidates.isEmpty())
    }

    @Test
    fun shouldNotIngest_whenStopArrivesDuringStage() {
        val lease = FakeLease()
        val consumerRef = AtomicReference<GphotoEventConsumer>()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            lease = lease,
            onStage = { consumerRef.get().stop() },
        )
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )
        consumerRef.set(consumer)

        val outcome = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.CONSUMER_STOPPED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertEquals(1, handoff.items.size)
        assertTrue(ingest.files.isEmpty())
        assertEquals(STAGED_FILE, consumer.status.retainedStagingFile)
        assertTrue(consumer.status.completeFileRetained)
    }

    @Test
    fun shouldNotRepeatIngest_whenStopArrivesDuringIngest() {
        val lease = FakeLease()
        val ingestEntered = CountDownLatch(1)
        val releaseIngest = CountDownLatch(1)
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val ingest = FakeIngest(
            lease = lease,
            block = {
                ingestEntered.countDown()
                releaseIngest.await(5, TimeUnit.SECONDS)
            },
        )
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = FakeHandoff(lease = lease),
            ingest = ingest,
        )
        val result = AtomicReference<GphotoEventOutcome>()

        val worker = thread { result.set(runSuspend { consumer.consumeNext() }) }
        assertTrue("ingest did not start", ingestEntered.await(5, TimeUnit.SECONDS))
        consumer.stop()
        releaseIngest.countDown()
        worker.join(5_000)

        assertFalse("worker did not finish", worker.isAlive)
        assertOutcome<GphotoEventOutcome.Stopped>(result.get())
        assertEquals(1, ingest.files.size)
        assertNull(consumer.status.retainedStagingFile)

        val next = runSuspend { consumer.consumeNext() }
        assertEquals(
            GphotoEventStopReason.CONSUMER_STOPPED,
            assertOutcome<GphotoEventOutcome.Stopped>(next).reason,
        )
        assertEquals(1, ingest.files.size)
    }

    @Test
    fun shouldRetryACompleteRetainedFileThroughIngest_withoutWaitOrStream() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(lease = lease)
        val ingest = FakeIngest(lease = lease, accepted = false)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        assertOutcome<GphotoEventOutcome.TransientStagingFailed>(runSuspend { consumer.consumeNext() })
        assertTrue(consumer.status.completeFileRetained)

        ingest.accepted = true
        val retried = assertOutcome<GphotoEventOutcome.TransientStaged>(
            runSuspend { consumer.retryRetainedTransient() },
        )

        assertEquals(1, source.timeouts.size)
        assertEquals(1, handoff.items.size)
        assertEquals(2, ingest.files.size)
        assertEquals(STAGED_FILE, retried.stagingFile)
        assertNull(consumer.status.retainedStagingFile)
    }

    @Test
    fun shouldRestageAPartialRetainedFileToANewAttempt_withoutWait() {
        val lease = FakeLease()
        val partial = tempFolder.newFile("event-partial.bin")
        val retriedFile = tempFolder.newFile("event-retried.bin")
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            lease = lease,
            target = partial,
            result = GphotoTransientStageResult.Failed(
                stagingFile = partial,
                completeFileRetained = false,
                reason = "partial",
            ),
        )
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        assertOutcome<GphotoEventOutcome.TransientStagingFailed>(runSuspend { consumer.consumeNext() })
        assertFalse(consumer.status.completeFileRetained)
        assertEquals(0, consumer.status.retainedTransientItem?.attempt)

        handoff.target = retriedFile
        handoff.result = GphotoTransientStageResult.Staged(retriedFile)
        val retried = assertOutcome<GphotoEventOutcome.TransientStaged>(
            runSuspend { consumer.retryRetainedTransient() },
        )

        assertEquals(1, source.timeouts.size)
        assertEquals(2, handoff.items.size)
        assertEquals(1, handoff.items[1].attempt)
        assertEquals(retriedFile, retried.stagingFile)
        assertEquals(1, ingest.files.size)
    }

    @Test
    fun shouldReportNothingToRetry_whenNoTransientIsRetained() {
        val consumer = consumer(policy = storagePolicy(), source = FakeSource())

        val outcome = runSuspend { consumer.retryRetainedTransient() }

        assertEquals(
            GphotoEventStopReason.NOTHING_TO_RETRY,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
    }

    @Test
    fun shouldNotSwallowStageCancellation_andRetainTheKnownTarget() {
        val lease = FakeLease()
        val target = tempFolder.newFile("event-cancel-target.bin")
        target.parentFile?.mkdirs()
        target.writeBytes(byteArrayOf(1))
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            lease = lease,
            target = target,
            onStage = { throw CancellationException("stage cancelled") },
        )
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = FakeIngest(lease = lease),
        )

        val cancelled = assertThrows(CancellationException::class.java) {
            runSuspend { consumer.consumeNext() }
        }

        assertEquals("stage cancelled", cancelled.message)
        assertEquals(target, consumer.status.retainedStagingFile)
        assertFalse(consumer.status.completeFileRetained)
        assertNotNull(consumer.status.retainedTransientItem)
        assertEquals(1, handoff.items.size)
        assertEquals(1, source.timeouts.size)
        assertFalse(consumer.status.running)
        target.delete()
    }

    @Test
    fun shouldRetainKnownTargetAndNotIngest_whenStageThrows() {
        val lease = FakeLease()
        val target = tempFolder.newFile("event-throw-target.bin")
        target.parentFile?.mkdirs()
        target.writeBytes(byteArrayOf(1))
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            lease = lease,
            target = target,
            onStage = { throw IllegalStateException("stream exploded") },
        )
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        val outcome = assertOutcome<GphotoEventOutcome.TransientStagingFailed>(
            runSuspend { consumer.consumeNext() },
        )

        assertEquals(target, outcome.stagingFile)
        assertFalse(outcome.completeFileRetained)
        assertEquals(target, consumer.status.retainedStagingFile)
        assertFalse(consumer.status.completeFileRetained)
        assertTrue(ingest.files.isEmpty())
        assertEquals(1, source.timeouts.size)
        target.delete()
    }

    @Test
    fun shouldNotWaitAgain_whileARetainedItemExists() {
        val lease = FakeLease()
        val partial = tempFolder.newFile("event-pending-retained.bin")
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            lease = lease,
            target = partial,
            result = GphotoTransientStageResult.Failed(
                stagingFile = partial,
                completeFileRetained = false,
                reason = "partial",
            ),
        )
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
        )

        assertOutcome<GphotoEventOutcome.TransientStagingFailed>(runSuspend { consumer.consumeNext() })

        handoff.ready = false
        assertOutcome<GphotoEventOutcome.TransientRetained>(
            runSuspend { consumer.retryRetainedTransient() },
        )
        val pending = assertOutcome<GphotoEventOutcome.TransientRetained>(
            runSuspend { consumer.consumeNext() },
        )

        assertEquals(1, source.timeouts.size)
        assertEquals(1, pending.sequence)
    }

    @Test
    fun shouldStopWithoutCallingSource_whenTheLeaseIsInactive() {
        val source = FakeSource()
        val lease = FakeLease(active = false)

        val outcome = runSuspend {
            consumer(policy = storagePolicy(), source = source, lease = lease).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.STALE_GENERATION,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
        assertEquals(0, lease.lockEntries)
    }

    @Test
    fun shouldNotStageOrIngest_whenTheLeaseClosesDuringTheWait() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                lease.active = false
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(lease = lease)
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        val outcome = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.STALE_GENERATION,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(handoff.items.isEmpty())
        assertTrue(ingest.files.isEmpty())
    }

    @Test
    fun shouldTreatSessionInactiveErrorAsStale_notAsAFailure() {
        val source = FakeSource().apply {
            enqueue {
                throw GphotoEventException(GphotoEventChannel.SESSION_INACTIVE, "camera session closed")
            }
        }

        val outcome = runSuspend {
            consumer(policy = storagePolicy(), source = source).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.STALE_GENERATION,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
    }

    @Test
    fun shouldRetainTheItemAndRetryOnlyStaging_whenStagingBecomesNotReadyAfterTheWait() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    name = "capt_IMG_0001.ARW",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            result = GphotoTransientStageResult.NotReady,
            lease = lease,
        )
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        val pending = assertOutcome<GphotoEventOutcome.TransientStagePending>(
            runSuspend { consumer.consumeNext() },
        )
        assertEquals(1L, pending.sequence)
        assertEquals(1, source.timeouts.size)
        assertTrue(ingest.files.isEmpty())
        assertEquals(STAGED_FILE, consumer.status.pendingStagingTarget)

        handoff.result = GphotoTransientStageResult.Staged(STAGED_FILE)
        val staged = assertOutcome<GphotoEventOutcome.TransientStaged>(
            runSuspend { consumer.consumeNext() },
        )

        assertEquals(1L, staged.sequence)
        assertEquals(1, source.timeouts.size)
        assertEquals(2, handoff.items.size)
        assertSame(handoff.items[0], handoff.items[1])
        assertEquals(listOf(STAGED_FILE), ingest.files)
    }

    @Test
    fun shouldParkTheItem_whenStagingBecomesNotReadyAfterTheWait() {
        val lease = FakeLease()
        val handoff = FakeHandoff(lease = lease)
        val source = FakeSource(lease = lease).apply {
            enqueue {
                handoff.ready = false
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        val pending = assertOutcome<GphotoEventOutcome.TransientStagePending>(
            runSuspend { consumer.consumeNext() },
        )
        assertEquals(1L, pending.sequence)
        assertEquals(1, source.timeouts.size)
        assertTrue(handoff.items.isEmpty())
        assertTrue(ingest.files.isEmpty())
        assertEquals(STAGED_FILE, consumer.status.pendingStagingTarget)

        handoff.ready = true
        val staged = assertOutcome<GphotoEventOutcome.TransientStaged>(
            runSuspend { consumer.consumeNext() },
        )

        assertEquals(1L, staged.sequence)
        assertEquals(1, source.timeouts.size)
        assertEquals(1, handoff.items.size)
        assertEquals(1, ingest.files.size)
    }

    @Test
    fun shouldKeepPending_whenStagingIsStillNotReady_andNeverWaitAgain() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            result = GphotoTransientStageResult.NotReady,
            lease = lease,
        )
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        assertOutcome<GphotoEventOutcome.TransientStagePending>(runSuspend { consumer.consumeNext() })
        val second = assertOutcome<GphotoEventOutcome.TransientStagePending>(
            runSuspend { consumer.consumeNext() },
        )

        assertEquals(1L, second.sequence)
        assertEquals(1, source.timeouts.size)
        assertEquals(2, handoff.items.size)
        assertSame(handoff.items[0], handoff.items[1])
        assertTrue(ingest.files.isEmpty())
    }

    @Test
    fun shouldRetainACompleteFileAndStopBeforeRethrowing_whenIngestIsCancelled() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(lease = lease)
        val ingest = FakeIngest(lease = lease, cancellation = true)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        val cancelled = assertThrows(CancellationException::class.java) {
            runSuspend { consumer.consumeNext() }
        }

        assertEquals("ingest cancelled", cancelled.message)
        assertEquals(STAGED_FILE, consumer.status.retainedStagingFile)
        assertSame(handoff.items.single(), consumer.status.retainedTransientItem)
        assertEquals(1, source.timeouts.size)

        val stopped = runSuspend { consumer.consumeNext() }
        assertEquals(
            GphotoEventStopReason.INGEST_CANCELLED,
            assertOutcome<GphotoEventOutcome.Stopped>(stopped).reason,
        )
        assertEquals(1, source.timeouts.size)
    }

    @Test
    fun shouldRejectASecondConsumerForTheSameLease() {
        val lease = FakeLease()
        val first = consumer(policy = storagePolicy(), source = FakeSource(), lease = lease)

        assertThrows(IllegalStateException::class.java) {
            consumer(policy = storagePolicy(), source = FakeSource(), lease = lease)
        }
        assertTrue(first.generation > 0)
    }

    @Test
    fun shouldRetryPendingTransientAfterStop_whenWaitReturnedNotReady() {
        val lease = FakeLease()
        val consumerRef = AtomicReference<GphotoEventConsumer>()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                consumerRef.get().stop()
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    name = "capt_IMG_0001.ARW",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            result = GphotoTransientStageResult.NotReady,
            lease = lease,
        )
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )
        consumerRef.set(consumer)

        val stopped = assertOutcome<GphotoEventOutcome.Stopped>(
            runSuspend { consumer.consumeNext() },
        )
        assertEquals(GphotoEventStopReason.CONSUMER_STOPPED, stopped.reason)
        assertEquals(1L, consumer.status.pendingTransient?.sequence)
        assertEquals(1, source.timeouts.size)

        handoff.result = GphotoTransientStageResult.Staged(STAGED_FILE)
        val staged = assertOutcome<GphotoEventOutcome.TransientStaged>(
            runSuspend { consumer.retryRetainedTransient() },
        )

        assertEquals(1L, staged.sequence)
        assertEquals(1, source.timeouts.size)
        assertNull(consumer.status.pendingTransient)
        assertEquals(listOf(STAGED_FILE), ingest.files)
    }

    @Test
    fun shouldRetryExistingPendingAfterStop_withoutAnotherWait() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            result = GphotoTransientStageResult.NotReady,
            lease = lease,
        )
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )

        assertOutcome<GphotoEventOutcome.TransientStagePending>(
            runSuspend { consumer.consumeNext() },
        )
        consumer.stop()
        handoff.result = GphotoTransientStageResult.Staged(STAGED_FILE)

        val staged = assertOutcome<GphotoEventOutcome.TransientStaged>(
            runSuspend { consumer.retryRetainedTransient() },
        )

        assertEquals(1L, staged.sequence)
        assertEquals(1, source.timeouts.size)
        assertNull(consumer.status.pendingTransient)
        assertEquals(listOf(STAGED_FILE), ingest.files)
    }

    @Test
    fun shouldKeepPendingAndReportIt_whenPendingRetryIsStillNotReadyAfterStop() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            result = GphotoTransientStageResult.NotReady,
            lease = lease,
        )
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = FakeIngest(lease = lease),
        )

        assertOutcome<GphotoEventOutcome.TransientStagePending>(
            runSuspend { consumer.consumeNext() },
        )
        consumer.stop()

        val pending = assertOutcome<GphotoEventOutcome.TransientStagePending>(
            runSuspend { consumer.retryRetainedTransient() },
        )

        assertEquals(1L, pending.sequence)
        assertEquals(1, source.timeouts.size)
        assertEquals(1L, consumer.status.pendingTransient?.sequence)
        assertTrue(consumer.status.pendingStagingTarget != null)
    }

    @Test
    fun shouldKeepPendingAndNotReadVfs_whenTheSessionIsGoneDuringPendingRetry() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val handoff = FakeHandoff(
            result = GphotoTransientStageResult.NotReady,
            lease = lease,
        )
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = FakeIngest(lease = lease),
        )

        assertOutcome<GphotoEventOutcome.TransientStagePending>(
            runSuspend { consumer.consumeNext() },
        )
        val stagesBefore = handoff.items.size
        lease.active = false

        val stopped = assertOutcome<GphotoEventOutcome.Stopped>(
            runSuspend { consumer.retryRetainedTransient() },
        )

        assertEquals(GphotoEventStopReason.STALE_GENERATION, stopped.reason)
        assertEquals(1L, consumer.status.pendingTransient?.sequence)
        assertEquals(stagesBefore, handoff.items.size)
    }

    @Test
    fun shouldPreserveCompleteFile_whenStopArrivesDuringPendingRetry() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease).apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("sony:1"),
                )
            }
        }
        val consumerRef = AtomicReference<GphotoEventConsumer>()
        val handoff = FakeHandoff(
            result = GphotoTransientStageResult.NotReady,
            lease = lease,
        )
        val ingest = FakeIngest(lease = lease)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            lease = lease,
            handoff = handoff,
            ingest = ingest,
        )
        consumerRef.set(consumer)

        assertOutcome<GphotoEventOutcome.TransientStagePending>(
            runSuspend { consumer.consumeNext() },
        )
        handoff.result = GphotoTransientStageResult.Staged(STAGED_FILE)
        handoff.onStage = { consumerRef.get().stop() }

        val stopped = assertOutcome<GphotoEventOutcome.Stopped>(
            runSuspend { consumer.retryRetainedTransient() },
        )

        assertEquals(GphotoEventStopReason.CONSUMER_STOPPED, stopped.reason)
        assertNull(consumer.status.pendingTransient)
        assertEquals(STAGED_FILE, consumer.status.retainedStagingFile)
        assertTrue(consumer.status.completeFileRetained)
        assertTrue(ingest.files.isEmpty())
        assertEquals(1, source.timeouts.size)
    }

    @Test
    fun shouldStop_whenTransientStagingFails_andNeverWaitAgain() {
        val source = FakeSource()
        val handoff = FakeHandoff(
            result = GphotoTransientStageResult.Failed(
                stagingFile = STAGED_FILE,
                completeFileRetained = true,
                reason = "ingest rejected the complete file",
            ),
        )
        val ingest = FakeIngest()
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            handoff = handoff,
            ingest = ingest,
        )
        source.enqueue {
            envelope(scope = GphotoObjectScope.TRANSIENT, folder = "/", identity = GphotoEventIdentity.Transient("a"))
        }
        source.enqueue { envelope(type = GphotoEventType.TIMEOUT, scope = GphotoObjectScope.NONE) }

        val first = assertOutcome<GphotoEventOutcome.TransientStagingFailed>(
            runSuspend { consumer.consumeNext() },
        )
        val second = runSuspend { consumer.consumeNext() }

        assertEquals(1L, first.sequence)
        assertEquals(STAGED_FILE, first.stagingFile)
        assertTrue(first.completeFileRetained)
        assertEquals("ingest rejected the complete file", first.reason)
        assertEquals(STAGED_FILE, consumer.status.retainedStagingFile)
        assertEquals(
            GphotoEventStopReason.TRANSIENT_HANDOFF_FAILED,
            assertOutcome<GphotoEventOutcome.Stopped>(second).reason,
        )
        assertEquals(1, handoff.items.size)
        assertTrue(ingest.files.isEmpty())
        assertEquals(1, source.timeouts.size)
    }

    @Test
    fun shouldStop_whenIngestRejectsTheCompleteFile_andKeepTheFile() {
        val source = FakeSource().apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient("a"),
                )
            }
        }
        val ingest = FakeIngest(accepted = false)
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            handoff = FakeHandoff(),
            ingest = ingest,
        )

        val outcome = assertOutcome<GphotoEventOutcome.TransientStagingFailed>(
            runSuspend { consumer.consumeNext() },
        )

        assertTrue(outcome.completeFileRetained)
        assertEquals(STAGED_FILE, outcome.stagingFile)
        assertEquals(listOf(STAGED_FILE), ingest.files)
        assertEquals(STAGED_FILE, consumer.status.retainedStagingFile)
    }

    @Test
    fun shouldStopAfterWait_whenStorageOnlyCapabilityUnexpectedlyEmitsTransient() {
        val source = FakeSource()
        val handoff = FakeHandoff()
        val consumer = consumer(
            policy = storagePolicy(allowTransientHandoff = false),
            capability = storageCapability(),
            source = source,
            handoff = handoff,
        )
        source.enqueue {
            envelope(scope = GphotoObjectScope.TRANSIENT, folder = "/", identity = GphotoEventIdentity.Transient("a"))
        }

        val outcome = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.TRANSIENT_HANDOFF_NOT_PERMITTED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(handoff.items.isEmpty())
        assertEquals(1, source.timeouts.size)
    }

    @Test
    fun shouldStageSameNameTransientEvents_whenTheirTokensDiffer() {
        val source = FakeSource()
        val handoff = FakeHandoff()
        val ingest = FakeIngest()
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            handoff = handoff,
            ingest = ingest,
        )
        repeat(2) { token ->
            source.enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    name = "capt_IMG_0001.JPG",
                    identity = GphotoEventIdentity.Transient("capture-$token"),
                )
            }
        }

        val first = assertOutcome<GphotoEventOutcome.TransientStaged>(runSuspend { consumer.consumeNext() })
        val second = assertOutcome<GphotoEventOutcome.TransientStaged>(runSuspend { consumer.consumeNext() })

        assertEquals(1L, first.sequence)
        assertEquals(2L, second.sequence)
        assertEquals(2, handoff.items.size)
        assertEquals("capture-0", handoff.items[0].identityToken)
        assertEquals("capture-1", handoff.items[1].identityToken)
        assertEquals(2, ingest.files.size)
    }

    @Test
    fun shouldSuppressDuplicateTransient_whenTheSameTokenRepeats() {
        val source = FakeSource()
        val handoff = FakeHandoff()
        val ingest = FakeIngest()
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            handoff = handoff,
            ingest = ingest,
        )
        repeat(2) {
            source.enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    name = "capt_IMG_0001.JPG",
                    identity = GphotoEventIdentity.Transient("same-capture"),
                )
            }
        }

        assertOutcome<GphotoEventOutcome.TransientStaged>(runSuspend { consumer.consumeNext() })
        val duplicate = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventOutcome.DuplicateSuppressed(GENERATION, GphotoObjectScope.TRANSIENT),
            duplicate,
        )
        assertEquals(1, handoff.items.size)
        assertEquals(1, ingest.files.size)
    }

    @Test
    fun shouldNeverDedupeTransientWithoutToken_whenTheSameNameRepeats() {
        val source = FakeSource()
        val handoff = FakeHandoff()
        val ingest = FakeIngest()
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            handoff = handoff,
            ingest = ingest,
        )
        repeat(2) {
            source.enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    name = "capt_IMG_0001.JPG",
                    identity = GphotoEventIdentity.Transient(null),
                )
            }
        }

        val first = assertOutcome<GphotoEventOutcome.TransientStaged>(runSuspend { consumer.consumeNext() })
        val second = assertOutcome<GphotoEventOutcome.TransientStaged>(runSuspend { consumer.consumeNext() })

        assertEquals(1L, first.sequence)
        assertEquals(2L, second.sequence)
        assertEquals(2, handoff.items.size)
        assertEquals(2, ingest.files.size)
        assertFalse(first.hadIdentityToken)
    }

    @Test
    fun shouldNeverDedupeTransientUnknownIdentityByPath() {
        val source = FakeSource()
        val handoff = FakeHandoff()
        val ingest = FakeIngest()
        val consumer = consumer(
            policy = storagePolicy(),
            capability = transientCapability(),
            source = source,
            handoff = handoff,
            ingest = ingest,
        )
        repeat(2) {
            source.enqueue {
                envelope(scope = GphotoObjectScope.TRANSIENT, folder = "/", name = "capt_IMG.JPG")
            }
        }

        assertOutcome<GphotoEventOutcome.TransientStaged>(runSuspend { consumer.consumeNext() })
        assertOutcome<GphotoEventOutcome.TransientStaged>(runSuspend { consumer.consumeNext() })

        assertEquals(2, handoff.items.size)
        assertEquals(2, ingest.files.size)
    }

    @Test
    fun shouldDedupeStorageOnlyByPersistentToken_andSubmitOutsideTheLock() {
        val lease = FakeLease()
        val source = FakeSource(lease = lease)
        val sink = FakeSink(lease = lease)
        val consumer = consumer(policy = storagePolicy(), source = source, lease = lease, sink = sink)
        repeat(2) {
            source.enqueue {
                envelope(identity = GphotoEventIdentity.Persistent("storage:00010001:0x1234"))
            }
        }

        val first = assertOutcome<GphotoEventOutcome.StorageCandidateSubmitted>(runSuspend { consumer.consumeNext() })
        val second = runSuspend { consumer.consumeNext() }

        assertTrue(first.persistentIdentityConfirmed)
        assertEquals(GphotoEventOutcome.DuplicateSuppressed(GENERATION, GphotoObjectScope.STORAGE), second)
        assertEquals(1, sink.candidates.size)
        assertEquals(0, sink.observedLockDepth)
    }

    @Test
    fun shouldSubmitEveryStorageEventWithoutPersistentIdentity_andNeverUsePathAsProof() {
        val source = FakeSource()
        val sink = FakeSink()
        val consumer = consumer(policy = storagePolicy(), source = source, sink = sink)
        repeat(2) {
            source.enqueue { envelope(identity = GphotoEventIdentity.Unknown) }
        }

        val first = assertOutcome<GphotoEventOutcome.StorageCandidateSubmitted>(runSuspend { consumer.consumeNext() })
        val second = assertOutcome<GphotoEventOutcome.StorageCandidateSubmitted>(runSuspend { consumer.consumeNext() })

        assertFalse(first.persistentIdentityConfirmed)
        assertFalse(second.persistentIdentityConfirmed)
        assertEquals(1L, first.sequence)
        assertEquals(2L, second.sequence)
        assertEquals(2, sink.candidates.size)
        assertEquals(GphotoEventIdentity.Unknown, sink.candidates[0].identity)
    }

    @Test
    fun shouldStop_whenTransientEventCarriesPersistentIdentity() {
        val source = FakeSource().apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Persistent("storage:1:0x10"),
                )
            }
        }
        val handoff = FakeHandoff()

        val outcome = runSuspend {
            consumer(
                policy = storagePolicy(),
                capability = transientCapability(),
                source = source,
                handoff = handoff,
            ).consumeNext()
        }

        assertEquals(
            GphotoEventStopReason.IDENTITY_SCOPE_MISMATCH,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(handoff.items.isEmpty())
    }

    @Test
    fun shouldStop_whenStorageEventCarriesTransientIdentity() {
        val source = FakeSource().apply {
            enqueue { envelope(identity = GphotoEventIdentity.Transient("x")) }
        }
        val sink = FakeSink()

        val outcome = runSuspend { consumer(policy = storagePolicy(), source = source, sink = sink).consumeNext() }

        assertEquals(
            GphotoEventStopReason.IDENTITY_SCOPE_MISMATCH,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(sink.candidates.isEmpty())
    }

    @Test
    fun shouldStop_whenIdentityTokenIsBlank() {
        val storageSource = FakeSource().apply {
            enqueue { envelope(identity = GphotoEventIdentity.Persistent("  ")) }
        }
        val storageOutcome = runSuspend {
            consumer(policy = storagePolicy(), source = storageSource).consumeNext()
        }
        assertEquals(
            GphotoEventStopReason.IDENTITY_INVALID,
            assertOutcome<GphotoEventOutcome.Stopped>(storageOutcome).reason,
        )

        val transientSource = FakeSource().apply {
            enqueue {
                envelope(
                    scope = GphotoObjectScope.TRANSIENT,
                    folder = "/",
                    identity = GphotoEventIdentity.Transient(""),
                )
            }
        }
        val transientOutcome = runSuspend {
            consumer(
                policy = storagePolicy(),
                capability = transientCapability(),
                source = transientSource,
            ).consumeNext()
        }
        assertEquals(
            GphotoEventStopReason.IDENTITY_INVALID,
            assertOutcome<GphotoEventOutcome.Stopped>(transientOutcome).reason,
        )
    }

    @Test
    fun shouldFallbackToPollingAtThreshold_forStorageMode() {
        val source = FakeSource()
        val consumer = consumer(
            policy = storagePolicy(failureThreshold = 2, allowObjectListFallback = true),
            source = source,
        )
        repeat(3) { source.enqueue { throw GphotoEventException(-7, "I/O problem") } }

        val first = assertOutcome<GphotoEventOutcome.Failure>(runSuspend { consumer.consumeNext() })
        val second = assertOutcome<GphotoEventOutcome.FallbackToPolling>(runSuspend { consumer.consumeNext() })
        val third = runSuspend { consumer.consumeNext() }

        assertEquals(1, first.consecutiveFailures)
        assertEquals(-7, first.code)
        assertEquals(2, second.consecutiveFailures)
        assertEquals(-7, second.code)
        assertEquals(GphotoEventStopReason.DEGRADED_TO_POLLING, assertOutcome<GphotoEventOutcome.Stopped>(third).reason)
        assertEquals(2, source.timeouts.size)
    }

    @Test
    fun shouldStopWithoutPolling_whenSonyCardlessReachesTheThreshold() {
        val source = FakeSource()
        val consumer = consumer(
            policy = cardlessPolicy(allowSonyCardlessEvents = true, failureThreshold = 2),
            capability = transientCapability(),
            source = source,
        )
        repeat(2) { source.enqueue { throw GphotoEventException(-7, "I/O problem") } }

        assertOutcome<GphotoEventOutcome.Failure>(runSuspend { consumer.consumeNext() })
        val stopped = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.CARDLESS_MODE_REQUIRES_EVENTS,
            assertOutcome<GphotoEventOutcome.Stopped>(stopped).reason,
        )
        assertEquals(2, source.timeouts.size)
    }

    @Test
    fun shouldStopWithoutFallback_whenObjectListFallbackIsDisabled() {
        val source = FakeSource()
        val consumer = consumer(
            policy = storagePolicy(failureThreshold = 2, allowObjectListFallback = false),
            source = source,
        )
        repeat(2) { source.enqueue { throw GphotoEventException(-7, "I/O problem") } }

        assertOutcome<GphotoEventOutcome.Failure>(runSuspend { consumer.consumeNext() })
        val stopped = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.EVENT_CHANNEL_UNAVAILABLE,
            assertOutcome<GphotoEventOutcome.Stopped>(stopped).reason,
        )
    }

    @Test
    fun shouldResetFailureStreak_afterASuccessfulTimeout() {
        val source = FakeSource()
        val consumer = consumer(policy = storagePolicy(failureThreshold = 3), source = source)
        source.enqueue { throw GphotoEventException(-7, "one") }
        source.enqueue { throw GphotoEventException(-7, "two") }
        source.enqueue { envelope(type = GphotoEventType.TIMEOUT, scope = GphotoObjectScope.NONE) }
        source.enqueue { throw GphotoEventException(-7, "three") }

        val outcomes = (1..4).map { runSuspend { consumer.consumeNext() } }

        assertEquals(1, assertOutcome<GphotoEventOutcome.Failure>(outcomes[0]).consecutiveFailures)
        assertEquals(2, assertOutcome<GphotoEventOutcome.Failure>(outcomes[1]).consecutiveFailures)
        assertOutcome<GphotoEventOutcome.Idle>(outcomes[2])
        assertEquals(1, assertOutcome<GphotoEventOutcome.Failure>(outcomes[3]).consecutiveFailures)
    }

    @Test
    fun shouldStopStaleEnvelope_withoutCallingStageOrSink() {
        val source = FakeSource().apply {
            enqueue { envelope(generation = GENERATION + 1) }
        }
        val handoff = FakeHandoff()
        val ingest = FakeIngest()
        val sink = FakeSink()
        val consumer = consumer(
            policy = storagePolicy(),
            source = source,
            handoff = handoff,
            ingest = ingest,
            sink = sink,
        )

        val first = runSuspend { consumer.consumeNext() }
        val second = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.STALE_GENERATION,
            assertOutcome<GphotoEventOutcome.Stopped>(first).reason,
        )
        assertEquals(
            GphotoEventStopReason.STALE_GENERATION,
            assertOutcome<GphotoEventOutcome.Stopped>(second).reason,
        )
        assertTrue(handoff.items.isEmpty())
        assertTrue(ingest.files.isEmpty())
        assertTrue(sink.candidates.isEmpty())
        assertEquals(1, source.timeouts.size)
    }

    @Test
    fun shouldStopWithoutCallingSource_whenStopIsRequested() {
        val source = FakeSource()
        val consumer = consumer(policy = storagePolicy(), source = source)

        consumer.stop()
        val outcome = runSuspend { consumer.consumeNext() }

        assertEquals(
            GphotoEventStopReason.CONSUMER_STOPPED,
            assertOutcome<GphotoEventOutcome.Stopped>(outcome).reason,
        )
        assertTrue(source.timeouts.isEmpty())
    }

    @Test
    fun shouldIgnoreNonFileAddedEvents_withoutCallingCallbacks() {
        val source = FakeSource()
        val handoff = FakeHandoff()
        val ingest = FakeIngest()
        val sink = FakeSink()
        val consumer = consumer(
            policy = storagePolicy(),
            source = source,
            handoff = handoff,
            ingest = ingest,
            sink = sink,
        )
        val types = listOf(
            GphotoEventType.FILE_CHANGED,
            GphotoEventType.FOLDER_ADDED,
            GphotoEventType.CAPTURE_COMPLETE,
            GphotoEventType.UNKNOWN,
        )
        types.forEach { type ->
            source.enqueue {
                envelope(type = type, identity = GphotoEventIdentity.Persistent("ignored"))
            }
        }

        val outcomes = types.map { runSuspend { consumer.consumeNext() } }

        outcomes.forEachIndexed { index, outcome ->
            assertEquals(GphotoEventOutcome.Ignored(GENERATION, types[index]), outcome)
        }
        assertTrue(handoff.items.isEmpty())
        assertTrue(ingest.files.isEmpty())
        assertTrue(sink.candidates.isEmpty())
    }

    @Test
    fun shouldPassTheFinitePolicyTimeoutToTheSource() {
        val source = FakeSource().apply {
            enqueue { envelope(type = GphotoEventType.TIMEOUT, scope = GphotoObjectScope.NONE) }
        }

        runSuspend { consumer(policy = storagePolicy(timeoutMs = 321), source = source).consumeNext() }

        assertEquals(listOf(321), source.timeouts)
    }

    @Test
    fun shouldRejectInvalidPolicyLimits() {
        assertThrows(IllegalArgumentException::class.java) {
            GphotoEventPolicy(failureThreshold = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GphotoEventPolicy(timeoutMs = GphotoEventChannel.MAX_TIMEOUT_MS + 1)
        }
    }

    @Test
    fun shouldMapGenerationAndIdentityThroughTheLeasedSource() {
        val lease = FakeLease(
            generation = 42,
            frame = {
                "OK\ntype=file_added\nkind=storage\n" +
                    "folder_hex=${hex("/store_00010001/DCIM")}\n" +
                    "name_hex=${hex("IMG_0001.JPG")}\n"
            },
        )
        val channel = GphotoEventChannel.create(lease)
        val source = GphotoLeaseEventSource(channel, lease.generation)

        val envelope = source.awaitEvent(123)

        assertEquals(42, envelope.generation)
        assertEquals(GphotoEventIdentity.Unknown, envelope.identity)
        assertEquals("IMG_0001.JPG", envelope.event.name)
        assertEquals(listOf(123), lease.timeouts)
    }

    @Test
    fun shouldUseInjectedIdentityEvidenceInTheLeasedSource() {
        val lease = FakeLease(
            frame = {
                "OK\ntype=file_added\nkind=storage\n" +
                    "folder_hex=${hex("/store_00010001/DCIM")}\n" +
                    "name_hex=${hex("IMG_0001.JPG")}\n"
            },
        )
        val channel = GphotoEventChannel.create(lease)
        val source = GphotoLeaseEventSource(channel, lease.generation) { event ->
            if (event.objectScope == GphotoObjectScope.STORAGE) {
                GphotoEventIdentity.Persistent("storage:1:0x10")
            } else {
                GphotoEventIdentity.Unknown
            }
        }

        val envelope = source.awaitEvent(50)

        assertEquals(GphotoEventIdentity.Persistent("storage:1:0x10"), envelope.identity)
    }

    private inline fun <reified T : GphotoEventOutcome> assertOutcome(outcome: GphotoEventOutcome): T {
        assertTrue("expected ${T::class.simpleName}, got $outcome", outcome is T)
        return outcome as T
    }

    private fun <T> runSuspend(block: suspend () -> T): T {
        var slot: Result<T>? = null
        block.startCoroutine(
            object : Continuation<T> {
                override val context = EmptyCoroutineContext

                override fun resumeWith(result: Result<T>) {
                    slot = result
                }
            },
        )
        return checkNotNull(slot) { "test coroutine did not complete synchronously" }.getOrThrow()
    }

    private fun consumer(
        policy: GphotoEventPolicy,
        capability: GphotoEventSessionCapability = storageCapability(),
        source: GphotoEventSource,
        lease: FakeLease = FakeLease(),
        handoff: GphotoTransientHandoff = FakeHandoff(),
        ingest: GphotoTransientIngest = FakeIngest(),
        sink: GphotoStorageCandidateSink = FakeSink(),
    ): GphotoEventConsumer = GphotoEventConsumer.create(
        lease = lease,
        policy = policy,
        sessionCapability = capability,
        source = source,
        transientHandoff = handoff,
        transientIngest = ingest,
        storageSink = sink,
    )

    private fun storageCapability(): GphotoEventSessionCapability = GphotoEventSessionCapability(
        eventChannelAvailable = true,
        objectCapability = GphotoEventObjectCapability.STORAGE_ONLY,
        model = "Generic PTP",
    )

    private fun transientCapability(): GphotoEventSessionCapability = GphotoEventSessionCapability(
        eventChannelAvailable = true,
        objectCapability = GphotoEventObjectCapability.TRANSIENT_CAPABLE,
        model = "Sony PC Remote",
    )

    private fun unknownCapability(): GphotoEventSessionCapability = GphotoEventSessionCapability(
        eventChannelAvailable = true,
        objectCapability = GphotoEventObjectCapability.UNKNOWN,
    )

    private fun storagePolicy(
        allowTransientHandoff: Boolean = true,
        allowObjectListFallback: Boolean = true,
        failureThreshold: Int = 3,
        timeoutMs: Int = 250,
    ): GphotoEventPolicy = GphotoEventPolicy(
        allowEventChannel = true,
        mode = GphotoEventCameraMode.STORAGE,
        allowTransientHandoff = allowTransientHandoff,
        allowObjectListFallback = allowObjectListFallback,
        failureThreshold = failureThreshold,
        timeoutMs = timeoutMs,
    )

    private fun eosPolicy(
        allowCanonEosPrepare: Boolean,
        allowTransientHandoff: Boolean = true,
    ): GphotoEventPolicy = GphotoEventPolicy(
        allowEventChannel = true,
        mode = GphotoEventCameraMode.CANON_EOS_REMOTE,
        allowCanonEosPrepare = allowCanonEosPrepare,
        allowTransientHandoff = allowTransientHandoff,
    )

    private fun cardlessPolicy(
        allowSonyCardlessEvents: Boolean,
        allowTransientHandoff: Boolean = true,
        failureThreshold: Int = 3,
    ): GphotoEventPolicy = GphotoEventPolicy(
        allowEventChannel = true,
        mode = GphotoEventCameraMode.SONY_CARDLESS,
        allowSonyCardlessEvents = allowSonyCardlessEvents,
        allowTransientHandoff = allowTransientHandoff,
        failureThreshold = failureThreshold,
    )

    private fun envelope(
        type: GphotoEventType = GphotoEventType.FILE_ADDED,
        scope: GphotoObjectScope = GphotoObjectScope.STORAGE,
        folder: String = "/store_00010001/DCIM/100CANON",
        name: String = "IMG_0001.JPG",
        identity: GphotoEventIdentity = GphotoEventIdentity.Unknown,
        generation: Long = GENERATION,
    ): GphotoEventEnvelope = GphotoEventEnvelope(
        generation = generation,
        event = GphotoCameraEvent(
            type = type,
            objectScope = scope,
            folderBytes = folder.toByteArray(),
            nameBytes = name.toByteArray(),
            detailBytes = null,
        ),
        identity = identity,
    )

    private fun hex(value: String): String = buildString {
        value.toByteArray().forEach { byte ->
            val unsigned = byte.toInt() and 0xFF
            append(HEX_DIGITS[unsigned ushr 4])
            append(HEX_DIGITS[unsigned and 0x0F])
        }
    }

    private class FakeLease(
        override val generation: Long = GENERATION,
        @Volatile var active: Boolean = true,
        private val frame: () -> String = { "OK\ntype=timeout\n" },
    ) : GphotoEventLease {
        private val lock = ReentrantLock()
        private val claimed = AtomicBoolean(false)

        @Volatile
        var lockDepth = 0

        @Volatile
        var lockEntries = 0

        val timeouts = mutableListOf<Int>()

        override fun isActive(): Boolean = active

        override fun <T> withNativeLock(block: () -> T): T {
            lock.lock()
            lockEntries++
            lockDepth++
            try {
                return block()
            } finally {
                lockDepth--
                lock.unlock()
            }
        }

        override fun waitForEvent(timeoutMs: Int): String {
            timeouts += timeoutMs
            return frame()
        }

        override fun tryClaim(): Boolean = claimed.compareAndSet(false, true)

        fun tryLockNow(): Boolean = lock.tryLock().also { acquired ->
            if (acquired) lock.unlock()
        }
    }

    private class FakeSource(
        private val log: MutableList<String>? = null,
        private val lease: FakeLease? = null,
    ) : GphotoEventSource {
        val timeouts = mutableListOf<Int>()
        var observedLockDepth = -1
        private val responses = ArrayDeque<() -> GphotoEventEnvelope>()

        fun enqueue(response: () -> GphotoEventEnvelope) {
            responses.addLast(response)
        }

        override fun awaitEvent(timeoutMs: Int): GphotoEventEnvelope {
            log?.add("await")
            observedLockDepth = lease?.lockDepth ?: -1
            timeouts += timeoutMs
            if (responses.isEmpty()) {
                error("unexpected awaitEvent")
            }
            return responses.removeFirst().invoke()
        }
    }

    private class FakeHandoff(
        @Volatile var ready: Boolean = true,
        var target: File? = STAGED_FILE,
        var result: GphotoTransientStageResult = GphotoTransientStageResult.Staged(STAGED_FILE),
        var onStage: (() -> Unit)? = null,
        private val log: MutableList<String>? = null,
        private val lease: FakeLease? = null,
    ) : GphotoTransientHandoff {
        val items = mutableListOf<GphotoTransientItem>()
        val stagingFiles = mutableListOf<File>()
        var readyChecks = 0
        var observedLockDepth = -1

        override fun isReady(): Boolean {
            readyChecks++
            return ready
        }

        override fun stagingTarget(item: GphotoTransientItem): File? = target

        override fun stage(item: GphotoTransientItem, stagingFile: File): GphotoTransientStageResult {
            log?.add("stage")
            observedLockDepth = lease?.lockDepth ?: -1
            items += item
            stagingFiles += stagingFile
            onStage?.invoke()
            return result
        }
    }

    private class FakeIngest(
        var accepted: Boolean = true,
        var cancellation: Boolean = false,
        private val log: MutableList<String>? = null,
        private val lease: FakeLease? = null,
        private val block: (() -> Unit)? = null,
    ) : GphotoTransientIngest {
        val files = mutableListOf<File>()
        var observedLockDepth = -1

        override suspend fun ingest(stagingFile: File, item: GphotoTransientItem): Boolean {
            log?.add("ingest")
            observedLockDepth = lease?.lockDepth ?: -1
            files += stagingFile
            block?.invoke()
            if (cancellation) {
                throw CancellationException("ingest cancelled")
            }
            return accepted
        }
    }

    private class FakeSink(
        private val lease: FakeLease? = null,
    ) : GphotoStorageCandidateSink {
        val candidates = mutableListOf<GphotoStorageCandidate>()
        var observedLockDepth = -1

        override suspend fun submit(candidate: GphotoStorageCandidate) {
            observedLockDepth = lease?.lockDepth ?: -1
            candidates += candidate
        }
    }

    private companion object {
        const val GENERATION = 7L
        const val HEX_DIGITS = "0123456789abcdef"
        lateinit var STAGED_FILE: File
    }
}
