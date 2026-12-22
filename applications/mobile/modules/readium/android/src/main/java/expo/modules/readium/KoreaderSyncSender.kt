package expo.modules.readium

import android.os.SystemClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

internal data class KoreaderPreemptionPlan(
    val deadlinePositionMs: Long,
    val wallLeadMs: Long,
    val mediaLeadMs: Long,
    val playbackRate: Float,
    val mediaDurationMs: Double,
    val wallDurationMs: Double,
)

internal object KoreaderPreemptionPolicy {
    const val MIN_DURATION_MS = 2_000L
    const val MIN_LEAD_MS = 250L
    const val MAX_LEAD_MS = 750L
    const val MAX_CALLBACK_DRIFT_MS = 100L
    const val REFERENCE_RTT_MS = 220.0
    const val MIN_PLAYBACK_RATE = 1f
    const val MAX_PLAYBACK_RATE = 2f

    fun plan(
        current: OverlayPar,
        next: OverlayPar,
        playbackPositionMs: Long,
        boundaryPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float,
        verifiedConfiguration: Boolean,
        acknowledgedRttMs: Double?,
    ): KoreaderPreemptionPlan? {
        if (!isPlaying || !supportedRate(playbackSpeed) || !verifiedConfiguration) return null
        if (!wellFormed(current) || !wellFormed(next)) return null
        val mediaDurationMs = (next.end - next.start) * 1_000
        val wallDurationMs = mediaDurationMs / playbackSpeed
        if (wallDurationMs < MIN_DURATION_MS) return null
        val initialLead = if (current.textResource.substringBefore('#') == next.textResource.substringBefore('#')) 650L else 500L
        val rttAdjustment = acknowledgedRttMs?.minus(REFERENCE_RTT_MS) ?: 0.0
        val wallLead = (initialLead + rttAdjustment).roundToLong()
            .coerceIn(MIN_LEAD_MS, MAX_LEAD_MS)
        val mediaLead = (wallLead * playbackSpeed).roundToLong()
        val deadline = boundaryPositionMs - mediaLead
        if (deadline <= playbackPositionMs) return null
        return KoreaderPreemptionPlan(
            deadline, wallLead, mediaLead, playbackSpeed, mediaDurationMs, wallDurationMs,
        )
    }

    fun supportedRate(playbackSpeed: Float): Boolean =
        playbackSpeed.isFinite() && playbackSpeed in MIN_PLAYBACK_RATE..MAX_PLAYBACK_RATE

    fun wellFormed(clip: OverlayPar): Boolean =
        clip.start.isFinite() && clip.end.isFinite() && clip.start >= 0.0 && clip.end > clip.start &&
            clip.audioResource.isNotBlank() && clip.textResource.substringBefore('#').isNotBlank() &&
            clip.fragmentId.trimStart('#').isNotBlank()
}

fun interface KoreaderPlaybackScheduler {
    fun schedule(positionMs: Long, action: (playbackPositionMs: Long) -> Unit): KoreaderCancelable
}

data class KoreaderSyncPayload(
    val bookId: String,
    val streamId: String,
    val sequence: Long,
    val playing: Boolean,
    val href: String? = null,
    val fragment: String? = null,
    val positionMs: Long? = null,
) {
    fun toJson(): String = buildJsonObject {
        put("version", 1)
        put("bookId", bookId)
        put("streamId", streamId)
        put("sequence", sequence)
        if (playing) {
            put("href", requireNotNull(href))
            put("fragment", requireNotNull(fragment))
            put("positionMs", requireNotNull(positionMs))
        }
        put("playing", playing)
    }.toString()
}

object KoreaderSyncProtocol {
    fun active(
        configuration: KoreaderSyncConfiguration,
        streamId: String,
        sequence: Long,
        clip: OverlayPar,
    ): KoreaderSyncPayload = KoreaderSyncPayload(
        bookId = configuration.receiverBookId,
        streamId = streamId,
        sequence = sequence.coerceAtLeast(0),
        href = clip.textResource.substringBefore('#'),
        fragment = clip.fragmentId.trimStart('#'),
        positionMs = (clip.start.coerceAtLeast(0.0) * 1000).roundToLong(),
        playing = true,
    )

