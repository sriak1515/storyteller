import assert from "node:assert/strict"
import { readFile } from "node:fs/promises"
import { dirname, resolve } from "node:path"
import test from "node:test"
import { fileURLToPath } from "node:url"

import { type KoreaderSyncPreferences } from "@/database/preferencesTypes"

import {
  cardActionLabels,
  deliveryStatusLabel,
  matchStateLabel,
  matchViewState,
  toggleAction,
} from "./uiState"

const receiverId = "11111111-2222-4333-8444-555555555555"
const testDirectory = dirname(fileURLToPath(import.meta.url))
const matched: KoreaderSyncPreferences = {
  enabled: true,
  matchedReceiverInstanceId: receiverId,
  receiverBookId: `kss1:${"a".repeat(64)}`,
  matchMethod: "automatic",
}

test("derives every compact match state and label", () => {
  assert.equal(
    matchViewState({ ...matched, receiverBookId: null }, receiverId),
    "unmatched",
  )
  assert.equal(matchViewState(matched, receiverId, "matching"), "matching")
  assert.equal(matchViewState(matched, receiverId), "automatic")
  assert.equal(
    matchViewState({ ...matched, matchMethod: "confirmed" }, receiverId),
    "confirmed",
  )
  assert.equal(
    matchViewState(matched, receiverId, "incompatible"),
    "incompatible",
  )
  assert.equal(matchViewState(matched, "other"), "stale")
  assert.equal(
    matchViewState(matched, receiverId, "unavailable"),
    "unavailable",
  )
  assert.equal(matchStateLabel("automatic"), "Matched automatically")
  assert.equal(
    deliveryStatusLabel("wrong-book-blocked"),
    "Wrong book open in KOReader",
  )
})

test("exposes contextual accessible action labels", () => {
  assert.deepEqual(
    cardActionLabels({
      hasReceiver: false,
      matchState: "unmatched",
      deliveryPhase: "idle",
    }),
    ["Configure receiver"],
  )
  assert.deepEqual(
    cardActionLabels({
      hasReceiver: true,
      matchState: "unmatched",
      deliveryPhase: "idle",
    }),
    ["Match open book"],
  )
  assert.deepEqual(
    cardActionLabels({
      hasReceiver: true,
      matchState: "automatic",
      deliveryPhase: "wrong-book-blocked",
    }),
    ["Retry KOReader sync", "Re-match open book"],
  )
  assert.deepEqual(
    cardActionLabels({
      hasReceiver: true,
      matchState: "matching",
      deliveryPhase: "idle",
    }),
    [],
  )
})

test("keeps matched disablement offline and matches before unmatched enablement", () => {
  assert.equal(toggleAction(false, true), "disable")
  assert.equal(toggleAction(true, true), "enable")
  assert.equal(toggleAction(true, false), "match")
})

test("places receiver settings after Servers and card on downloaded read-aloud books", async () => {
  const settings = await readFile(
    resolve(testDirectory, "../../app/(root)/settings.tsx"),
    "utf8",
  )
  assert.ok(
    settings.indexOf("<KoreaderReceiverSettings />") >
      settings.indexOf("Servers"),
  )
  assert.match(settings, /<KoreaderReceiverSettings \/>/)

  const receiver = await readFile(
    resolve(testDirectory, "../../components/KoreaderReceiverSettings.tsx"),
    "utf8",
  )
  assert.match(receiver, /Verify and save KOReader receiver/)
  assert.match(receiver, /trusted\s+LAN or private overlay/)

  const book = await readFile(
    resolve(testDirectory, "../../app/(root)/book/[uuid].tsx"),
    "utf8",
  )
  assert.match(book, /readaloud\?\.downloadStatus === "DOWNLOADED"/)
  assert.match(book, /<KoreaderSyncBookCard book=\{book\} \/>/)

  const card = await readFile(
    resolve(testDirectory, "../../components/KoreaderSyncBookCard.tsx"),
    "utf8",
  )
  assert.match(card, /Full path: \{pending\.path\}/)
  assert.match(card, /Cancel KOReader book match/)
  assert.match(card, /Confirm KOReader book match/)
  assert.match(card, /await persist\(unmatchedPreference\)/)
  assert.doesNotMatch(card, /restorePrevious/)
  assert.match(card, /Storyteller\.retryKoreaderSync\(\)/)
})
