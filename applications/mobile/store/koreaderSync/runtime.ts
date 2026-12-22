import { AppState, Platform } from "react-native"

import {
  getBookPreferences,
  updateBookPreference,
} from "@/database/bookPreferences"
import { getBooks } from "@/database/books"
import { getPreferences } from "@/database/preferences"
import { logger } from "@/logger"
import { Storyteller } from "@/modules/readium"
import { type AppStore } from "@/store/appState"

import {
  hydrateNativeKoreaderSyncStatus,
  reconcileNativeKoreaderSyncConfigurations,
} from "./native"
import { koreaderSyncSlice } from "./slice"

export function startNativeKoreaderSync(store: AppStore) {
  if (Platform.OS !== "android") return

  const onStatus = (
    status: Awaited<ReturnType<typeof Storyteller.getKoreaderSyncStatus>>,
  ) => {
    store.dispatch(koreaderSyncSlice.actions.statusChanged(status))
  }
  const hydrate = () =>
    hydrateNativeKoreaderSyncStatus(
      () => Storyteller.getKoreaderSyncStatus(),
      onStatus,
    ).catch((error: unknown) => logger.error(error))

  Storyteller.addListener("koreaderSyncStatusChanged", onStatus)
  AppState.addEventListener("change", (state) => {
    if (state === "active") void hydrate()
  })
  void hydrate()
  void Promise.all([getBooks(), getPreferences()])
    .then(([books, preferences]) =>
      reconcileNativeKoreaderSyncConfigurations({
        books,
        receiver: preferences.koreaderSyncReceiver,
        loadPreferences: getBookPreferences,
        savePreferences: (bookUuid, value) =>
          updateBookPreference(bookUuid, "koreaderSync", value),
        replaceAll: (configurations) =>
          Storyteller.replaceAllKoreaderSyncConfigurations(configurations),
      }),
    )
    .catch((error: unknown) => logger.error(error))
}
