import {
  type BookPreferences,
  type KoreaderSyncReceiverPreference,
} from "@/database/preferencesTypes"
import {
  type KoreaderSyncStatus,
  type NativeKoreaderSyncConfiguration,
} from "@/modules/readium/src/ReadiumModule"
import { type UUID } from "@/uuid"

import { isMatchForReceiver, resolveKoreaderSyncConfiguration } from "./config"

type EligibleBook = {
  uuid: UUID
  readaloud?: { downloadStatus?: string | null } | null
}

export async function reconcileNativeKoreaderSyncConfigurations({
  books,
  receiver,
  loadPreferences,
  savePreferences,
  replaceAll,
}: {
  books: EligibleBook[]
  receiver: KoreaderSyncReceiverPreference | null
  loadPreferences(bookUuid: UUID): Promise<BookPreferences>
  savePreferences?(
    bookUuid: UUID,
    preferences: NonNullable<BookPreferences["koreaderSync"]>,
  ): Promise<unknown>
  replaceAll(
    configurations: NativeKoreaderSyncConfiguration[],
  ): Promise<unknown>
}) {
  const configurations: NativeKoreaderSyncConfiguration[] = []
  for (const book of books) {
    const raw = (await loadPreferences(book.uuid)).koreaderSync
    const stored = resolveKoreaderSyncConfiguration(book.uuid, raw)
    if (
      savePreferences &&
      raw &&
      typeof raw === "object" &&
      "receiverBaseUrl" in raw
    ) {
      await savePreferences(book.uuid, stored)
    }
    if (!receiver || book.readaloud?.downloadStatus !== "DOWNLOADED") {
      if (savePreferences && stored.enabled) {
        await savePreferences(book.uuid, { ...stored, enabled: false })
      }
      continue
    }
    if (
      !stored.enabled ||
      !isMatchForReceiver(stored, receiver.receiverInstanceId)
    ) {
      if (savePreferences && stored.enabled) {
        await savePreferences(book.uuid, { ...stored, enabled: false })
      }
      continue
    }
    configurations.push({
      bookUuid: book.uuid,
      enabled: true,
      receiverBaseUrl: receiver.baseUrl,
      receiverInstanceId: receiver.receiverInstanceId,
      receiverBookId: stored.receiverBookId,
    })
  }
  await replaceAll(configurations)
}

export async function hydrateNativeKoreaderSyncStatus(
  getStatus: () => Promise<KoreaderSyncStatus>,
  onStatus: (status: KoreaderSyncStatus) => void,
) {
  onStatus(await getStatus())
}

export function retryNativeKoreaderSync(retry: () => Promise<void>) {
  return retry()
}
