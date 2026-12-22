package expo.modules.readium

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

data class KoreaderSyncConfiguration(
    val enabled: Boolean,
    val receiverBaseUrl: String,
    val receiverInstanceId: String,
    val receiverBookId: String,
)

internal class KoreaderConfigurationCache(
    private val load: (String) -> KoreaderSyncConfiguration?,
) {
    private var bookUuid: String? = null
    private var configuration: KoreaderSyncConfiguration? = null

    @Synchronized
    fun get(requestedBookUuid: String): KoreaderSyncConfiguration? {
        if (bookUuid != requestedBookUuid) {
            bookUuid = requestedBookUuid
            configuration = load(requestedBookUuid)
        }
        return configuration
    }

    @Synchronized
    fun invalidate() {
        bookUuid = null
        configuration = null
    }
}

data class KoreaderSyncStatus(
    val phase: String,
    val retryScheduled: Boolean = false,
    val bookUuid: String? = null,
    val receiverBookId: String? = null,
    val streamId: String? = null,
    val sequence: Long? = null,
    val httpStatus: Int? = null,
    val diagnostic: String? = null,
) {
    fun toMap(): Map<String, Any> = buildMap {
        put("phase", phase)
        put("retryScheduled", retryScheduled)
        bookUuid?.let { put("bookUuid", it) }
        receiverBookId?.let { put("receiverBookId", it) }
        streamId?.let { put("streamId", it) }
        sequence?.let { put("sequence", it) }
        httpStatus?.let { put("httpStatus", it) }
        diagnostic?.let { put("diagnostic", it) }
    }
}

object KoreaderSyncStore {
    private const val PREFERENCES = "storyteller_koreader_sync"
    private const val CONFIGURATIONS = "configurations_v2"
    private const val LEGACY_CONFIGURATIONS = "configurations"
    private const val STATUS = "latest_status"
    private const val MAX_IDENTIFIER_LENGTH = 160
    private const val MAX_DIAGNOSTIC_LENGTH = 400
    private val phases = setOf(
        "sending", "scheduled-retry", "success", "receiver-error",
        "timeout", "network-error", "session-paused", "wrong-book-blocked", "idle",
    )
    private val configurationObservers = CopyOnWriteArraySet<() -> Unit>()
    private val statusObservers = CopyOnWriteArraySet<(KoreaderSyncStatus) -> Unit>()
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun set(context: Context, bookUuid: String, configuration: KoreaderSyncConfiguration) {
        validateBookUuid(bookUuid)
        val validated = validateConfiguration(configuration)
        val configurations = readConfigurations(context).toMutableMap()
        configurations[bookUuid] = validated
        persistConfigurations(context, configurations)
        configurationObservers.forEach { it() }
    }

    @Synchronized
    fun remove(context: Context, bookUuid: String) {
        validateBookUuid(bookUuid)
        val configurations = readConfigurations(context).toMutableMap()
        if (configurations.remove(bookUuid) != null) {
            persistConfigurations(context, configurations)
            configurationObservers.forEach { it() }
        }
    }

    @Synchronized
    fun replaceAll(context: Context, configurations: Map<String, KoreaderSyncConfiguration>) {
        val validated = configurations.mapValues { (bookUuid, configuration) ->
            validateBookUuid(bookUuid)
            validateConfiguration(configuration)
        }
        persistConfigurations(context, validated, clearLegacy = true)
        configurationObservers.forEach { it() }
    }

    @Synchronized
    fun get(context: Context, bookUuid: String): KoreaderSyncConfiguration? =
        readConfigurations(context)[bookUuid]

    fun observeConfigurations(observer: () -> Unit): AutoCloseable {
        configurationObservers.add(observer)
        return AutoCloseable { configurationObservers.remove(observer) }
    }

    @Synchronized
    fun setStatus(context: Context, value: KoreaderSyncStatus) {
        require(value.phase in phases) { "Invalid synchronization phase" }
        val status = value.copy(
            bookUuid = value.bookUuid?.take(MAX_IDENTIFIER_LENGTH),
            receiverBookId = value.receiverBookId?.take(MAX_IDENTIFIER_LENGTH),
            streamId = value.streamId?.take(MAX_IDENTIFIER_LENGTH),
            diagnostic = value.diagnostic?.take(MAX_DIAGNOSTIC_LENGTH),
        )
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(STATUS, statusToJson(status).toString())
            .commit()
        statusObservers.forEach { it(status) }
    }

    @Synchronized
    fun getStatus(context: Context): KoreaderSyncStatus {
        val raw = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString(STATUS, null) ?: return KoreaderSyncStatus("idle")
        return runCatching { statusFromJson(json.parseToJsonElement(raw).jsonObject) }
            .getOrDefault(KoreaderSyncStatus("idle"))
    }

