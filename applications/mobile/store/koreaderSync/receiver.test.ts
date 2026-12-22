import assert from "node:assert/strict"
import test from "node:test"

import {
  activateKoreaderReceiver,
  normalizeReceiverUrl,
  verifyKoreaderReceiver,
} from "./receiver"

const first = "123e4567-e89b-42d3-a456-426614174000"
const second = "223e4567-e89b-42d3-a456-426614174000"
const statusFetch =
  (instance = first, matchVersion = 1) =>
  async () => ({
    ok: true,
    status: 200,
    headers: new Headers(),
    text: async () =>
      JSON.stringify({
        ok: true,
        result: { receiverInstanceId: instance, matchVersion },
      }),
  })

test("accepts bounded HTTP receiver status with matching capability", async () => {
  assert.equal(normalizeReceiverUrl(" http://kobo:8081/ "), "http://kobo:8081")
  assert.deepEqual(
    await verifyKoreaderReceiver("http://kobo:8081", statusFetch()),
    {
      baseUrl: "http://kobo:8081",
      receiverInstanceId: first,
    },
  )
  await assert.rejects(
    verifyKoreaderReceiver("https://kobo", statusFetch()),
    /HTTP URL/,
  )
  await assert.rejects(
    verifyKoreaderReceiver("http://kobo", statusFetch(first, 2)),
    /version 1/,
  )
})

test("failed verification never replaces the active receiver", async () => {
  let persisted = false
  await assert.rejects(
    activateKoreaderReceiver(
      "http://bad",
      { baseUrl: "http://old", receiverInstanceId: first },
      async () => {
        persisted = true
      },
      async () => undefined,
      async () => {
        throw new Error("offline")
      },
    ),
    /offline/,
  )
  assert.equal(persisted, false)
})

test("same receiver preserves delivery and different receiver invalidates it", async () => {
  const reconciled: Array<string | null> = []
  const current = { baseUrl: "http://old", receiverInstanceId: first }
  const same = await activateKoreaderReceiver(
    "http://new",
    current,
    async () => undefined,
    async (active) => {
      reconciled.push(active?.receiverInstanceId ?? null)
    },
    async () => ({ baseUrl: "http://new", receiverInstanceId: first }),
  )
  assert.equal(same.replaced, false)
  const different = await activateKoreaderReceiver(
    "http://other",
    same.receiver,
    async () => undefined,
    async (active) => {
      reconciled.push(active?.receiverInstanceId ?? null)
    },
    async () => ({ baseUrl: "http://other", receiverInstanceId: second }),
  )
  assert.equal(different.replaced, true)
  assert.deepEqual(reconciled, [first, null, second])
})
