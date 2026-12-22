import assert from "node:assert/strict"
import { createHash } from "node:crypto"
import test from "node:test"

import { type ReadiumClip } from "@/modules/readium/src/Readium.types"

import {
  confirmKoreaderMatch,
  hashPublicationIdentifier,
  requestKoreaderMatch,
  selectRepresentativeSamples,
} from "./match"

const instance = "123e4567-e89b-42d3-a456-426614174000"
const receiver = { baseUrl: "http://kobo:8081", receiverInstanceId: instance }
const bookId = `kss1:${"a".repeat(64)}`
const sha256 = async (value: string) =>
  createHash("sha256").update(value).digest("hex")
const clip = (href: string, fragmentId: string): ReadiumClip =>
  ({ locator: { href }, fragmentId }) as ReadiumClip
const persistedClip = (textResource: string, fragmentId: string): ReadiumClip =>
  ({ textResource, fragmentId }) as ReadiumClip
const response = (value: unknown, ok = true) =>
  Promise.resolve(
    new Response(JSON.stringify({ ok, result: value }), {
      status: ok ? 200 : 400,
    }),
  )

test("selects spread samples while preferring distinct hrefs", () => {
  const samples = selectRepresentativeSamples([
    clip("one.xhtml", "one"),
    clip("one.xhtml", "two"),
    clip("two.xhtml", "three"),
    clip("two.xhtml", "four"),
    clip("three.xhtml", "five"),
  ])
  assert.deepEqual(
    samples.map(({ href }) => href),
    ["one.xhtml", "two.xhtml", "three.xhtml"],
  )
  assert.equal(selectRepresentativeSamples([clip("../bad", "x")]).length, 0)
})

test("selects samples from persisted Android overlays", () => {
  assert.deepEqual(
    selectRepresentativeSamples([
      persistedClip("OEBPS/chapter.xhtml#old-fragment", "#sentence-1"),
      {} as ReadiumClip,
    ]),
    [{ href: "OEBPS/chapter.xhtml", fragment: "sentence-1" }],
  )
})

test("selects a near-end sample before a dangling terminal overlay", () => {
  const samples = selectRepresentativeSamples(
    Array.from({ length: 12 }, (_, index) =>
      persistedClip("chapter.xhtml", `sentence-${index + 1}`),
    ),
  )

  assert.equal(samples.length, 3)
  assert.equal(samples[0]?.fragment, "sentence-1")
  assert.equal(samples[2]?.fragment, "sentence-11")
})

test("hashes only the trim-normalized package identifier", async () => {
  assert.equal(
    await hashPublicationIdentifier(" urn:isbn:9780141439518 ", sha256),
    "sha256:770752471ab523b18dd736010e50383932ba76114b6da65fbfb906b0af2ae40e",
  )
})

test("persists automatic results and leaves confirmation pending", async () => {
  const persisted: unknown[] = []
  const automatic = await requestKoreaderMatch({
    receiver,
    clips: [clip("chapter.xhtml", "sentence")],
    publicationIdentifier: "id",
    sha256,
    fetchMatch: async () =>
      response({ status: "automatic", receiverInstanceId: instance, bookId }),
    persistAutomatic: async (match) => {
      persisted.push(match)
    },
  })
  assert.equal(automatic.status, "automatic")
  assert.equal(persisted.length, 1)

  const confirmation = await requestKoreaderMatch({
    receiver,
    clips: [clip("chapter.xhtml", "sentence")],
    sha256,
    fetchMatch: async () =>
      response({
        status: "confirmation_required",
        receiverInstanceId: instance,
        bookId,
        title: "Book",
        author: "Author",
        path: "/mnt/onboard/book.epub",
      }),
    persistAutomatic: async () => {
      assert.fail("must not persist pending confirmation")
    },
  })
  assert.equal(confirmation.status, "confirmation_required")
  assert.equal(persisted.length, 1)
  if (confirmation.status !== "confirmation_required") return
  const confirmed = await confirmKoreaderMatch(
    confirmation.pending,
    receiver,
    async (match) => {
      persisted.push(match)
    },
  )
  assert.equal(confirmed.matchMethod, "confirmed")
})

test("does not persist incompatible, unavailable, rejected, or cancelled matches", async () => {
  for (const status of ["incompatible", "unavailable", "rejected"] as const) {
    let persisted = false
    const result = await requestKoreaderMatch({
      receiver,
      clips: [clip("chapter.xhtml", "sentence")],
      sha256,
      fetchMatch: async () =>
        response({ status, code: "not_matched" }, status !== "rejected"),
      persistAutomatic: async () => {
        persisted = true
      },
    })
    assert.equal(result.status, status)
    assert.equal(persisted, false)
  }

  const controller = new AbortController()
  controller.abort()
  await assert.rejects(
    requestKoreaderMatch({
      receiver,
      clips: [clip("chapter.xhtml", "sentence")],
      sha256,
      signal: controller.signal,
      fetchMatch: async (_url, init) => {
        const { signal } = init ?? {}
        if (signal?.aborted) throw new DOMException("Aborted", "AbortError")
        return response({})
      },
      persistAutomatic: async () => {
        assert.fail("cancelled match persisted")
      },
    }),
    { name: "AbortError" },
  )
})

test("returns the bounded failed sample for guided incompatibility diagnostics", async () => {
  const result = await requestKoreaderMatch({
    receiver,
    clips: [persistedClip("chapter.xhtml", "sentence")],
    fetchMatch: async () =>
      response({
        status: "incompatible",
        code: "fragment_not_found",
        failedSample: 1,
      }),
    persistAutomatic: async () => assert.fail("must not persist"),
  })
  assert.deepEqual(result, {
    status: "incompatible",
    code: "fragment_not_found",
    failedSample: { index: 1, href: "chapter.xhtml", fragment: "sentence" },
  })
})

test("propagates automatic persistence failure", async () => {
  await assert.rejects(
    requestKoreaderMatch({
      receiver,
      clips: [clip("chapter.xhtml", "sentence")],
      sha256,
      fetchMatch: async () =>
        response({ status: "automatic", receiverInstanceId: instance, bookId }),
      persistAutomatic: async () => {
        throw new Error("database failure")
      },
    }),
    /database failure/,
  )
})