    fun inactive(
        configuration: KoreaderSyncConfiguration,
        streamId: String,
        sequence: Long,
    ) = KoreaderSyncPayload(
        bookId = configuration.receiverBookId,
        streamId = streamId,
        sequence = sequence.coerceAtLeast(0),
        playing = false,
    )
}

sealed interface KoreaderTransportResult {
    data class Http(val status: Int, val body: String) : KoreaderTransportResult
    data class NetworkError(val diagnostic: String) : KoreaderTransportResult
    data class Timeout(val diagnostic: String) : KoreaderTransportResult
}

fun interface KoreaderCancelable { fun cancel() }

fun interface KoreaderTransport {
    fun post(url: String, payload: String, callback: (KoreaderTransportResult) -> Unit): KoreaderCancelable
}

fun interface KoreaderScheduler {
    fun schedule(delaySeconds: Long, action: () -> Unit): KoreaderCancelable
}

internal fun isRetryable(result: KoreaderTransportResult): Boolean = when (result) {
    is KoreaderTransportResult.NetworkError, is KoreaderTransportResult.Timeout -> true
    is KoreaderTransportResult.Http -> false
}

internal fun retryDelaySeconds(attempts: Int): Long =
    listOf(2L, 5L, 15L, 30L).getOrElse((attempts - 1).coerceAtLeast(0)) { 60L }

data class KoreaderSenderBenchmarkTiming(
    val streamId: String,
    val sequence: Long,
    val clipDurationMs: Long,
    val expectedBoundaryElapsedMs: Long,
    val callbackElapsedMs: Long,
    val offerElapsedMs: Long,
    val playbackRate: Float? = null,
    val mediaDurationMs: Double? = null,
    val wallDurationMs: Double? = null,
    val wallFloorEligible: Boolean? = null,
    val preempted: Boolean = false,
    val wallLeadMs: Long? = null,
    val mediaLeadMs: Long? = null,
    val callbackDriftWallMs: Double? = null,
    var transportStartElapsedMs: Long? = null,
    var transportCompleteElapsedMs: Long? = null,
    var replacedBySequence: Long? = null,
    var recorded: Boolean = false,
)

class KoreaderBenchmarkCollector(private val maximumRecords: Int = 512) {
    private var scenario: String? = null
    private var device = emptyMap<String, String>()
    private val records = ArrayDeque<Map<String, Any?>>()

    @Synchronized
    fun configure(scenario: String?, device: Map<String, String> = emptyMap()) {
        this.scenario = scenario?.trim()?.take(64)?.takeIf { it.isNotEmpty() }
        this.device = device.mapValues { (_, value) -> value.take(160) }
        records.clear()
    }

    @Synchronized
    fun isEnabled() = scenario != null

