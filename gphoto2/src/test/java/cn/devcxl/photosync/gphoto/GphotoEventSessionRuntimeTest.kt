package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pins runtime-issued, session-unique leases: generation comes from the session, only one
 * lease/consumer is issued per session, a stale generation cannot enter native, and the
 * internal channel exposes no public bare-wait or public factory.
 */
class GphotoEventSessionRuntimeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val readyHandoff by lazy { ReadyHandoff(tempFolder.newFile("runtime-staged.bin")) }

    @Test
    fun shouldIssueOneLeaseWithASessionAllocatedGeneration() {
        val runtime = runtime(FakeEventNative("OK\ntype=timeout\n"))
        runtime.open()

        val session = runtime.startEventSessionForTest(
            policy = storagePolicy(),
            sessionCapability = storageCapability(),
            transientHandoff = readyHandoff,
            transientIngest = AcceptIngest,
            storageSink = DiscardSink,
        )

        assertTrue(session.generation > 0)
        assertThrows(IllegalStateException::class.java) {
            runtime.startEventSessionForTest(
                policy = storagePolicy(),
                sessionCapability = storageCapability(),
                transientHandoff = readyHandoff,
                transientIngest = AcceptIngest,
                storageSink = DiscardSink,
            )
        }
    }

    @Test
    fun shouldRejectTestEventSession_whenNoFakeEventNativeIsInjected() {
        val runtime = GphotoSessionRuntime(
            session = GphotoSession(FakeSessionNative()),
            fdHandle = object : GphotoFdHandle {
                override val fd: Int = 7

                override fun close() = Unit
            },
            camlibDirectory = "/lib",
            homeDirectory = "/files",
        )
        runtime.open()

        assertThrows(IllegalStateException::class.java) {
            runtime.startEventSessionForTest(
                policy = storagePolicy(),
                sessionCapability = storageCapability(),
                transientHandoff = readyHandoff,
                transientIngest = AcceptIngest,
                storageSink = DiscardSink,
            )
        }
    }

    @Test
    fun shouldSerializeWaitWithCloseOnTheSameSessionMonitor() {
        val eventNative = BlockingEventNative()
        val runtime = runtime(eventNative)
        runtime.open()
        val session = runtime.startEventSessionForTest(
            policy = storagePolicy(),
            sessionCapability = storageCapability(),
            transientHandoff = readyHandoff,
            transientIngest = AcceptIngest,
            storageSink = DiscardSink,
        )
        val closed = AtomicBoolean(false)

        val waiter = thread { runSuspend { session.consumeNext() } }
        assertTrue("wait did not enter native", eventNative.entered.await(5, TimeUnit.SECONDS))

        val closer = thread {
            runtime.close()
            closed.set(true)
        }
        Thread.sleep(100)
        assertFalse("close must wait for the in-flight native wait", closed.get())

        eventNative.release.countDown()
        waiter.join(5_000)
        closer.join(5_000)

        assertFalse("waiter did not finish", waiter.isAlive)
        assertFalse("closer did not finish", closer.isAlive)
        assertTrue("close did not run after the wait", closed.get())
        assertEquals(1, eventNative.calls.get())
    }

    @Test
    fun shouldNotEnterNative_whenTheSessionClosedBeforeTheFirstWait() {
        val eventNative = FakeEventNative("OK\ntype=timeout\n")
        val runtime = runtime(eventNative)
        runtime.open()
        val session = runtime.startEventSessionForTest(
            policy = storagePolicy(),
            sessionCapability = storageCapability(),
            transientHandoff = readyHandoff,
            transientIngest = AcceptIngest,
            storageSink = DiscardSink,
        )
        runtime.close()

        val outcome = runSuspend { session.consumeNext() }

        assertEquals(
            GphotoEventStopReason.STALE_GENERATION,
            (outcome as GphotoEventOutcome.Stopped).reason,
        )
        assertEquals(0, eventNative.calls.get())
    }

    @Test
    fun shouldRejectAStaleGenerationAndLetANewSessionUseItsOwnGeneration() {
        val firstNative = FakeEventNative("OK\ntype=timeout\n")
        val firstRuntime = runtime(firstNative)
        firstRuntime.open()
        val firstSession = firstRuntime.startEventSessionForTest(
            policy = storagePolicy(),
            sessionCapability = storageCapability(),
            transientHandoff = readyHandoff,
            transientIngest = AcceptIngest,
            storageSink = DiscardSink,
        )
        val firstGeneration = firstSession.generation
        firstRuntime.close()

        val secondNative = FakeEventNative("OK\ntype=timeout\n")
        val secondRuntime = runtime(secondNative)
        secondRuntime.open()
        val secondSession = secondRuntime.startEventSessionForTest(
            policy = storagePolicy(),
            sessionCapability = storageCapability(),
            transientHandoff = readyHandoff,
            transientIngest = AcceptIngest,
            storageSink = DiscardSink,
        )

        assertTrue(secondSession.generation > firstGeneration)
        val stale = runSuspend { firstSession.consumeNext() }
        assertEquals(
            GphotoEventStopReason.STALE_GENERATION,
            (stale as GphotoEventOutcome.Stopped).reason,
        )
        assertEquals(0, firstNative.calls.get())

        val fresh = runSuspend { secondSession.consumeNext() }
        assertTrue(fresh is GphotoEventOutcome.Idle)
        assertEquals(1, secondNative.calls.get())
    }

    @Test
    fun shouldRejectCanonEosWhenPolicyUsesStorageMode() {
        val eventNative = FakeEventNative("OK\ntype=timeout\n")
        val runtime = runtime(eventNative, model = "Canon EOS R5")
        runtime.open()

        assertThrows(GphotoEventPolicyException::class.java) {
            runtime.startEventSession(storagePolicy(), readyHandoff, AcceptIngest, DiscardSink)
        }
        assertEquals(0, eventNative.calls.get())
    }

    @Test
    fun shouldAcceptCanonEosOnlyWithRemotePrepareAndTransientPermission() {
        val runtime = runtime(FakeEventNative("OK\ntype=timeout\n"), model = "Canon EOS R5")
        runtime.open()
        val policy = GphotoEventPolicy(
            allowEventChannel = true,
            mode = GphotoEventCameraMode.CANON_EOS_REMOTE,
            allowCanonEosPrepare = true,
            allowTransientHandoff = true,
        )

        val session = runtime.startEventSession(policy, readyHandoff, AcceptIngest, DiscardSink)

        assertTrue(session.generation > 0)
    }

    @Test
    fun shouldRejectSonyCardlessWhenPolicyUsesStorageMode() {
        val eventNative = FakeEventNative("OK\ntype=timeout\n")
        val runtime = runtime(eventNative, model = "Sony PC Remote", withStorage = false)
        runtime.open()

        assertThrows(GphotoEventPolicyException::class.java) {
            runtime.startEventSession(storagePolicy(), readyHandoff, AcceptIngest, DiscardSink)
        }
        assertEquals(0, eventNative.calls.get())
    }

    @Test
    fun shouldAcceptSonyCardlessOnlyWithExplicitCardlessPermission() {
        val runtime = runtime(
            FakeEventNative("OK\ntype=timeout\n"),
            model = "Sony PC Remote",
            withStorage = false,
        )
        runtime.open()
        val policy = GphotoEventPolicy(
            allowEventChannel = true,
            mode = GphotoEventCameraMode.SONY_CARDLESS,
            allowSonyCardlessEvents = true,
            allowTransientHandoff = true,
        )

        val session = runtime.startEventSession(policy, readyHandoff, AcceptIngest, DiscardSink)

        assertTrue(session.generation > 0)
    }

    @Test
    fun shouldRejectSonyWithStorageWhenPolicyUsesCardlessMode() {
        val runtime = runtime(
            FakeEventNative("OK\ntype=timeout\n"),
            model = "Sony Alpha",
            withStorage = true,
        )
        runtime.open()
        val policy = GphotoEventPolicy(
            allowEventChannel = true,
            mode = GphotoEventCameraMode.SONY_CARDLESS,
            allowSonyCardlessEvents = true,
            allowTransientHandoff = true,
        )

        assertThrows(GphotoEventPolicyException::class.java) {
            runtime.startEventSession(policy, readyHandoff, AcceptIngest, DiscardSink)
        }
    }

    @Test
    fun shouldRejectAnUnknownModelBeforeAnyWait() {
        val eventNative = FakeEventNative("OK\ntype=timeout\n")
        val runtime = runtime(eventNative, model = "Generic PTP Camera")
        runtime.open()

        assertThrows(GphotoEventPolicyException::class.java) {
            runtime.startEventSession(storagePolicy(), readyHandoff, AcceptIngest, DiscardSink)
        }
        assertEquals(0, eventNative.calls.get())
    }

    @Test
    fun shouldNotTrustAFakeCanonModeForAnUnknownModel() {
        val runtime = runtime(FakeEventNative("OK\ntype=timeout\n"), model = "Generic PTP Camera")
        runtime.open()
        val fakeCanonPolicy = GphotoEventPolicy(
            allowEventChannel = true,
            mode = GphotoEventCameraMode.CANON_EOS_REMOTE,
            allowCanonEosPrepare = true,
            allowTransientHandoff = true,
        )

        assertThrows(GphotoEventPolicyException::class.java) {
            runtime.startEventSession(fakeCanonPolicy, readyHandoff, AcceptIngest, DiscardSink)
        }
    }

    @Test
    fun shouldNotExposeAPublicBareWaitOrFactory() {
        val channelClass = GphotoEventChannel::class.java

        assertFalse(channelClass.methods.any { it.name == "forSession" })
        assertFalse(channelClass.constructors.any { it.parameterCount == 0 })
        val productionEntries = GphotoSessionRuntime::class.java.methods
            .filter { it.name == "startEventSession" }
        assertTrue(productionEntries.isNotEmpty())
        assertTrue(
            "production entry must not accept caller-supplied capability",
            productionEntries.none { method ->
                method.parameterTypes.any { it == GphotoEventSessionCapability::class.java }
            },
        )
        listOf(
            GphotoEventChannel::class.java,
            GphotoEventConsumer::class.java,
            GphotoEventSession::class.java,
            GphotoRuntimeEventLease::class.java,
        ).forEach { type ->
            assertTrue(
                "${type.simpleName} exposed a non-synthetic constructor",
                type.constructors.all { it.isSynthetic },
            )
        }
        assertTrue(
            runCatching { Class.forName("cn.devcxl.photosync.gphoto.GphotoEventSessionOwner") }
                .isFailure,
        )
    }

    private fun runtime(
        eventNative: GphotoEventNative,
        model: String = "Generic PTP Camera",
        withStorage: Boolean = false,
    ): GphotoSessionRuntime = GphotoSessionRuntime(
        session = GphotoSession(FakeSessionNative(model, withStorage)),
        fdHandle = object : GphotoFdHandle {
            override val fd: Int = 7

            override fun close() = Unit
        },
        camlibDirectory = "/lib",
        homeDirectory = "/files",
        eventNativeOverride = eventNative,
    )

    private fun storagePolicy(): GphotoEventPolicy = GphotoEventPolicy(
        allowEventChannel = true,
        mode = GphotoEventCameraMode.STORAGE,
        allowTransientHandoff = true,
        timeoutMs = 250,
    )

    private fun storageCapability(): GphotoEventSessionCapability = GphotoEventSessionCapability(
        eventChannelAvailable = true,
        objectCapability = GphotoEventObjectCapability.STORAGE_ONLY,
        model = "Generic PTP",
    )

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

    private class FakeSessionNative(
        private val model: String = "Generic PTP Camera",
        private val withStorage: Boolean = false,
    ) : GphotoSessionNative {
        private fun frame(): String = buildString {
            append("OK\n")
            append("model=").append(model).append('\n')
            if (withStorage) {
                append("storage_supported=1\n")
                append("storage=Card|Main|0|1|1\n")
            } else {
                append("storage_supported=0\n")
            }
        }

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String = frame()

        override fun describe(): String = frame()

        override fun close(): String = "OK\n"
    }

    private class FakeEventNative(
        private val response: String,
    ) : GphotoEventNative {
        val calls = AtomicInteger()

        override fun waitForEvent(timeoutMs: Int): String {
            calls.incrementAndGet()
            return response
        }
    }

    private class BlockingEventNative : GphotoEventNative {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()

        override fun waitForEvent(timeoutMs: Int): String {
            calls.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            return "OK\ntype=timeout\n"
        }
    }

    private class ReadyHandoff(
        private val target: File,
    ) : GphotoTransientHandoff {
        override fun isReady(): Boolean = true

        override fun stagingTarget(item: GphotoTransientItem): File = target

        override fun stage(
            item: GphotoTransientItem,
            stagingFile: File,
        ): GphotoTransientStageResult = GphotoTransientStageResult.Staged(stagingFile)
    }

    private object AcceptIngest : GphotoTransientIngest {
        override suspend fun ingest(stagingFile: File, item: GphotoTransientItem): Boolean = true
    }

    private object DiscardSink : GphotoStorageCandidateSink {
        override suspend fun submit(candidate: GphotoStorageCandidate) = Unit
    }
}