    fun observeStatus(observer: (KoreaderSyncStatus) -> Unit): AutoCloseable {
        statusObservers.add(observer)
        return AutoCloseable { statusObservers.remove(observer) }
    }

    internal fun validateConfiguration(value: KoreaderSyncConfiguration): KoreaderSyncConfiguration {
        val receiverBaseUrl = value.receiverBaseUrl.trim()
        val receiverInstanceId = value.receiverInstanceId.trim().lowercase()
        val receiverBookId = value.receiverBookId.trim()
        val uri = runCatching { URI(receiverBaseUrl) }
            .getOrElse { throw IllegalArgumentException("receiverBaseUrl must be a complete HTTP URL") }
        require(uri.scheme.equals("http", ignoreCase = true) && !uri.host.isNullOrBlank()) {
            "receiverBaseUrl must be a complete HTTP URL"
        }
        require(value.enabled) { "Only enabled configurations may be stored natively" }
        require(runCatching { UUID.fromString(receiverInstanceId) }.isSuccess) {
            "receiverInstanceId must be a UUID"
        }
        require(receiverBookId.isNotEmpty()) { "receiverBookId must not be empty" }
        require(receiverBookId.matches(Regex("^kss1:[0-9a-f]{64}$"))) {
            "receiverBookId must be a protocol-v1 receiver key"
        }
        return value.copy(
            receiverBaseUrl = uri.toASCIIString().trimEnd('/'),
            receiverInstanceId = receiverInstanceId,
            receiverBookId = receiverBookId,
        )
    }

    private fun validateBookUuid(bookUuid: String) {
        require(runCatching { UUID.fromString(bookUuid) }.isSuccess) { "bookUuid must be a UUID" }
    }

    private fun readConfigurations(context: Context): Map<String, KoreaderSyncConfiguration> {
        val raw = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString(CONFIGURATIONS, null) ?: return emptyMap()
        return runCatching {
            json.parseToJsonElement(raw).jsonObject.mapValues { (_, element) ->
                val item = element.jsonObject
                KoreaderSyncConfiguration(
                    enabled = item.getValue("enabled").jsonPrimitive.boolean,
                    receiverBaseUrl = item.getValue("receiverBaseUrl").jsonPrimitive.content,
                    receiverInstanceId = item.getValue("receiverInstanceId").jsonPrimitive.content,
                    receiverBookId = item.getValue("receiverBookId").jsonPrimitive.content,
                )
            }
        }.getOrDefault(emptyMap())
    }

    private fun persistConfigurations(
        context: Context,
        configurations: Map<String, KoreaderSyncConfiguration>,
        clearLegacy: Boolean = false,
    ) {
        val snapshot = buildJsonObject {
            configurations.forEach { (bookUuid, configuration) ->
                put(bookUuid, buildJsonObject {
                    put("enabled", configuration.enabled)
                    put("receiverBaseUrl", configuration.receiverBaseUrl)
                    put("receiverInstanceId", configuration.receiverInstanceId)
                    put("receiverBookId", configuration.receiverBookId)
                })
            }
        }
        val edit = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(CONFIGURATIONS, snapshot.toString())
        if (clearLegacy) edit.remove(LEGACY_CONFIGURATIONS)
        check(edit.commit()) {
            "Unable to persist synchronization configuration"
        }
    }

    private fun statusToJson(status: KoreaderSyncStatus): JsonObject = buildJsonObject {
        put("phase", status.phase)
        put("retryScheduled", status.retryScheduled)
        status.bookUuid?.let { put("bookUuid", it) }
        status.receiverBookId?.let { put("receiverBookId", it) }
        status.streamId?.let { put("streamId", it) }
        status.sequence?.let { put("sequence", it) }
        status.httpStatus?.let { put("httpStatus", it) }
        status.diagnostic?.let { put("diagnostic", it) }
    }

    private fun statusFromJson(value: JsonObject): KoreaderSyncStatus {
        val phase = value["phase"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it in phases } ?: "idle"
        return KoreaderSyncStatus(
            phase = phase,
            retryScheduled = value["retryScheduled"]?.jsonPrimitive?.content == "true",
            bookUuid = value["bookUuid"]?.jsonPrimitive?.contentOrNull,
            receiverBookId = value["receiverBookId"]?.jsonPrimitive?.contentOrNull,
            streamId = value["streamId"]?.jsonPrimitive?.contentOrNull,
            sequence = value["sequence"]?.jsonPrimitive?.longOrNull,
            httpStatus = value["httpStatus"]?.jsonPrimitive?.intOrNull,
            diagnostic = value["diagnostic"]?.jsonPrimitive?.contentOrNull,
        )
    }
}