    @Synchronized
    fun record(timing: KoreaderSenderBenchmarkTiming, result: String) {
        val activeScenario = scenario ?: return
        records.addLast(mapOf(
            "schemaVersion" to 1,
            "scenario" to activeScenario,
            "streamId" to timing.streamId.take(160),
            "sequence" to timing.sequence,
            "clipDurationMs" to timing.clipDurationMs,
            "playbackRate" to timing.playbackRate,
            "mediaDurationMs" to timing.mediaDurationMs,
            "wallDurationMs" to timing.wallDurationMs,
            "wallFloorEligible" to timing.wallFloorEligible,
            "preempted" to timing.preempted,
            "device" to device,
            "result" to result.take(32),
            "timing" to mapOf(
                "expectedBoundaryElapsedMs" to timing.expectedBoundaryElapsedMs,
                "wallLeadMs" to timing.wallLeadMs,
                "mediaLeadMs" to timing.mediaLeadMs,
                "callbackDriftWallMs" to timing.callbackDriftWallMs,
                "callbackElapsedMs" to timing.callbackElapsedMs,
                "offerElapsedMs" to timing.offerElapsedMs,
                "transportStartElapsedMs" to timing.transportStartElapsedMs,
                "transportCompleteElapsedMs" to timing.transportCompleteElapsedMs,
                "replacedBySequence" to timing.replacedBySequence,
            ),
        ))
        while (records.size > maximumRecords) records.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<Map<String, Any?>> = records.toList()
}

object KoreaderBenchmarkEvidence {
    val collector = KoreaderBenchmarkCollector()
}

class KoreaderSyncSender(
    private val transport: KoreaderTransport,
    private val scheduler: KoreaderScheduler,
    private val createStreamId: () -> String = { UUID.randomUUID().toString() },
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val benchmark: KoreaderBenchmarkCollector? = null,
    private val onStatus: (KoreaderSyncStatus) -> Unit,
) {
    private enum class BlockedPhase { NONE, SESSION_PAUSED, WRONG_BOOK }

    private data class SessionKey(
        val bookUuid: String,
        val receiverInstanceId: String,
        val receiverBookId: String,
    )

    private data class Delivery(
        val bookUuid: String,
        val receiverBaseUrl: String,
        val payload: KoreaderSyncPayload,
        val releaseAfterFinal: Boolean,
        val correction: Boolean = false,
        val benchmarkTiming: KoreaderSenderBenchmarkTiming? = null,
        var transportStartedElapsedMs: Long? = null,
    )

    private data class Prediction(
        val token: Any,
        val clip: OverlayPar,
        val deadlinePositionMs: Long,
        val cancelable: KoreaderCancelable,
        var sent: Boolean = false,
    )

    private var sessionKey: SessionKey? = null
    private var configuration: KoreaderSyncConfiguration? = null
    private var streamId = ""
    private var nextSequence = 0L
    private var pending: Delivery? = null
    private var inFlight: Delivery? = null
    private var request: KoreaderCancelable? = null
    private var retry: KoreaderCancelable? = null
    private var generation = 0L
    private var reachabilityAttempts = 0
    private var blockedPhase = BlockedPhase.NONE
    private var prediction: Prediction? = null
    private var offeringPrediction = false
    private var preemptionDisabled = false
    private var acknowledgedRttMs: Double? = null
    private var correctionPending = false
    private var offeringCorrection = false
    private var postCorrectionPending: Delivery? = null
    private var afterCorrection: (() -> Unit)? = null
    private var preemptionRevision = 0L

    @Synchronized
    fun schedulePreemption(
        bookUuid: String,
        config: KoreaderSyncConfiguration,
        current: OverlayPar,
        next: OverlayPar,
        playbackPositionMs: Long,
        boundaryPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float,
        verifiedConfiguration: Boolean,
        playbackScheduler: KoreaderPlaybackScheduler,
    ): Boolean {
        cancelUnsentPrediction()
        if (preemptionDisabled || !config.enabled) return false
        ensureSession(bookUuid, config)
        if (correctionPending) return false
        val plan = KoreaderPreemptionPolicy.plan(
            current, next, playbackPositionMs, boundaryPositionMs, isPlaying, playbackSpeed,
            verifiedConfiguration, acknowledgedRttMs,
        ) ?: run {
            if (!KoreaderPreemptionPolicy.wellFormed(current) || !KoreaderPreemptionPolicy.wellFormed(next)) {
                disablePreemption()
            }
            return false
        }
        val token = Any()
        val cancelable = playbackScheduler.schedule(plan.deadlinePositionMs) { observedPositionMs ->
            synchronized(this) {
                val scheduled = prediction
                if (scheduled?.token !== token || scheduled.sent) return@synchronized
                val callbackDriftWallMs = kotlin.math.abs(observedPositionMs - plan.deadlinePositionMs) /
                    plan.playbackRate.toDouble()
                if (callbackDriftWallMs > KoreaderPreemptionPolicy.MAX_CALLBACK_DRIFT_MS) {
                    disablePreemption()
                    return@synchronized
                }
                if (inFlight != null || retry != null || blockedPhase != BlockedPhase.NONE) {
                    prediction = null
                    return@synchronized
                }
                scheduled.sent = true
                offeringPrediction = true
                try {
                    val observedElapsedMs = elapsedMs()
                    val boundaryRemainingWallMs = (
                        (plan.deadlinePositionMs + plan.mediaLeadMs - observedPositionMs) /
                            plan.playbackRate.toDouble()
                    ).coerceAtLeast(0.0).roundToLong()
                    offerActive(
                        bookUuid,
                        config,
                        next,
                        expectedBoundaryElapsedMs = observedElapsedMs + boundaryRemainingWallMs,
                        callbackElapsedMs = observedElapsedMs,
                        preemptionPlan = plan,
                        callbackDriftWallMs = callbackDriftWallMs,
                    )
                } finally {
                    offeringPrediction = false
                }
            }
        }
        val scheduled = Prediction(token, next, plan.deadlinePositionMs, cancelable)
        prediction = scheduled
        return true
    }

    @Synchronized
    fun invalidatePreemption(
        actual: (() -> Unit)? = null,
        unsupportedState: Boolean = false,
        afterCorrection: (() -> Unit)? = null,
        dispatchAfterCorrection: (() -> Unit) -> Unit = { it() },
    ): Boolean {
        val revision = ++preemptionRevision
        val attemptGeneration = generation
        val guardedReevaluation = afterCorrection?.let { action ->
            {
                dispatchAfterCorrection {
                    synchronized(this) {
                        // Completion may be queued on the player looper while a newer
                        // playback event or session cancellation invalidates this work.
                        if (revision == preemptionRevision && attemptGeneration == generation &&
                            sessionKey != null && !preemptionDisabled && !correctionPending
                        ) action()
                    }
                }
            }
        }
        if (correctionPending) {
            this.afterCorrection = guardedReevaluation
            actual?.invoke()
            return true
        }
        val wasSent = prediction?.sent == true
        prediction?.cancelable?.cancel()
        prediction = null
        this.afterCorrection = null
        if (unsupportedState) disablePreemption()
        if (wasSent) {
            correctionPending = true
            this.afterCorrection = guardedReevaluation
            offeringCorrection = true
            try {
                actual?.invoke()
            } finally {
                offeringCorrection = false
            }
            if (inFlight?.correction != true && pending?.correction != true) {
                resolveCorrection(reevaluate = true)
            }
        }
        return wasSent
    }

    @Synchronized
    internal fun currentPreemptionLeadMs(sameResource: Boolean): Long =
        ((if (sameResource) 650.0 else 500.0) +
            (acknowledgedRttMs?.minus(KoreaderPreemptionPolicy.REFERENCE_RTT_MS) ?: 0.0)).roundToLong()
            .coerceIn(KoreaderPreemptionPolicy.MIN_LEAD_MS, KoreaderPreemptionPolicy.MAX_LEAD_MS)

    @Synchronized
    internal fun isPreemptionEnabled() = !preemptionDisabled

    @Synchronized
    internal fun offerActive(
        bookUuid: String,
        config: KoreaderSyncConfiguration,
        clip: OverlayPar,
        expectedBoundaryElapsedMs: Long? = null,
        callbackElapsedMs: Long? = null,
        playbackRate: Float = 1f,
        preemptionPlan: KoreaderPreemptionPlan? = null,
        callbackDriftWallMs: Double? = null,
    ) {
        if (!config.enabled) {
            cancel()
            return
        }
        ensureSession(bookUuid, config)
        if (!offeringPrediction && prediction?.sent == true) {
            if (!offeringCorrection && prediction?.clip == clip) {
                prediction = null
                return
            }
            prediction = null
        }
        val payload = KoreaderSyncProtocol.active(config, streamId, nextSequence++, clip)
        offer(Delivery(
            bookUuid,
            config.receiverBaseUrl,
            payload,
            releaseAfterFinal = false,
            correction = offeringCorrection,
            benchmarkTiming = benchmarkTiming(
                payload, clip, expectedBoundaryElapsedMs, callbackElapsedMs,
                playbackRate, preemptionPlan, callbackDriftWallMs,
            ),
        ))
    }

    @Synchronized
    fun offerInactive(releaseAfterFinal: Boolean) {
        val key = sessionKey ?: return
        val config = configuration ?: return
        val latestInactive = pending?.takeUnless { it.payload.playing }
            ?: inFlight?.takeUnless { it.payload.playing }
        if (latestInactive != null && (!releaseAfterFinal || latestInactive.releaseAfterFinal)) return
        val payload = KoreaderSyncProtocol.inactive(config, streamId, nextSequence++)
        val observedElapsedMs = if (benchmark?.isEnabled() == true) elapsedMs() else 0L
        val delivery = Delivery(
            key.bookUuid,
            config.receiverBaseUrl,
            payload,
            releaseAfterFinal,
            correction = offeringCorrection,
            benchmarkTiming = benchmarkTiming(payload, 0.0, observedElapsedMs, observedElapsedMs),
        )
        if (releaseAfterFinal && blockedPhase != BlockedPhase.NONE) {
            pending = delivery
            endSession()
            return
        }
        offer(delivery)
    }

    @Synchronized
    fun retryActive(bookUuid: String, config: KoreaderSyncConfiguration, clip: OverlayPar) {
        startSession(bookUuid, config)
        offer(Delivery(
            bookUuid,
            config.receiverBaseUrl,
            KoreaderSyncProtocol.active(config, streamId, nextSequence++, clip),
            releaseAfterFinal = false,
        ))
    }

    @Synchronized
    fun retryInactive(bookUuid: String, config: KoreaderSyncConfiguration) {
        startSession(bookUuid, config)
        offer(Delivery(
            bookUuid,
            config.receiverBaseUrl,
            KoreaderSyncProtocol.inactive(config, streamId, nextSequence++),
            releaseAfterFinal = false,
        ))
    }

    @Synchronized
    fun retryBlockedActive(bookUuid: String, config: KoreaderSyncConfiguration, clip: OverlayPar) {
        if (blockedPhase == BlockedPhase.NONE) offerActive(bookUuid, config, clip)
        else retryActive(bookUuid, config, clip)
    }

    @Synchronized
    fun retryBlockedInactive() {
        val key = sessionKey ?: return
        val config = configuration ?: return
        if (blockedPhase == BlockedPhase.NONE) offerInactive(releaseAfterFinal = false)
        else retryInactive(key.bookUuid, config)
    }

    @Synchronized
    fun configurationChanged(bookUuid: String, config: KoreaderSyncConfiguration?) {
        preemptionRevision++
        cancelUnsentPrediction()
        val key = sessionKey ?: return
        if (key.bookUuid != bookUuid) return
        if (config == null || !config.enabled || key != sessionKey(bookUuid, config)) {
            if ((config == null || !config.enabled) && prediction?.sent == true) {
                prediction = null
                offerInactive(releaseAfterFinal = true)
                return
            }
            cancel()
            return
        }
        if (configuration?.receiverBaseUrl != config.receiverBaseUrl) cancelWork()
        configuration = config
    }

    @Synchronized
    fun cancel() {
        cancelWork()
        endSession()
        onStatus(KoreaderSyncStatus("idle"))
    }

    @Synchronized
    internal fun currentStreamId(): String? = sessionKey?.let { streamId }

    private fun ensureSession(bookUuid: String, config: KoreaderSyncConfiguration) {
        val key = sessionKey(bookUuid, config)
        if (key == sessionKey) {
            if (configuration?.receiverBaseUrl != config.receiverBaseUrl) cancelWork()
            configuration = config
            return
        }
        cancel()
        initializeSession(key, config)
    }

    private fun startSession(bookUuid: String, config: KoreaderSyncConfiguration) {
        cancelWork()
        endSession()
        initializeSession(sessionKey(bookUuid, config), config)
    }

    private fun sessionKey(bookUuid: String, config: KoreaderSyncConfiguration) = SessionKey(
        bookUuid,
        config.receiverInstanceId,
        config.receiverBookId,
    )

    private fun initializeSession(key: SessionKey, config: KoreaderSyncConfiguration) {
        sessionKey = key
        configuration = config
        streamId = createStreamId()
        nextSequence = 0
        reachabilityAttempts = 0
        blockedPhase = BlockedPhase.NONE
        preemptionDisabled = false
        acknowledgedRttMs = null
    }

    private fun offer(delivery: Delivery) {
        if (correctionPending && !delivery.correction) {
            postCorrectionPending?.benchmarkTiming?.let { timing ->
                if (!timing.recorded) {
                    timing.replacedBySequence = delivery.payload.sequence
                    recordBenchmark(timing, "replaced")
                }
            }
            postCorrectionPending = delivery
            return
        }
        pending?.benchmarkTiming?.let { timing ->
            if (!timing.recorded) {
                timing.replacedBySequence = delivery.payload.sequence
                recordBenchmark(timing, "replaced")
            }
        }
        pending = delivery
        if (inFlight == null && retry == null && blockedPhase == BlockedPhase.NONE) drain()
    }

    private fun drain() {
        val delivery = pending ?: return
        pending = null
        inFlight = delivery
        if (!preemptionDisabled && prediction != null) delivery.transportStartedElapsedMs = elapsedMs()
        delivery.benchmarkTiming?.let { timing ->
            if (timing.transportStartElapsedMs == null) timing.transportStartElapsedMs = elapsedMs()
        }
        val attemptGeneration = generation
        onStatus(statusFor("sending", delivery))
        request = transport.post(
            URL(URL(delivery.receiverBaseUrl), "/api/v1/locator").toString(),
            delivery.payload.toJson(),
        ) { result -> complete(delivery, attemptGeneration, result) }
    }

    @Synchronized
    private fun complete(
        delivery: Delivery,
        attemptGeneration: Long,
        result: KoreaderTransportResult,
    ) {
        if (attemptGeneration != generation || inFlight !== delivery) return
        inFlight = null
        request = null

        if (isWrongBook(result)) {
            disablePreemption()
            finishBenchmark(delivery, "wrong_book")
            blockedPhase = BlockedPhase.WRONG_BOOK
            retry?.cancel()
            retry = null
            pending = pending ?: delivery
            onStatus(statusFor(
                "wrong-book-blocked", delivery,
                httpStatus = (result as KoreaderTransportResult.Http).status,
                diagnostic = diagnostic(result),
            ))
            if (delivery.releaseAfterFinal) endSession()
            if (delivery.correction) resolveCorrection(reevaluate = false)
            return
        }

        val accepted = acceptedStatus(result)
        if (accepted != null) {
            delivery.transportStartedElapsedMs?.let { started ->
                val rtt = (elapsedMs() - started).coerceAtLeast(0).toDouble()
                acknowledgedRttMs = acknowledgedRttMs?.let { 0.75 * it + 0.25 * rtt } ?: rtt
            }
            finishBenchmark(delivery, accepted)
            onStatus(statusFor(
                "success", delivery,
                httpStatus = (result as KoreaderTransportResult.Http).status,
                diagnostic = accepted,
            ))
            if (delivery.correction) resolveCorrection(reevaluate = true)
            else if (pending != null) drain()
            else if (delivery.releaseAfterFinal) endSession()
            return
        }

        if (isRetryable(result)) {
            reachabilityAttempts++
            pending = pending ?: delivery
            if (reachabilityAttempts >= MAX_REACHABILITY_ATTEMPTS) {
                disablePreemption()
                finishBenchmark(delivery, "session_paused")
                blockedPhase = BlockedPhase.SESSION_PAUSED
                retry?.cancel()
                retry = null
                onStatus(statusFor(
                    "session-paused", delivery,
                    httpStatus = (result as? KoreaderTransportResult.Http)?.status,
                    diagnostic = diagnostic(result),
                ))
                if (delivery.releaseAfterFinal) endSession()
                if (delivery.correction) resolveCorrection(reevaluate = false)
                return
            }
            val delay = retryDelaySeconds(reachabilityAttempts)
            onStatus(statusFor(
                "scheduled-retry", delivery, retryScheduled = true,
                httpStatus = (result as? KoreaderTransportResult.Http)?.status,
                diagnostic = diagnostic(result),
            ))
            retry = scheduler.schedule(delay) {
                synchronized(this) {
                    if (attemptGeneration != generation || pending == null) return@synchronized
                    retry = null
                    drain()
                }
            }
            return
        }

        val phase = when (result) {
            is KoreaderTransportResult.Timeout -> "timeout"
            is KoreaderTransportResult.NetworkError -> "network-error"
            is KoreaderTransportResult.Http -> "receiver-error"
        }
        onStatus(statusFor(
            phase, delivery,
            httpStatus = (result as? KoreaderTransportResult.Http)?.status,
            diagnostic = diagnostic(result),
        ))
        finishBenchmark(delivery, phase)
        if (delivery.correction) {
            disablePreemption()
            resolveCorrection(reevaluate = false)
        } else if (pending != null) drain()
        else if (delivery.releaseAfterFinal) endSession()
    }

    private fun cancelWork() {
        preemptionRevision++
        prediction?.cancelable?.cancel()
        prediction = null
        generation++
        request?.cancel()
        retry?.cancel()
        request = null
        retry = null
        pending = null
        inFlight = null
        correctionPending = false
        offeringCorrection = false
        postCorrectionPending = null
        afterCorrection = null
    }

    private fun endSession() {
        preemptionRevision++
        retry?.cancel()
        retry = null
        pending = null
        sessionKey = null
        configuration = null
        streamId = ""
        nextSequence = 0
        reachabilityAttempts = 0
        blockedPhase = BlockedPhase.NONE
        preemptionDisabled = false
        acknowledgedRttMs = null
        correctionPending = false
        offeringCorrection = false
        postCorrectionPending = null
        afterCorrection = null
    }

    private fun cancelUnsentPrediction() {
        prediction?.takeUnless { it.sent }?.let {
            it.cancelable.cancel()
            prediction = null
        }
    }

    private fun disablePreemption() {
        prediction?.takeUnless { it.sent }?.cancelable?.cancel()
        prediction = prediction?.takeIf { it.sent }
        preemptionDisabled = true
    }

    private fun resolveCorrection(reevaluate: Boolean) {
        correctionPending = false
        val reevaluation = afterCorrection
        afterCorrection = null
        if (reevaluate) reevaluation?.invoke()
        postCorrectionPending?.also { postCorrectionPending = null }?.let(::offer)
    }

    private fun statusFor(
        phase: String,
        delivery: Delivery,
        retryScheduled: Boolean = false,
        httpStatus: Int? = null,
        diagnostic: String? = null,
    ) = KoreaderSyncStatus(
        phase = phase,
        retryScheduled = retryScheduled,
        bookUuid = delivery.bookUuid,
        receiverBookId = delivery.payload.bookId,
        streamId = delivery.payload.streamId,
        sequence = delivery.payload.sequence,
        httpStatus = httpStatus,
        diagnostic = diagnostic,
    )

    private fun benchmarkTiming(
        payload: KoreaderSyncPayload,
        clip: OverlayPar,
        expectedBoundaryElapsedMs: Long?,
        callbackElapsedMs: Long?,
        playbackRate: Float = 1f,
        preemptionPlan: KoreaderPreemptionPlan? = null,
        callbackDriftWallMs: Double? = null,
    ) = benchmarkTiming(
        payload,
        (clip.end - clip.start).coerceAtLeast(0.0) * 1_000,
        expectedBoundaryElapsedMs,
        callbackElapsedMs,
        playbackRate,
        preemptionPlan,
        callbackDriftWallMs,
    )

    private fun benchmarkTiming(
        payload: KoreaderSyncPayload,
        mediaDurationMs: Double,
        expectedBoundaryElapsedMs: Long?,
        callbackElapsedMs: Long?,
        playbackRate: Float = 1f,
        preemptionPlan: KoreaderPreemptionPlan? = null,
        callbackDriftWallMs: Double? = null,
    ): KoreaderSenderBenchmarkTiming? {
        if (benchmark?.isEnabled() != true) return null
        val observedElapsedMs = callbackElapsedMs ?: elapsedMs()
        val exactMediaDurationMs = preemptionPlan?.mediaDurationMs ?: mediaDurationMs
        val effectiveRate = preemptionPlan?.playbackRate ?: playbackRate
        val wallDurationMs = exactMediaDurationMs / effectiveRate
        return KoreaderSenderBenchmarkTiming(
            streamId = payload.streamId,
            sequence = payload.sequence,
            clipDurationMs = mediaDurationMs.roundToLong(),
            playbackRate = effectiveRate,
            mediaDurationMs = exactMediaDurationMs,
            wallDurationMs = preemptionPlan?.wallDurationMs ?: wallDurationMs,
            wallFloorEligible = KoreaderPreemptionPolicy.supportedRate(effectiveRate) &&
                wallDurationMs >= KoreaderPreemptionPolicy.MIN_DURATION_MS,
            preempted = preemptionPlan != null,
            wallLeadMs = preemptionPlan?.wallLeadMs,
            mediaLeadMs = preemptionPlan?.mediaLeadMs,
            callbackDriftWallMs = callbackDriftWallMs,
            expectedBoundaryElapsedMs = expectedBoundaryElapsedMs ?: observedElapsedMs,
            callbackElapsedMs = observedElapsedMs,
            offerElapsedMs = elapsedMs(),
        )
    }

    private fun finishBenchmark(delivery: Delivery, result: String) {
        delivery.benchmarkTiming?.let { timing ->
            if (timing.recorded) return
            timing.transportCompleteElapsedMs = elapsedMs()
            recordBenchmark(timing, result)
        }
    }

    private fun recordBenchmark(timing: KoreaderSenderBenchmarkTiming, result: String) {
        benchmark?.record(timing, result)
        timing.recorded = true
    }

    private fun acceptedStatus(result: KoreaderTransportResult): String? {
        if (result !is KoreaderTransportResult.Http || result.status !in 200..299) return null
        return runCatching {
            Json.parseToJsonElement(result.body).jsonObject["result"]?.jsonObject
                ?.get("status")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it == "applied" || it == "ignored" }
        }.getOrNull()
    }

