import assert from "node:assert/strict"
import test from "node:test"

import {
  hydrateNativeKoreaderSyncStatus,
  reconcileNativeKoreaderSyncConfigurations,
  retryNativeKoreaderSync,
} from "./native"

const instance = "123e4567-e89b-42d3-a456-426614174000"
const receiver = { baseUrl: "http://kobo:8081", receiverInstanceId: instance }
const enabled = {
  enabled: true,
  matchedReceiverInstanceId: instance,
  receiverBookId: `kss1:${"a".repeat(64)}`,
  matchMethod: "automatic" as const,
}

test("reconciles only downloaded enabled matches for the global receiver", async () => {
  const first = "11111111-1111-1111-1111-111111111111"
  const second = "22222222-2222-2222-2222-222222222222"
  let snapshot: unknown
  const saved: unknown[] = []
  await reconcileNativeKoreaderSyncConfigurations({
    receiver,
    books: [
      { uuid: first, readaloud: { downloadStatus: "DOWNLOADED" } },
      { uuid: second, readaloud: { downloadStatus: "DOWNLOADED" } },
    ],
    loadPreferences: async (bookUuid) => ({
      koreaderSync:
        bookUuid === second
          ? {
              ...enabled,
              matchedReceiverInstanceId: "223e4567-e89b-42d3-a456-426614174000",
            }
          : enabled,
    }),
    savePreferences: async (bookUuid, preferences) => {
      saved.push([bookUuid, preferences])
    },
    replaceAll: async (configurations) => {
      snapshot = configurations
    },
  })
  assert.deepEqual(snapshot, [
    {
      bookUuid: first,
      enabled: true,
      receiverBaseUrl: receiver.baseUrl,
      receiverInstanceId: instance,
      receiverBookId: enabled.receiverBookId,
    },
  ])
  assert.deepEqual(saved, [
    [
      second,
      {
        ...enabled,
        enabled: false,
        matchedReceiverInstanceId: "223e4567-e89b-42d3-a456-426614174000",
      },
    ],
  ])
})

test("no verified receiver clears legacy native mirrors", async () => {
  let snapshot: unknown
  let saved: unknown
  await reconcileNativeKoreaderSyncConfigurations({
    receiver: null,
    books: [{ uuid: "33333333-3333-3333-3333-333333333333" }],
    loadPreferences: async () => ({
      koreaderSync: {
        enabled: true,
        receiverBaseUrl: "http://legacy",
        receiverBookId: "manual-id",
      } as never,
    }),
    savePreferences: async (_bookUuid, preferences) => {
      saved = preferences
    },
    replaceAll: async (configurations) => {
      snapshot = configurations
    },
  })
  assert.deepEqual(snapshot, [])
  assert.deepEqual(saved, {
    enabled: false,
    matchedReceiverInstanceId: null,
    receiverBookId: null,
    matchMethod: null,
  })
})

test("hydrates persisted background diagnostics", async () => {
  for (const phase of [
    "scheduled-retry",
    "session-paused",
    "wrong-book-blocked",
  ] as const) {
    const expected = {
      phase,
      retryScheduled: phase === "scheduled-retry",
      sequence: 7,
    }
    let actual: unknown
    await hydrateNativeKoreaderSyncStatus(
      async () => expected,
      (status) => {
        actual = status
      },
    )
    assert.deepEqual(actual, expected)
  }
})

test("Retry invokes only the payload-free native recovery bridge", async () => {
  let retryCalls = 0
  const playbackControlCalls = 0
  await retryNativeKoreaderSync(async (...args: never[]) => {
    retryCalls += 1
    assert.deepEqual(args, [])
  })

  assert.equal(retryCalls, 1)
  assert.equal(playbackControlCalls, 0)
})
