import assert from "node:assert/strict"
import test from "node:test"

import {
  invalidateKoreaderSyncMatch,
  persistKoreaderSyncConfiguration,
  resolveKoreaderSyncConfiguration,
  unmatchedKoreaderSyncPreferences,
} from "./config"

const bookUuid = "11111111-1111-1111-1111-111111111111"
const instance = "123e4567-e89b-42d3-a456-426614174000"
const bookId = `kss1:${"a".repeat(64)}`
const receiver = { baseUrl: "http://kobo:8081", receiverInstanceId: instance }
const matched = {
  enabled: true,
  matchedReceiverInstanceId: instance,
  receiverBookId: bookId,
  matchMethod: "automatic" as const,
}

test("defaults new and legacy pilot preferences to disabled and unmatched", () => {
  assert.deepEqual(
    resolveKoreaderSyncConfiguration(bookUuid),
    unmatchedKoreaderSyncPreferences,
  )
  assert.deepEqual(
    resolveKoreaderSyncConfiguration(bookUuid, {
      enabled: true,
      receiverBaseUrl: "http://legacy",
      receiverBookId: "manual-id",
    }),
    unmatchedKoreaderSyncPreferences,
  )
})

test("disable and offline re-enable retain a same-instance match", async () => {
  const preferences: unknown[] = []
  const native: unknown[] = []
  const writePreference = async (...args: unknown[]) => preferences.push(args)
  const writer = {
    set: async (...args: unknown[]) => native.push(["set", ...args]),
    remove: async (...args: unknown[]) => native.push(["remove", ...args]),
  }
  const disabled = await persistKoreaderSyncConfiguration(
    writePreference,
    writer,
    bookUuid,
    { ...matched, enabled: false },
    receiver,
  )
  assert.equal(disabled.enabled, false)
  assert.equal(disabled.receiverBookId, bookId)
  await persistKoreaderSyncConfiguration(
    writePreference,
    writer,
    bookUuid,
    matched,
    receiver,
  )
  assert.equal(
    native.filter((call) => (call as unknown[])[0] === "set").length,
    1,
  )
  assert.equal((preferences.at(-1) as unknown[])[2], matched)
})

test("native persistence failure leaves delivery disabled", async () => {
  const saved: unknown[] = []
  await assert.rejects(
    persistKoreaderSyncConfiguration(
      async (_uuid, _name, value) => saved.push(value),
      {
        set: async () => {
          throw new Error("disk full")
        },
        remove: async () => undefined,
      },
      bookUuid,
      matched,
      receiver,
    ),
    /disk full/,
  )
  assert.equal((saved.at(-1) as typeof matched).enabled, false)
})

test("publication invalidation clears match fields and native delivery", async () => {
  let saved: unknown
  let removed = false
  await invalidateKoreaderSyncMatch(
    async (_uuid, _name, value) => {
      saved = value
    },
    {
      remove: async () => {
        removed = true
      },
    },
    bookUuid,
  )
  assert.deepEqual(saved, unmatchedKoreaderSyncPreferences)
  assert.equal(removed, true)
})
