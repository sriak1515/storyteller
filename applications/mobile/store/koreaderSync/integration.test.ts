import assert from "node:assert/strict"
import { createHash } from "node:crypto"
import test from "node:test"

import { type KoreaderSyncPreferences } from "@/database/preferencesTypes"
import { type ReadiumClip } from "@/modules/readium/src/Readium.types"
import { type UUID } from "@/uuid"

import {
  invalidateKoreaderSyncMatch,
  persistKoreaderSyncConfiguration,
  unmatchedKoreaderSyncPreferences,
} from "./config"
import { confirmKoreaderMatch, requestKoreaderMatch } from "./match"
import {
  hydrateNativeKoreaderSyncStatus,
  reconcileNativeKoreaderSyncConfigurations,
} from "./native"
import { activateKoreaderReceiver, verifyKoreaderReceiver } from "./receiver"
import { koreaderSyncSlice } from "./slice"
import {
  cardActionLabels,
  deliveryStatusLabel,
  matchViewState,
} from "./uiState"

const firstBook: UUID = "11111111-1111-1111-1111-111111111111"
const secondBook: UUID = "22222222-2222-2222-2222-222222222222"
const firstInstance = "123e4567-e89b-42d3-a456-426614174000"
const secondInstance = "223e4567-e89b-42d3-a456-426614174000"
const receiverBookId = `kss1:${"a".repeat(64)}`
const clip = (href: string, fragmentId: string): ReadiumClip =>
  ({ locator: { href }, fragmentId }) as ReadiumClip
const sha256 = async (value: string) =>
  createHash("sha256").update(value).digest("hex")
const response = (result: unknown) =>
  Promise.resolve(
    new Response(JSON.stringify({ ok: true, result }), { status: 200 }),
  )
const statusFetch = (receiverInstanceId: string) => async () => ({
  ok: true,
  status: 200,
  headers: new Headers(),
  text: async () =>
    JSON.stringify({
      ok: true,
      result: { receiverInstanceId, matchVersion: 1 },
    }),
})

test("verified receiver flows through automatic and confirmed matches into native delivery and compact diagnostics", async () => {
  let activeReceiver: Awaited<
    ReturnType<typeof verifyKoreaderReceiver>
  > | null = null
  const activated = await activateKoreaderReceiver(
    "http://kobo:8081",
    null,
    async (receiver) => {
      activeReceiver = receiver
    },
    async () => undefined,
    (draft) => verifyKoreaderReceiver(draft, statusFetch(firstInstance)),
  )
  assert.deepEqual(activeReceiver, activated.receiver)

  const preferences = new Map<UUID, KoreaderSyncPreferences>()
  const runMatch = async (
    bookUuid: UUID,
    status: "automatic" | "confirmation_required",
  ) => {
    const result = await requestKoreaderMatch({
      receiver: activated.receiver,
      clips: [clip("OEBPS/chapter.xhtml", "sentence")],
      publicationIdentifier: " urn:isbn:9780141439518 ",
      sha256,
      fetchMatch: async () =>
        response({
          status,
          receiverInstanceId: firstInstance,
          bookId: receiverBookId,
          ...(status === "confirmation_required"
            ? {
                title: "Fixture title",
                author: "Fixture author",
                path: "/mnt/onboard/fixture.epub",
              }
            : {}),
        }),
      persistAutomatic: async (match) => {
        preferences.set(bookUuid, match)
      },
    })
    if (result.status === "confirmation_required") {
      await confirmKoreaderMatch(
        result.pending,
        activated.receiver,
        async (match) => {
          preferences.set(bookUuid, match)
        },
      )
    }
    const matched = preferences.get(bookUuid)!
    await persistKoreaderSyncConfiguration(
      async (_uuid, _name, value) => preferences.set(bookUuid, value),
      { set: async () => undefined, remove: async () => undefined },
      bookUuid,
      { ...matched, enabled: true },
      activated.receiver,
    )
  }

  await runMatch(firstBook, "automatic")
  await runMatch(secondBook, "confirmation_required")
  assert.equal(preferences.get(firstBook)?.matchMethod, "automatic")
  assert.equal(preferences.get(secondBook)?.matchMethod, "confirmed")

  let nativeConfigurations: unknown
  await reconcileNativeKoreaderSyncConfigurations({
    receiver: activated.receiver,
    books: [firstBook, secondBook].map((uuid) => ({
      uuid,
      readaloud: { downloadStatus: "DOWNLOADED" as const },
    })),
    loadPreferences: async (uuid) => ({ koreaderSync: preferences.get(uuid)! }),
    replaceAll: async (configurations) => {
      nativeConfigurations = configurations
    },
  })
  assert.deepEqual(nativeConfigurations, [
    {
      bookUuid: firstBook,
      enabled: true,
      receiverBaseUrl: activated.receiver.baseUrl,
      receiverInstanceId: firstInstance,
      receiverBookId,
    },
    {
      bookUuid: secondBook,
      enabled: true,
      receiverBaseUrl: activated.receiver.baseUrl,
      receiverInstanceId: firstInstance,
      receiverBookId,
    },
  ])

  const backgroundStatus = {
    phase: "wrong-book-blocked" as const,
    retryScheduled: false,
    bookUuid: firstBook,
    receiverBookId,
    streamId: "background-stream",
    sequence: 7,
    diagnostic: "Open the matched publication",
  }
  let hydrated = koreaderSyncSlice.getInitialState()
  await hydrateNativeKoreaderSyncStatus(
    async () => backgroundStatus,
    (status) => {
      hydrated = koreaderSyncSlice.reducer(
        hydrated,
        koreaderSyncSlice.actions.statusChanged(status),
      )
    },
  )
  assert.equal(
    deliveryStatusLabel(hydrated.phase),
    "Wrong book open in KOReader",
  )
  assert.equal(
    matchViewState(preferences.get(firstBook)!, firstInstance),
    "automatic",
  )
  assert.deepEqual(
    cardActionLabels({
      hasReceiver: true,
      matchState: "automatic",
      deliveryPhase: hydrated.phase,
    }),
    ["Retry KOReader sync", "Re-match open book"],
  )
})

