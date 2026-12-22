package expo.modules.readium

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.media3.common.Player
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class KoreaderSyncSenderTest {
    @Test
    fun configurationCacheRetainsValuesAndInvalidatesForLifecycleChanges() {
        var loads = 0
        var stored: KoreaderSyncConfiguration? = configuration
        val cache = KoreaderConfigurationCache {
            loads += 1
            stored
        }

        assertEquals(configuration, cache.get(BOOK_UUID))
        assertEquals(configuration, cache.get(BOOK_UUID))
        assertEquals(1, loads)

        cache.get("223e4567-e89b-42d3-a456-426614174000")
        assertEquals(2, loads)

        stored = configuration.copy(receiverBaseUrl = "http://moved:8080")
        cache.invalidate()
        assertEquals(stored, cache.get(BOOK_UUID))
        assertEquals(3, loads)

        stored = null
        cache.invalidate()
        assertNull(cache.get(BOOK_UUID))
        assertNull(cache.get(BOOK_UUID))
        assertEquals(4, loads)
    }

    @Test
    fun retryCommandIsAdvertisedToAppControllers() {
        assertTrue(APP_SESSION_COMMANDS.contains("KOREADER_SYNC_RETRY"))
    }

    @Test
    fun onlyUserPlaybackChangesResetBlockedDelivery() {
        assertTrue(isUserPlaybackChange(Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST))
        assertFalse(isUserPlaybackChange(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS))
    }

    @Test
    fun staleStatusEventsDoNotEmitOrCrashDuringModuleTeardown() {
        var emitted = false
        deliverKoreaderStatusEvent(false) { emitted = true }
        assertFalse(emitted)

        deliverKoreaderStatusEvent(true) {
            throw IllegalArgumentException("module is absent from the registry")
        }
    }

    private val configuration = KoreaderSyncConfiguration(
        enabled = true,
        receiverBaseUrl = "http://receiver:8080/base",
        receiverInstanceId = "123e4567-e89b-42d3-a456-426614174000",
        receiverBookId = "kss1:${"a".repeat(64)}",
    )
    private val clip = OverlayPar("audio.mp3", "#fragment", "OPS/chapter.xhtml#old", 1.2346, 2.0)

    @Test
    fun `preemption policy scales bounded wall leads across supported rates`() {
        val current = clip.copy(start = 1.0, end = 3.0)
        val sameResource = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        val crossResource = sameResource.copy(audioResource = "next.mp3", textResource = "OPS/next.xhtml#next")

        listOf(
            Triple(1f, 650L, 500L),
            Triple(1.25f, 813L, 625L),
            Triple(1.5f, 975L, 750L),
            Triple(2f, 1_300L, 1_000L),
        ).forEach { (rate, sameMediaLead, crossMediaLead) ->
            val same = KoreaderPreemptionPolicy.plan(
                current, sameResource, 1_000, 3_000, true, rate, true, null,
            )!!
            val cross = KoreaderPreemptionPolicy.plan(
                current, crossResource, 1_000, 3_000, true, rate, true, null,
            )!!
            assertEquals(650L, same.wallLeadMs)
            assertEquals(sameMediaLead, same.mediaLeadMs)
            assertEquals(3_000L - sameMediaLead, same.deadlinePositionMs)
            assertEquals(500L, cross.wallLeadMs)
            assertEquals(crossMediaLead, cross.mediaLeadMs)
        }
        assertEquals(750L, KoreaderPreemptionPolicy.plan(
            current, sameResource, 1_000, 3_000, true, 1f, true, 900.0,
        )?.wallLeadMs)
        assertNull(KoreaderPreemptionPolicy.plan(current, sameResource, 2_000, 3_000, false, 1f, true, null))
        assertNull(KoreaderPreemptionPolicy.plan(current, sameResource, 2_000, 3_000, true, 1f, false, null))
        assertNull(KoreaderPreemptionPolicy.plan(current, sameResource.copy(end = Double.NaN), 2_000, 3_000, true, 1f, true, null))
    }

    @Test
    fun `preemption policy applies unrounded wall floor and supported rate bounds`() {
        val current = clip.copy(start = 0.0, end = 1.0)
        listOf(1f, 1.25f, 1.5f, 2f).forEach { rate ->
            val exactEnd = 1.0 + 2.0 * rate
            val exact = clip.copy(fragmentId = "next", start = 1.0, end = exactEnd)
            val below = exact.copy(end = exactEnd - 0.000_001)
            assertTrue(KoreaderPreemptionPolicy.plan(
                current, exact, 0, 3_000, true, rate, true, null,
            ) != null)
            assertNull(KoreaderPreemptionPolicy.plan(
                current, below, 0, 3_000, true, rate, true, null,
            ))
        }
        listOf(
            Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY,
            -1f, 0f, Math.nextDown(1f), Math.nextUp(2f),
        ).forEach { rate ->
            val next = clip.copy(fragmentId = "next", start = 1.0, end = 5.0)
            assertNull(KoreaderPreemptionPolicy.plan(
                current, next, 0, 3_000, true, rate, true, null,
            ))
        }
    }

    @Test
    fun `rate transition cancels unsent prediction and can reschedule`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)

        assertFalse(fixture.sender.invalidatePreemption())
        assertTrue(fixture.playbackScheduler.tasks.single().cancelled)
        assertTrue(fixture.schedulePrediction(current, next, 1_000, 3_000, 1.5f))
        assertEquals(2_025L, fixture.playbackScheduler.positions.last())
        assertTrue(fixture.sender.isPreemptionEnabled())
    }

    @Test
    fun `executor correction completion dispatches prediction to player thread`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        val playerThread = Thread.currentThread()
        val queued = ConcurrentLinkedQueue<() -> Unit>()
        var reevaluated = false
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        fixture.sender.invalidatePreemption(
            actual = { fixture.sender.offerActive(BOOK_UUID, configuration, current) },
            afterCorrection = {
                assertTrue(Thread.currentThread() === playerThread)
                reevaluated = true
                assertTrue(fixture.schedulePrediction(current, next, 1_000, 3_000, 1.5f))
            },
            dispatchAfterCorrection = { queued.add(it) },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit {
                assertFalse(Thread.currentThread() === playerThread)
                fixture.transport.complete(1, accepted())
                assertTrue(queued.isEmpty())
                assertEquals(3, fixture.transport.requests.size)
                fixture.transport.complete(2, accepted())
            }.get(5, TimeUnit.SECONDS)
            assertFalse(reevaluated)
            assertEquals(0, fixture.playbackScheduler.tasks.count { !it.cancelled })
            queued.remove().invoke()
            assertTrue(reevaluated)
            assertEquals(1, fixture.playbackScheduler.tasks.count { !it.cancelled })
            assertEquals(3, fixture.transport.requests.size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `queued correction reevaluation is discarded after newer playback or session state`() {
        val invalidations: List<(Fixture) -> Unit> = listOf(
            // Pause, seek, buffering and track changes all invalidate preemption.
            { it.sender.invalidatePreemption(actual = { it.sender.offerInactive(false) }) },
            { it.sender.invalidatePreemption(actual = {
                it.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 0.0))
            }) },
            // A newer rate transition, even back to the same rate, supersedes queued work.
            { it.sender.invalidatePreemption(afterCorrection = {}) },
            { it.sender.configurationChanged(BOOK_UUID, configuration) },
            { it.sender.cancel() },
            { it.sender.retryActive(BOOK_UUID, configuration, clip) },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            invalidations.forEachIndexed { index, invalidate ->
                val fixture = Fixture()
                val current = clip.copy(start = 1.0, end = 3.0)
                val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
                val queued = ConcurrentLinkedQueue<() -> Unit>()
                var reevaluated = false
                fixture.sender.offerActive(BOOK_UUID, configuration, current)
                fixture.transport.complete(0, accepted())
                fixture.schedulePrediction(current, next, 1_000, 3_000)
                fixture.playbackScheduler.runNext(2_350)
                fixture.sender.invalidatePreemption(
                    actual = { fixture.sender.offerActive(BOOK_UUID, configuration, current) },
                    afterCorrection = {
                        reevaluated = true
                        fixture.schedulePrediction(current, next, 1_000, 3_000, 1.5f)
                    },
                    dispatchAfterCorrection = { queued.add(it) },
                )
                executor.submit {
                    fixture.transport.complete(1, accepted())
                    fixture.transport.complete(2, accepted())
                }.get(5, TimeUnit.SECONDS)
                assertEquals(1, queued.size)
                invalidate(fixture)
                val requestCount = fixture.transport.requests.size
                queued.remove().invoke()
                assertFalse("stale reevaluation case $index", reevaluated)
                assertEquals(requestCount, fixture.transport.requests.size)
                assertEquals(0, fixture.playbackScheduler.tasks.count { !it.cancelled })
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `sent prediction correction completes before supported rate rescheduling`() {
        var now = 0L
        val fixture = Fixture(elapsedMs = { now })
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)

        assertTrue(fixture.sender.invalidatePreemption(actual = {
            fixture.sender.offerActive(BOOK_UUID, configuration, current, playbackRate = 1.5f)
        }, afterCorrection = {
            assertTrue(fixture.schedulePrediction(current, next, 1_500, 3_000, 1.5f))
        }))
        now = 220L
        fixture.transport.complete(1, accepted())
        assertEquals(3, fixture.transport.requests.size)
        assertEquals(2L, fixture.transport.requests.last().sequence())
        assertEquals(0, fixture.playbackScheduler.tasks.count { !it.cancelled })

        fixture.transport.complete(2, accepted())
        assertEquals(2_025L, fixture.playbackScheduler.positions.last())
        assertEquals(1, fixture.playbackScheduler.tasks.count { !it.cancelled })
    }

    @Test
    fun `unsupported rate remains reactive and later supported rate reevaluates`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.sender.invalidatePreemption()

        assertFalse(fixture.schedulePrediction(current, next, 1_000, 3_000, 0.999f))
        assertTrue(fixture.sender.isPreemptionEnabled())
        assertTrue(fixture.schedulePrediction(current, next, 1_000, 3_000, 2f))
    }

    @Test
    fun `sent prediction correction cannot be coalesced by newer state`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)

        fixture.sender.invalidatePreemption(actual = {
            fixture.sender.offerActive(BOOK_UUID, configuration, current)
        })
        fixture.sender.offerActive(BOOK_UUID, configuration, next.copy(start = 4.0))
        fixture.transport.complete(1, accepted())
        assertTrue(fixture.transport.requests.last().payload.contains("\"positionMs\":1000"))

        fixture.transport.complete(2, accepted())
        assertTrue(fixture.transport.requests.last().payload.contains("\"positionMs\":4000"))
    }

    @Test
    fun `missing correction delivery unblocks fresh reevaluation`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        var reevaluated = false

        assertTrue(fixture.sender.invalidatePreemption(afterCorrection = { reevaluated = true }))
        assertTrue(reevaluated)
        fixture.sender.offerActive(BOOK_UUID, configuration, current.copy(start = 2.0))
        fixture.transport.complete(1, accepted())
        assertEquals(3, fixture.transport.requests.size)
    }

    @Test
    fun `terminal correction failure disables prediction and drains reactive state`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        fixture.sender.invalidatePreemption(actual = {
            fixture.sender.offerActive(BOOK_UUID, configuration, current)
        })
        fixture.sender.offerActive(BOOK_UUID, configuration, current.copy(start = 2.0))
        fixture.transport.complete(1, accepted())

        fixture.transport.complete(2, KoreaderTransportResult.Http(500, "failed"))
        assertFalse(fixture.sender.isPreemptionEnabled())
        assertEquals(4, fixture.transport.requests.size)
        assertTrue(fixture.transport.requests.last().payload.contains("\"positionMs\":2000"))
    }

    @Test
    fun `pause during rate correction is delivered afterward with release semantics`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        fixture.sender.invalidatePreemption(actual = {
            fixture.sender.offerActive(BOOK_UUID, configuration, current)
        })
        fixture.sender.invalidatePreemption(actual = {
            fixture.sender.offerInactive(releaseAfterFinal = true)
        })

        fixture.transport.complete(1, accepted())
        assertTrue(fixture.transport.requests.last().payload.contains("\"positionMs\":1000"))
        fixture.transport.complete(2, accepted())
        assertFalse(fixture.transport.requests.last().payload.contains("\"playing\":true"))
        fixture.transport.complete(3, accepted())
        assertNull(fixture.sender.currentStreamId())
    }

    @Test
    fun `latest rate transition controls reevaluation while correction is in flight`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        var first = false
        var second = false
        fixture.sender.invalidatePreemption(
            actual = { fixture.sender.offerActive(BOOK_UUID, configuration, current) },
            afterCorrection = { first = true },
        )
        fixture.sender.invalidatePreemption(afterCorrection = { second = true })
        fixture.transport.complete(1, accepted())
        fixture.transport.complete(2, accepted())

        assertFalse(first)
        assertTrue(second)
    }

    @Test
    fun `missed deadline and cancelled callback race retain reactive fallback`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        assertFalse(fixture.schedulePrediction(current, next, 2_100, 3_000, 1.5f))

        assertTrue(fixture.schedulePrediction(current, next, 1_000, 3_000, 1.5f))
        val cancelled = fixture.playbackScheduler.tasks.last()
        fixture.sender.invalidatePreemption()
        cancelled.action(2_025)
        assertEquals(1, fixture.transport.requests.size)
        assertTrue(fixture.sender.isPreemptionEnabled())
    }

    @Test
    fun `sent prediction corrects before unsupported fallback and later recovery`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        fixture.sender.invalidatePreemption(
            actual = { fixture.sender.offerActive(BOOK_UUID, configuration, current) },
            afterCorrection = {
                assertFalse(fixture.schedulePrediction(current, next, 1_000, 3_000, 2.01f))
            },
        )

        fixture.transport.complete(1, accepted())
        fixture.transport.complete(2, accepted())
        assertTrue(fixture.sender.isPreemptionEnabled())
        assertTrue(fixture.schedulePrediction(current, next, 1_000, 3_000, 2f))
    }

    @Test
    fun `eligible immediate next clip is sent once at playback deadline`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())

        assertTrue(fixture.schedulePrediction(current, next, playbackPositionMs = 2_000, boundaryPositionMs = 3_000))
        assertEquals(2_350L, fixture.playbackScheduler.positions.single())
        fixture.playbackScheduler.runNext(2_350)
        assertEquals(2, fixture.transport.requests.size)
        assertEquals(1L, fixture.transport.requests.last().sequence())
        assertTrue(fixture.transport.requests.last().payload.contains("\"fragment\":\"next\""))

        fixture.sender.offerActive(BOOK_UUID, configuration, next)
        assertEquals(2, fixture.transport.requests.size)
    }

    @Test
    fun `successful predicted acknowledgement adjusts later lead with EWMA and clamp`() {
        var now = 10_000L
        val fixture = Fixture(elapsedMs = { now })
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 2_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        now += 80
        fixture.transport.complete(1, accepted())

        assertEquals(510L, fixture.sender.currentPreemptionLeadMs(sameResource = true))
        val after = next.copy(fragmentId = "after", start = 5.0, end = 7.0)
        assertTrue(fixture.schedulePrediction(next, after, 4_000, 5_000))
        assertEquals(4_490L, fixture.playbackScheduler.positions.last())
    }

    @Test
    fun `in flight deadline skips prediction and reactive callback remains authoritative`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.schedulePrediction(current, next, 2_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        assertEquals(1, fixture.transport.requests.size)

        fixture.transport.complete(0, accepted())
        fixture.sender.offerActive(BOOK_UUID, configuration, next)
        assertEquals(2, fixture.transport.requests.size)
        assertEquals(1L, fixture.transport.requests.last().sequence())
    }

    @Test
    fun `unsent invalidation cancels and sent invalidation offers greater sequence correction`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 2_000, 3_000)
        fixture.sender.invalidatePreemption()
        assertTrue(fixture.playbackScheduler.tasks.single().cancelled)

        fixture.schedulePrediction(current, next, 2_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)
        fixture.transport.complete(1, accepted())
        assertTrue(fixture.sender.invalidatePreemption(actual = {
            fixture.sender.offerActive(BOOK_UUID, configuration, current)
        }))
        assertEquals(2L, fixture.transport.requests.last().sequence())
        assertTrue(fixture.transport.requests.last().payload.contains("\"positionMs\":1000"))
    }

    @Test
    fun `temporary buffering invalidates prediction without disabling the session`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 2_000, 3_000)

        assertFalse(fixture.sender.invalidatePreemption())
        assertTrue(fixture.playbackScheduler.tasks.single().cancelled)
        assertTrue(fixture.sender.isPreemptionEnabled())
        assertTrue(fixture.schedulePrediction(current, next, 2_000, 3_000))
    }

    @Test
    fun `disabled configuration queues greater sequence pause behind sent prediction`() {
        val fixture = Fixture()
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 2_000, 3_000)
        fixture.playbackScheduler.runNext(2_350)

        fixture.sender.configurationChanged(BOOK_UUID, null)
        assertEquals(2, fixture.transport.requests.size)
        fixture.transport.complete(1, accepted())
        assertEquals(3, fixture.transport.requests.size)
        assertEquals(2L, fixture.transport.requests.last().sequence())
        assertFalse(fixture.transport.requests.last().payload.contains("\"playing\":true"))
    }

    @Test
    fun `callback drift disables preemption while stale acknowledgement cannot tune new session`() {
        var now = 0L
        val fixture = Fixture(elapsedMs = { now })
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 2_000, 3_000)
        fixture.playbackScheduler.runNext(2_500)
        assertFalse(fixture.sender.isPreemptionEnabled())
        assertEquals(1, fixture.transport.requests.size)

        val stale = Fixture(elapsedMs = { now })
        stale.sender.offerActive(BOOK_UUID, configuration, current)
        stale.sender.cancel()
        now = 400
        stale.transport.complete(0, accepted())
        stale.sender.offerActive(BOOK_UUID, configuration, current)
        assertEquals(650L, stale.sender.currentPreemptionLeadMs(sameResource = true))
    }

    @Test
    fun `wrong book and retry exhaustion disable preemption`() {
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        val wrongBookFixture = Fixture()
        wrongBookFixture.sender.offerActive(BOOK_UUID, configuration, current)
        wrongBookFixture.transport.complete(0, accepted())
        wrongBookFixture.schedulePrediction(current, next, 2_000, 3_000)
        wrongBookFixture.playbackScheduler.runNext(2_350)
        wrongBookFixture.transport.complete(1, wrongBook())
        assertFalse(wrongBookFixture.sender.isPreemptionEnabled())

        val retryFixture = Fixture()
        retryFixture.sender.offerActive(BOOK_UUID, configuration, current)
        retryFixture.transport.complete(0, accepted())
        retryFixture.schedulePrediction(current, next, 2_000, 3_000)
        retryFixture.playbackScheduler.runNext(2_350)
        repeat(KoreaderSyncSender.MAX_REACHABILITY_ATTEMPTS) { attempt ->
            retryFixture.transport.complete(attempt + 1, KoreaderTransportResult.Timeout("timeout"))
            if (attempt < KoreaderSyncSender.MAX_REACHABILITY_ATTEMPTS - 1) {
                retryFixture.scheduler.runNext()
            }
        }
        assertFalse(retryFixture.sender.isPreemptionEnabled())
    }

    @Test
    fun `predicted benchmark timing references its future audio boundary`() {
        var now = 1_000L
        val collector = KoreaderBenchmarkCollector().apply { configure("prediction") }
        val fixture = Fixture(collector = collector, elapsedMs = { now })
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current, now, now)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 2_000, 3_000)

        now = 1_200L
        fixture.playbackScheduler.runNext(2_350)
        now = 1_300L
        fixture.transport.complete(1, accepted())

        val timing = collector.snapshot().last()["timing"] as Map<*, *>
        assertEquals(1_850L, timing["expectedBoundaryElapsedMs"])
        assertEquals(1_200L, timing["callbackElapsedMs"])
        assertTrue((timing["expectedBoundaryElapsedMs"] as Long) > (timing["callbackElapsedMs"] as Long))
    }

    @Test
    fun `rate aware benchmark separates wall and media timing`() {
        var now = 1_000L
        val collector = KoreaderBenchmarkCollector().apply { configure("rate-aware") }
        val fixture = Fixture(collector = collector, elapsedMs = { now })
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 7.0)
        fixture.sender.offerActive(BOOK_UUID, configuration, current, playbackRate = 1.5f)
        fixture.transport.complete(0, accepted())
        fixture.schedulePrediction(current, next, 1_000, 3_000, 1.5f)

        now = 1_200L
        fixture.playbackScheduler.runNext(2_040)
        now = 1_300L
        fixture.transport.complete(1, accepted())

        val record = collector.snapshot().last()
        val timing = record["timing"] as Map<*, *>
        assertEquals(1.5f, record["playbackRate"])
        assertEquals(4_000.0, record["mediaDurationMs"])
        assertEquals(4_000.0 / 1.5, record["wallDurationMs"])
        assertEquals(true, record["wallFloorEligible"])
        assertEquals(true, record["preempted"])
        assertEquals(650L, timing["wallLeadMs"])
        assertEquals(975L, timing["mediaLeadMs"])
        assertEquals(10.0, timing["callbackDriftWallMs"])
        assertEquals(1_840L, timing["expectedBoundaryElapsedMs"])
    }

    @Test
    fun `fifty transition sender comparison advances delivery without changing diagnostics behavior`() {
        fun run(enabled: Boolean, crossResource: Boolean): Pair<List<Map<String, Any?>>, List<Long>> {
            var now = 0L
            val collector = KoreaderBenchmarkCollector().apply {
                if (enabled) configure(if (crossResource) "cross_spine" else "warm_same_page")
            }
            val fixture = Fixture(collector = collector, elapsedMs = { now })
            var current = clip.copy(
                audioResource = "audio-0.mp3",
                textResource = "OPS/chapter-0.xhtml",
                fragmentId = "target-0",
                start = 0.0,
                end = 3.0,
            )
            fixture.sender.offerActive(BOOK_UUID, configuration, current, now, now)
            fixture.transport.complete(0, accepted())

            repeat(50) { index ->
                val boundary = (index + 1) * 3_000L
                val nextStart = if (crossResource) 0.0 else current.end
                val next = current.copy(
                    audioResource = if (crossResource) "audio-${index + 1}.mp3" else current.audioResource,
                    textResource = if (crossResource) "OPS/chapter-${index + 1}.xhtml" else current.textResource,
                    fragmentId = "target-${index + 1}",
                    start = nextStart,
                    end = nextStart + 3.0,
                )
                assertTrue(fixture.schedulePrediction(current, next, boundary - 1_000, boundary))
                val deadline = fixture.playbackScheduler.positions.last()
                now = deadline
                fixture.playbackScheduler.runNext(deadline)
                now += 220
                fixture.transport.complete(index + 1, accepted())
                now = boundary
                fixture.sender.offerActive(BOOK_UUID, configuration, next, now, now)
                current = next
            }
            return collector.snapshot() to fixture.transport.requests.map { it.sequence() }
        }

        val (sameEvidence, sameSequences) = run(enabled = true, crossResource = false)
        val (crossEvidence, crossSequences) = run(enabled = true, crossResource = true)
        val (disabledEvidence, disabledSequences) = run(enabled = false, crossResource = false)

        assertEquals((0L..50L).toList(), sameSequences)
        assertEquals((0L..50L).toList(), crossSequences)
        assertEquals(sameSequences, disabledSequences)
        assertTrue(disabledEvidence.isEmpty())
        assertEquals(51, sameEvidence.size)
        assertEquals(51, crossEvidence.size)
        sameEvidence.drop(1).forEach { record ->
            val timing = record["timing"] as Map<*, *>
            assertEquals(-650L, (timing["transportStartElapsedMs"] as Long) - (timing["expectedBoundaryElapsedMs"] as Long))
        }
        crossEvidence.drop(1).forEach { record ->
            val timing = record["timing"] as Map<*, *>
            assertEquals(-500L, (timing["transportStartElapsedMs"] as Long) - (timing["expectedBoundaryElapsedMs"] as Long))
        }
    }

    @Test
    fun `validates native configuration fields`() {
        assertEquals(
            "http://receiver:8080",
            KoreaderSyncStore.validateConfiguration(
                configuration.copy(receiverBaseUrl = " http://receiver:8080/ "),
            ).receiverBaseUrl,
        )
        listOf("", "https://receiver", "not a url", "http:///missing-host").forEach { url ->
            assertTrue(runCatching {
                KoreaderSyncStore.validateConfiguration(configuration.copy(receiverBaseUrl = url))
            }.isFailure)
        }
        assertTrue(runCatching {
            KoreaderSyncStore.validateConfiguration(configuration.copy(receiverBookId = "  "))
        }.isFailure)
        assertTrue(runCatching {
            KoreaderSyncStore.validateConfiguration(configuration.copy(enabled = false))
        }.isFailure)
        assertTrue(runCatching {
            KoreaderSyncStore.validateConfiguration(configuration.copy(receiverInstanceId = "legacy"))
        }.isFailure)
        assertTrue(runCatching {
            KoreaderSyncStore.validateConfiguration(configuration.copy(receiverBookId = "manual-id"))
        }.isFailure)
    }

    @Test
    fun `maps active and inactive protocol payloads`() {
        val active = KoreaderSyncProtocol.active(configuration, "stream", 4, clip)
        assertEquals(configuration.receiverBookId, active.bookId)
        assertEquals("OPS/chapter.xhtml", active.href)
        assertEquals("fragment", active.fragment)
        assertEquals(1235L, active.positionMs)
        assertTrue(active.playing)

        val clamped = KoreaderSyncProtocol.active(
            configuration, "stream", -2,
            clip.copy(start = -1.0, fragmentId = "###f"),
        )
        assertEquals(0L, clamped.sequence)
        assertEquals(0L, clamped.positionMs)
        assertEquals("f", clamped.fragment)

        val inactive = KoreaderSyncProtocol.inactive(configuration, "stream", 5)
        assertFalse(inactive.playing)
        assertNull(inactive.href)
        assertFalse(inactive.toJson().contains("href"))
        assertFalse(inactive.toJson().contains("positionMs"))
    }

    @Test
    fun `rewind produces a greater sequence`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 10.0))
        fixture.transport.complete(0, accepted())
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))

        assertEquals(0L, fixture.transport.requests[0].sequence())
        assertEquals(1L, fixture.transport.requests[1].sequence())
    }

    @Test
    fun `retry reuses exact payload and sequence`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        val firstPayload = fixture.transport.requests.single().payload
        fixture.transport.complete(0, KoreaderTransportResult.NetworkError("offline"))
        assertEquals(listOf(2L), fixture.scheduler.delays)

        fixture.scheduler.runNext()
        assertEquals(firstPayload, fixture.transport.requests[1].payload)
        assertEquals(0L, fixture.transport.requests[1].sequence())
    }

    @Test
    fun `serializes requests and coalesces to newest pending state`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 1.0))
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 3.0))
        assertEquals(1, fixture.transport.requests.size)

        fixture.transport.complete(0, accepted())
        assertEquals(2, fixture.transport.requests.size)
        assertEquals(2L, fixture.transport.requests[1].sequence())
        assertTrue(fixture.transport.requests[1].payload.contains("\"positionMs\":3000"))
    }

    @Test
    fun `classifies failures and uses capped active timing`() {
        assertTrue(isRetryable(KoreaderTransportResult.Timeout("timeout")))
        assertTrue(isRetryable(KoreaderTransportResult.NetworkError("network")))
        assertFalse(isRetryable(KoreaderTransportResult.Http(408, "")))
        assertFalse(isRetryable(KoreaderTransportResult.Http(429, "")))
        assertFalse(isRetryable(KoreaderTransportResult.Http(503, "")))
        assertFalse(isRetryable(KoreaderTransportResult.Http(400, "")))
        assertEquals(listOf(2L, 5L, 15L, 30L, 60L, 60L), (1..6).map(::retryDelaySeconds))

        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        repeat(KoreaderSyncSender.MAX_REACHABILITY_ATTEMPTS) { index ->
            fixture.transport.complete(index, KoreaderTransportResult.NetworkError("offline"))
            if (index < KoreaderSyncSender.MAX_REACHABILITY_ATTEMPTS - 1) {
                fixture.scheduler.runNext()
            }
        }
        assertEquals(5, fixture.transport.requests.size)
        assertEquals(listOf(2L, 5L, 15L, 30L), fixture.scheduler.delays)
        assertEquals("session-paused", fixture.statuses.last().phase)
        assertFalse(fixture.statuses.last().retryScheduled)
    }

    @Test
    fun `inactive delivery shares the five attempt session budget`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        fixture.transport.complete(0, KoreaderTransportResult.Timeout("timeout"))
        fixture.scheduler.runNext()
        fixture.transport.complete(1, KoreaderTransportResult.Timeout("timeout"))
        fixture.sender.offerInactive(releaseAfterFinal = true)
        fixture.scheduler.runNext()
        fixture.transport.complete(2, KoreaderTransportResult.Timeout("timeout"))
        fixture.scheduler.runNext()
        fixture.transport.complete(3, KoreaderTransportResult.Timeout("timeout"))
        fixture.scheduler.runNext()
        fixture.transport.complete(4, KoreaderTransportResult.Timeout("timeout"))

        assertEquals(listOf(2L, 5L, 15L, 30L), fixture.scheduler.delays)
        assertNull(fixture.sender.currentStreamId())
        assertEquals("session-paused", fixture.statuses.last().phase)
    }

    @Test
    fun `successful delivery does not replenish the total session budget`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        repeat(4) { index ->
            fixture.transport.complete(index, KoreaderTransportResult.Timeout("timeout"))
            fixture.scheduler.runNext()
        }
        fixture.transport.complete(4, accepted())
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))
        fixture.transport.complete(5, KoreaderTransportResult.NetworkError("offline"))

        assertEquals("session-paused", fixture.statuses.last().phase)
        assertEquals(6, fixture.transport.requests.size)
    }

    @Test
    fun `same receiver URL replacement does not replenish the session budget`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        repeat(4) { index ->
            fixture.transport.complete(index, KoreaderTransportResult.Timeout("timeout"))
            fixture.scheduler.runNext()
        }
        fixture.transport.complete(4, accepted())

        val moved = configuration.copy(receiverBaseUrl = "http://receiver-new:8080")
        fixture.sender.configurationChanged(BOOK_UUID, moved)
        fixture.sender.offerActive(BOOK_UUID, moved, clip.copy(start = 2.0))
        fixture.transport.complete(5, KoreaderTransportResult.NetworkError("offline"))

        assertEquals("session-paused", fixture.statuses.last().phase)
        assertTrue(fixture.transport.requests.last().url.startsWith(moved.receiverBaseUrl))
    }

    @Test
    fun `blocked session coalesces without sending and explicit retry uses current saved match`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        fixture.exhaustReachability()
        val blockedRequestCount = fixture.transport.requests.size

        fixture.sender.offerInactive(releaseAfterFinal = false)
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 9.0))
        assertEquals(blockedRequestCount, fixture.transport.requests.size)
        assertEquals("session-paused", fixture.statuses.last().phase)

        val oldStream = fixture.transport.requests.first().streamId()
        fixture.sender.retryActive(BOOK_UUID, configuration, clip.copy(start = 12.0))
        val retried = fixture.transport.requests.last()
        assertNotEquals(oldStream, retried.streamId())
        assertEquals(0L, retried.sequence())
        assertTrue(retried.payload.contains("\"positionMs\":12000"))
        assertTrue(retried.payload.contains("\"bookId\":\"${configuration.receiverBookId}\""))
    }

    @Test
    fun `wrong book latches immediately ahead of newer state`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 1.0))
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))
        fixture.transport.complete(0, wrongBook())

        assertEquals(1, fixture.transport.requests.size)
        assertEquals("wrong-book-blocked", fixture.statuses.last().phase)
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 3.0))
        assertEquals(1, fixture.transport.requests.size)

        fixture.sender.retryActive(BOOK_UUID, configuration, clip.copy(start = 4.0))
        assertEquals(2, fixture.transport.requests.size)
        assertEquals(0L, fixture.transport.requests.last().sequence())
        assertTrue(fixture.transport.requests.last().payload.contains(configuration.receiverBookId))
    }

    @Test
    fun `playback controls retry a blocked session but ordinary clip changes do not`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        fixture.transport.complete(0, wrongBook())

        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))
        assertEquals(1, fixture.transport.requests.size)

        fixture.sender.retryBlockedInactive()
        assertEquals(2, fixture.transport.requests.size)
        assertFalse(fixture.transport.requests.last().payload.contains("\"playing\":true"))

        fixture.transport.complete(1, wrongBook())
        fixture.sender.retryBlockedActive(BOOK_UUID, configuration, clip.copy(start = 3.0))
        assertEquals(3, fixture.transport.requests.size)
        assertTrue(fixture.transport.requests.last().payload.contains("\"positionMs\":3000"))
    }

    @Test
    fun `wrong book requires the structured receiver envelope`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        fixture.transport.complete(
            0,
            KoreaderTransportResult.Http(409, "{\"code\":\"wrong_book\"}"),
        )
        assertEquals("receiver-error", fixture.statuses.last().phase)

        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))
        assertEquals(2, fixture.transport.requests.size)
    }

    @Test
    fun `pause does not reset blocked session but completion and later playback do`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        fixture.exhaustReachability()
        fixture.sender.offerInactive(releaseAfterFinal = false)
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))
        assertEquals(5, fixture.transport.requests.size)

        fixture.sender.offerInactive(releaseAfterFinal = true)
        assertNull(fixture.sender.currentStreamId())
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 3.0))
        assertEquals(6, fixture.transport.requests.size)
        assertEquals(0L, fixture.transport.requests.last().sequence())
    }

    @Test
    fun `replacement match is used only after configuration replacement`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        fixture.transport.complete(0, wrongBook())
        val replacement = configuration.copy(receiverBookId = "kss1:${"b".repeat(64)}")

        fixture.sender.configurationChanged(BOOK_UUID, replacement)
        assertEquals("idle", fixture.statuses.last().phase)
        fixture.sender.offerActive(BOOK_UUID, replacement, clip)
        assertTrue(fixture.transport.requests.last().payload.contains(replacement.receiverBookId))
        assertFalse(fixture.transport.requests.last().payload.contains(configuration.receiverBookId))
    }

    @Test
    fun `duplicate inactivity coalesces but final stop upgrades pause`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        fixture.transport.complete(0, accepted())
        fixture.sender.offerInactive(releaseAfterFinal = false)
        fixture.sender.offerInactive(releaseAfterFinal = false)
        assertEquals(2, fixture.transport.requests.size)

        fixture.sender.offerInactive(releaseAfterFinal = true)
        fixture.transport.complete(1, accepted())
        assertEquals(3, fixture.transport.requests.size)
        fixture.transport.complete(2, accepted())
        assertNull(fixture.sender.currentStreamId())
    }

    @Test
    fun `new state replaces scheduled retry payload and cancellation ignores completion`() {
        val fixture = Fixture()
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 1.0))
        fixture.transport.complete(0, KoreaderTransportResult.NetworkError("offline"))
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))
        assertFalse(fixture.scheduler.tasks.single().cancelled)
        assertEquals(1, fixture.transport.requests.size)
        fixture.scheduler.runNext()
        assertEquals(2, fixture.transport.requests.size)
        assertTrue(fixture.transport.requests[1].payload.contains("\"positionMs\":2000"))

        fixture.sender.cancel()
        val statusCount = fixture.statuses.size
        fixture.transport.complete(1, accepted())
        assertEquals(statusCount, fixture.statuses.size)
        assertEquals("idle", fixture.statuses.last().phase)
    }

    @Test
    fun `process recreation starts fresh without durable replay`() {
        val first = Fixture(streamIds = ArrayDeque(listOf("stream-a")))
        val second = Fixture(streamIds = ArrayDeque(listOf("stream-b")))
        val current = clip.copy(start = 1.0, end = 3.0)
        val next = clip.copy(fragmentId = "next", start = 3.0, end = 5.0)
        first.sender.offerActive(BOOK_UUID, configuration, current)
        first.transport.complete(0, accepted())
        first.schedulePrediction(current, next, 2_000, 3_000)
        assertTrue(second.transport.requests.isEmpty())
        first.sender.cancel()
        assertTrue(first.playbackScheduler.tasks.single().cancelled)
        second.sender.offerActive(BOOK_UUID, configuration, current)
        assertNotEquals(first.sender.currentStreamId(), second.sender.currentStreamId())
        assertEquals(0L, first.transport.requests.single().sequence())
        assertEquals(0L, second.transport.requests.single().sequence())
    }

    @Test
    fun `task dismissal keeps only active playback service alive`() {
        assertTrue(keepPlaybackServiceAfterTaskRemoved(isPlaying = true))
        assertFalse(keepPlaybackServiceAfterTaskRemoved(isPlaying = false))
    }

    @Test
    fun `reconciled configuration delivers from background playback and publishes diagnostics`() {
        val collector = KoreaderBenchmarkCollector().apply { configure("background") }
        val fixture = Fixture(
            streamIds = ArrayDeque(listOf("background-stream")),
            collector = collector,
        )
        assertTrue(keepPlaybackServiceAfterTaskRemoved(isPlaying = true))

        fixture.sender.offerActive(BOOK_UUID, configuration, clip)
        val request = fixture.transport.requests.single()
        assertEquals("http://receiver:8080/api/v1/locator", request.url)
        assertTrue(request.payload.contains("\"bookId\":\"${configuration.receiverBookId}\""))
        assertTrue(request.payload.contains("\"streamId\":\"background-stream\""))

        fixture.transport.complete(0, accepted())
        assertEquals("success", fixture.statuses.last().phase)
        assertEquals(BOOK_UUID, fixture.statuses.last().bookUuid)
        assertEquals(0L, fixture.statuses.last().sequence)
        assertEquals(1, collector.snapshot().size)
    }

    @Test
    fun `collects monotonic sender timing and pending replacement without private content`() {
        val clockValues = ArrayDeque(listOf(101L, 102L, 103L, 104L, 105L, 106L))
        val collector = KoreaderBenchmarkCollector()
        collector.configure("warm_same_page", mapOf(
            "deviceId" to "pixel", "model" to "Pixel 9a",
            "osVersion" to "16", "buildId" to "test-build",
        ))
        val fixture = Fixture(collector = collector, elapsedMs = { clockValues.removeFirst() })

        fixture.sender.offerActive(BOOK_UUID, configuration, clip, 90L, 100L)
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0, end = 3.0), 100L, 101L)
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 3.0, end = 5.0), 101L, 102L)

        val replaced = collector.snapshot().single()
        assertEquals("replaced", replaced["result"])
        assertEquals(1L, replaced["sequence"])
        assertEquals(1_000L, replaced["clipDurationMs"])
        val replacedTiming = replaced["timing"] as Map<*, *>
        assertEquals(2L, replacedTiming["replacedBySequence"])
        assertNull(replacedTiming["transportStartElapsedMs"])
        assertFalse(replaced.toString().contains("chapter"))
        assertFalse(replaced.toString().contains(configuration.receiverBookId))

        fixture.transport.complete(0, accepted())
        val applied = collector.snapshot()[1]
        val timing = applied["timing"] as Map<*, *>
        assertEquals("applied", applied["result"])
        assertEquals(90L, timing["expectedBoundaryElapsedMs"])
        assertEquals(100L, timing["callbackElapsedMs"])
        assertEquals(101L, timing["offerElapsedMs"])
        assertEquals(102L, timing["transportStartElapsedMs"])
        assertEquals(105L, timing["transportCompleteElapsedMs"])
    }

    @Test
    fun `benchmark collection is disabled by default and bounded when enabled`() {
        val collector = KoreaderBenchmarkCollector(maximumRecords = 2)
        val timing = KoreaderSenderBenchmarkTiming("stream", 1, 1_000, 1, 2, 3)
        collector.record(timing, "applied")
        assertTrue(collector.snapshot().isEmpty())

        collector.configure("burst")
        repeat(3) { collector.record(timing.copy(sequence = it.toLong()), "applied") }
        assertEquals(listOf(1L, 2L), collector.snapshot().map { it["sequence"] })
        collector.configure(null)
        assertTrue(collector.snapshot().isEmpty())
    }

    @Test
    fun `disabled benchmark avoids timing work while pending delivery still coalesces`() {
        var clockReads = 0
        val fixture = Fixture(elapsedMs = { clockReads += 1; clockReads.toLong() })

        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 1.0))
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 2.0))
        fixture.sender.offerActive(BOOK_UUID, configuration, clip.copy(start = 3.0))

        assertEquals(0, clockReads)
        assertEquals(1, fixture.transport.requests.size)
        fixture.transport.complete(0, accepted())
        assertEquals(2, fixture.transport.requests.size)
        assertEquals(2L, fixture.transport.requests.last().sequence())
    }

    private inner class Fixture(
        streamIds: ArrayDeque<String> = ArrayDeque((1..10).map { "stream-$it" }),
        collector: KoreaderBenchmarkCollector? = null,
        elapsedMs: () -> Long = { 0L },
    ) {
        val transport = FakeTransport()
        val scheduler = FakeScheduler()
        val playbackScheduler = FakePlaybackScheduler()
        val statuses = mutableListOf<KoreaderSyncStatus>()
        val sender = KoreaderSyncSender(
            transport,
            scheduler,
            createStreamId = { streamIds.removeFirst() },
            elapsedMs = elapsedMs,
            benchmark = collector,
            onStatus = statuses::add,
        )

        fun exhaustReachability() {
            repeat(KoreaderSyncSender.MAX_REACHABILITY_ATTEMPTS) { index ->
                transport.complete(index, KoreaderTransportResult.Timeout("timeout"))
                if (index < KoreaderSyncSender.MAX_REACHABILITY_ATTEMPTS - 1) scheduler.runNext()
            }
        }


        fun schedulePrediction(
            current: OverlayPar,
            next: OverlayPar,
            playbackPositionMs: Long,
            boundaryPositionMs: Long,
            playbackSpeed: Float = 1f,
        ) = sender.schedulePreemption(
            BOOK_UUID, configuration, current, next, playbackPositionMs, boundaryPositionMs,
            isPlaying = true, playbackSpeed = playbackSpeed, verifiedConfiguration = true,
            playbackScheduler = playbackScheduler,
        )
    }

    private data class Request(
        val url: String,
        val payload: String,
        val callback: (KoreaderTransportResult) -> Unit,
        var cancelled: Boolean = false,
    ) {
        fun sequence(): Long = Regex("\"sequence\":(\\d+)").find(payload)!!.groupValues[1].toLong()
        fun streamId(): String = Regex("\"streamId\":\"([^\"]+)\"").find(payload)!!.groupValues[1]
    }

    private class FakeTransport : KoreaderTransport {
        val requests = mutableListOf<Request>()

        override fun post(
            url: String,
            payload: String,
            callback: (KoreaderTransportResult) -> Unit,
        ): KoreaderCancelable {
            val request = Request(url, payload, callback)
            requests += request
            return KoreaderCancelable { request.cancelled = true }
        }

        fun complete(index: Int, result: KoreaderTransportResult) {
            requests[index].callback(result)
        }
    }

    private data class ScheduledTask(
        val action: () -> Unit,
        var cancelled: Boolean = false,
    )

    private class FakeScheduler : KoreaderScheduler {
        val delays = mutableListOf<Long>()
        val tasks = mutableListOf<ScheduledTask>()

        override fun schedule(delaySeconds: Long, action: () -> Unit): KoreaderCancelable {
            delays += delaySeconds
            val task = ScheduledTask(action)
            tasks += task
            return KoreaderCancelable { task.cancelled = true }
        }

        fun runNext() {
            val task = tasks.first { !it.cancelled }
            task.cancelled = true
            task.action()
        }
    }

    private class FakePlaybackScheduler : KoreaderPlaybackScheduler {
        data class PlaybackTask(val action: (Long) -> Unit, var cancelled: Boolean = false)

        val positions = mutableListOf<Long>()
        val tasks = mutableListOf<PlaybackTask>()

        override fun schedule(positionMs: Long, action: (Long) -> Unit): KoreaderCancelable {
            positions += positionMs
            val task = PlaybackTask(action)
            tasks += task
            return KoreaderCancelable { task.cancelled = true }
        }

        fun runNext(observedPositionMs: Long) {
            val task = tasks.first { !it.cancelled }
            task.cancelled = true
            task.action(observedPositionMs)
        }
    }

    private fun accepted() = KoreaderTransportResult.Http(
        200,
        "{\"result\":{\"status\":\"applied\"}}",
    )

    private fun wrongBook() = KoreaderTransportResult.Http(
        409,
        "{\"ok\":false,\"code\":\"wrong_book\",\"message\":\"Open the expected book\"}",
    )

    companion object {
        private const val BOOK_UUID = "123e4567-e89b-12d3-a456-426614174000"
    }
}
