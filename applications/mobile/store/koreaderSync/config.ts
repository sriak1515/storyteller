import { type KoreaderSyncPreferences } from "@/database/preferencesTypes"
import { type UUID } from "@/uuid"

export const unmatchedKoreaderSyncPreferences: KoreaderSyncPreferences = {
  enabled: false,
  matchedReceiverInstanceId: null,
  receiverBookId: null,
  matchMethod: null,
}

export function resolveKoreaderSyncConfiguration(
  _bookUuid: UUID,
  stored?: unknown,
): KoreaderSyncPreferences {
  if (!stored || typeof stored !== "object") {
    return { ...unmatchedKoreaderSyncPreferences }
  }
  const value = stored as Record<string, unknown>
  const method = value["matchMethod"]
  const instance = value["matchedReceiverInstanceId"]
  const bookId = value["receiverBookId"]
  if (
    (method !== "automatic" && method !== "confirmed") ||
    typeof instance !== "string" ||
    !instance.trim() ||
    typeof bookId !== "string" ||
    !bookId.trim()
  ) {
    // The pilot endpoint/manual-ID shape is deliberately not migrated.
    return { ...unmatchedKoreaderSyncPreferences }
  }
  return {
    enabled: value["enabled"] === true,
    matchedReceiverInstanceId: instance.trim(),
    receiverBookId: bookId.trim(),
    matchMethod: method,
  }
}

type PreferenceWriter = (
  bookUuid: UUID,
  name: "koreaderSync",
  value: KoreaderSyncPreferences,
) => Promise<unknown>

export type NativeConfiguration = {
  enabled: true
  receiverBaseUrl: string
  receiverInstanceId: string
  receiverBookId: string
}

type NativeConfigurationWriter = {
  set(bookUuid: UUID, configuration: NativeConfiguration): Promise<unknown>
  remove(bookUuid: UUID): Promise<unknown>
}

export function isMatchForReceiver(
  configuration: KoreaderSyncPreferences,
  receiverInstanceId: string,
): configuration is KoreaderSyncPreferences & {
  matchedReceiverInstanceId: string
  receiverBookId: string
  matchMethod: "automatic" | "confirmed"
} {
  return (
    configuration.matchedReceiverInstanceId === receiverInstanceId &&
    !!configuration.receiverBookId &&
    !!configuration.matchMethod
  )
}

export async function persistKoreaderSyncConfiguration(
  writePreference: PreferenceWriter,
  writeNativeConfiguration: NativeConfigurationWriter,
  bookUuid: UUID,
  configuration: KoreaderSyncPreferences,
  activeReceiver: { baseUrl: string; receiverInstanceId: string } | null,
) {
  const eligible =
    configuration.enabled &&
    activeReceiver &&
    isMatchForReceiver(configuration, activeReceiver.receiverInstanceId)

  if (!eligible) {
    const disabled = { ...configuration, enabled: false }
    await writePreference(bookUuid, "koreaderSync", disabled)
    await writeNativeConfiguration.remove(bookUuid)
    return disabled
  }

  const disabled = { ...configuration, enabled: false }
  await writePreference(bookUuid, "koreaderSync", disabled)
  try {
    await writeNativeConfiguration.set(bookUuid, {
      enabled: true,
      receiverBaseUrl: activeReceiver.baseUrl,
      receiverInstanceId: activeReceiver.receiverInstanceId,
      receiverBookId: configuration.receiverBookId,
    })
    await writePreference(bookUuid, "koreaderSync", configuration)
    return configuration
  } catch (error) {
    await writeNativeConfiguration.remove(bookUuid).catch(() => undefined)
    await writePreference(bookUuid, "koreaderSync", disabled).catch(
      () => undefined,
    )
    throw error
  }
}

export async function invalidateKoreaderSyncMatch(
  writePreference: PreferenceWriter,
  writeNativeConfiguration: Pick<NativeConfigurationWriter, "remove">,
  bookUuid: UUID,
) {
  await writePreference(
    bookUuid,
    "koreaderSync",
    unmatchedKoreaderSyncPreferences,
  )
  await writeNativeConfiguration.remove(bookUuid)
}