test("large publication matching sends three bounded metadata locators without reading EPUB content", async () => {
  let contentReads = 0
  const clips = Array.from({ length: 10_001 }, (_, index) => {
    const value = clip(`OEBPS/chapter-${index}.xhtml`, `sentence-${index}`)
    Object.defineProperty(value, "epubContent", {
      get() {
        contentReads += 1
        return "publication content must not be read"
      },
    })
    return value
  })
  const hashInputs: string[] = []
  let requestBody = ""
  await requestKoreaderMatch({
    receiver: {
      baseUrl: "http://kobo:8081",
      receiverInstanceId: firstInstance,
    },
    clips,
    publicationIdentifier: " publication-id ",
    sha256: async (value) => {
      hashInputs.push(value)
      return sha256(value)
    },
    fetchMatch: async (_url, init) => {
      requestBody = String(init?.body)
      return response({
        status: "automatic",
        receiverInstanceId: firstInstance,
        bookId: receiverBookId,
      })
    },
    persistAutomatic: async () => undefined,
  })

  const request = JSON.parse(requestBody) as {
    samples: Array<{ href: string; fragment: string }>
  }
  assert.equal(request.samples.length, 3)
  assert.deepEqual(
    request.samples.map(({ fragment }) => fragment),
    ["sentence-0", "sentence-5000", "sentence-9999"],
  )
  assert.ok(new TextEncoder().encode(requestBody).length <= 8192)
  assert.deepEqual(hashInputs, ["publication-id"])
  assert.equal(contentReads, 0)
  assert.equal("epubContent" in request, false)
})

test("publication re-download and receiver replacement invalidate delivery until matching again", async () => {
  let preference: KoreaderSyncPreferences = {
    enabled: true,
    matchedReceiverInstanceId: firstInstance,
    receiverBookId,
    matchMethod: "automatic",
  }
  let nativeConfigurations: unknown[] = []
  const books: Array<{
    uuid: UUID
    readaloud: { downloadStatus: string }
  }> = [
    {
      uuid: firstBook,
      readaloud: { downloadStatus: "DOWNLOADED" },
    },
  ]
  const reconcile = async (
    receiver: {
      baseUrl: string
      receiverInstanceId: string
    } | null,
  ) =>
    reconcileNativeKoreaderSyncConfigurations({
      receiver,
      books,
      loadPreferences: async () => ({ koreaderSync: preference }),
      savePreferences: async (_uuid, value) => {
        preference = value
      },
      replaceAll: async (configurations) => {
        nativeConfigurations = configurations
      },
    })

  const firstReceiver = {
    baseUrl: "http://kobo:8081",
    receiverInstanceId: firstInstance,
  }
  await reconcile(firstReceiver)
  assert.equal(nativeConfigurations.length, 1)

  const moved = await activateKoreaderReceiver(
    "http://kobo-new:8081",
    firstReceiver,
    async () => undefined,
    reconcile,
    async () => ({ ...firstReceiver, baseUrl: "http://kobo-new:8081" }),
  )
  assert.equal(moved.replaced, false)
  assert.equal(nativeConfigurations.length, 1)
  assert.equal(preference.enabled, true)

  const replaced = await activateKoreaderReceiver(
    "http://other-kobo:8081",
    moved.receiver,
    async () => undefined,
    reconcile,
    async () => ({
      baseUrl: "http://other-kobo:8081",
      receiverInstanceId: secondInstance,
    }),
  )
  assert.equal(replaced.replaced, true)
  assert.equal(nativeConfigurations.length, 0)
  assert.equal(preference.enabled, false)
  assert.equal(matchViewState(preference, secondInstance), "stale")

  preference = {
    enabled: true,
    matchedReceiverInstanceId: secondInstance,
    receiverBookId: `kss1:${"b".repeat(64)}`,
    matchMethod: "confirmed",
  }
  await reconcile(replaced.receiver)
  assert.equal(nativeConfigurations.length, 1)

  let nativeRemoved = false
  await invalidateKoreaderSyncMatch(
    async (_uuid, _name, value) => {
      preference = value
    },
    {
      remove: async () => {
        nativeRemoved = true
      },
    },
    firstBook,
  )
  assert.deepEqual(preference, unmatchedKoreaderSyncPreferences)
  assert.equal(nativeRemoved, true)
})