    private fun isWrongBook(result: KoreaderTransportResult): Boolean {
        if (result !is KoreaderTransportResult.Http) return false
        return runCatching {
            val body = Json.parseToJsonElement(result.body).jsonObject
            body["ok"]?.jsonPrimitive?.booleanOrNull == false &&
                body["code"]?.jsonPrimitive?.contentOrNull == "wrong_book"
        }.getOrDefault(false)
    }

    private fun diagnostic(result: KoreaderTransportResult): String = when (result) {
        is KoreaderTransportResult.NetworkError -> result.diagnostic
        is KoreaderTransportResult.Timeout -> result.diagnostic
        is KoreaderTransportResult.Http -> result.body.ifBlank { "Receiver returned an invalid response." }
    }.take(400)

    companion object {
        internal const val MAX_REACHABILITY_ATTEMPTS = 5
    }
}

class AndroidKoreaderScheduler(
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
) : KoreaderScheduler, AutoCloseable {
    override fun schedule(delaySeconds: Long, action: () -> Unit): KoreaderCancelable {
        val future = executor.schedule(action, delaySeconds, TimeUnit.SECONDS)
        return KoreaderCancelable { future.cancel(true) }
    }

    override fun close() {
        executor.shutdownNow()
    }
}

class AndroidKoreaderTransport : KoreaderTransport, AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor()

    override fun post(
        url: String,
        payload: String,
        callback: (KoreaderTransportResult) -> Unit,
    ): KoreaderCancelable {
        var connection: HttpURLConnection? = null
        val future: Future<*> = executor.submit {
            val result = try {
                connection = URL(url).openConnection() as HttpURLConnection
                connection!!.apply {
                    requestMethod = "POST"
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(payload) }
                }
                val status = connection!!.responseCode
                val stream = if (status >= 400) connection!!.errorStream else connection!!.inputStream
                val body = stream?.let {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader ->
                        val chars = CharArray(2_001)
                        val count = reader.read(chars)
                        if (count <= 0) "" else String(chars, 0, count.coerceAtMost(2_000))
                    }
                }.orEmpty()
                KoreaderTransportResult.Http(status, body)
            } catch (error: SocketTimeoutException) {
                KoreaderTransportResult.Timeout(error.message ?: "Synchronization timed out.")
            } catch (error: Exception) {
                KoreaderTransportResult.NetworkError(error.message ?: "Synchronization failed.")
            } finally {
                connection?.disconnect()
            }
            callback(result)
        }
        return KoreaderCancelable {
            connection?.disconnect()
            future.cancel(true)
        }
    }

    override fun close() {
        executor.shutdownNow()
    }
}
