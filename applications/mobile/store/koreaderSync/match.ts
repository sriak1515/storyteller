import {
  type KoreaderSyncPreferences,
  type KoreaderSyncReceiverPreference,
} from "@/database/preferencesTypes"
import { type ReadiumClip } from "@/modules/readium/src/Readium.types"

const MAX_BODY_BYTES = 8192
const MAX_RESPONSE_BYTES = 8192
const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
const BOOK_ID_PATTERN = /^kss1:[0-9a-f]{64}$/

export type MatchSample = { href: string; fragment: string }
export type PendingKoreaderMatch = {
  receiverInstanceId: string
  receiverBookId: string
  title: string
  author: string
  path: string
}

function usableSample(clip: ReadiumClip): MatchSample | null {
  const hrefSource =
    typeof clip.textResource === "string"
      ? clip.textResource
      : clip.locator?.href
  if (typeof hrefSource !== "string" || typeof clip.fragmentId !== "string") {
    return null
  }
  const href = hrefSource.trim().split("#", 1)[0]!.replace(/^\.\//, "")
  const fragment = clip.fragmentId.trim().replace(/^#/, "")
  if (
    !href ||
    href.startsWith("/") ||
    href.includes("..") ||
    href.includes("\\") ||
    href.includes("?") ||
    href.includes("#") ||
    !fragment ||
    /[#\s]/u.test(fragment) ||
    Array.from(fragment).some((character) => {
      const code = character.charCodeAt(0)
      return code <= 31 || code === 127
    }) ||
    new TextEncoder().encode(href).length > 1024 ||
    new TextEncoder().encode(fragment).length > 512
  ) {
    return null
  }
  return { href, fragment }
}

export function selectRepresentativeSamples(
  clips: ReadiumClip[],
): MatchSample[] {
  const usable = clips.flatMap((clip, index) => {
    const sample = usableSample(clip)
    return sample ? [{ index, sample }] : []
  })
  if (usable.length <= 3) return usable.map(({ sample }) => sample)

  // Terminal media-overlay entries can be non-text audio tails. Probe the
  // near-end region so matching evidence remains spread without depending on
  // a publication boundary that has no XHTML target.
  const targets = [0, (usable.length - 1) / 2, usable.length - 2]
  const selected: typeof usable = []
  for (const target of targets) {
    const candidates = usable
      .filter((candidate) => !selected.includes(candidate))
      .sort(
        (left, right) =>
          Math.abs(left.index - usable[Math.round(target)]!.index) -
          Math.abs(right.index - usable[Math.round(target)]!.index),
      )
    selected.push(
      candidates.find(
        ({ sample }) =>
          !selected.some((item) => item.sample.href === sample.href),
      ) ?? candidates[0]!,
    )
  }
  return selected
    .sort((left, right) => left.index - right.index)
    .map(({ sample }) => sample)
}

export async function hashPublicationIdentifier(
  identifier: string | undefined,
  sha256: (value: string) => Promise<string> = sha256Utf8,
): Promise<string | undefined> {
  if (identifier === undefined) return undefined
  const digest = (await sha256(identifier.trim())).toLowerCase()
  if (!/^[0-9a-f]{64}$/.test(digest)) {
    throw new Error("SHA-256 implementation returned an invalid digest.")
  }
  return `sha256:${digest}`
}

async function sha256Utf8(value: string) {
  const { CryptoDigestAlgorithm, digestStringAsync } = await import(
    "expo-crypto"
  )
  return digestStringAsync(CryptoDigestAlgorithm.SHA256, value)
}

function boundedString(value: unknown, bytes: number): value is string {
  return (
    typeof value === "string" && new TextEncoder().encode(value).length <= bytes
  )
}

function validateIdentity(
  value: Record<string, unknown>,
  receiver: KoreaderSyncReceiverPreference,
) {
  if (
    typeof value["receiverInstanceId"] !== "string" ||
    !UUID_PATTERN.test(value["receiverInstanceId"]) ||
    value["receiverInstanceId"].toLowerCase() !== receiver.receiverInstanceId ||
    typeof value["bookId"] !== "string" ||
    !BOOK_ID_PATTERN.test(value["bookId"])
  ) {
    throw new Error("Match response identity is invalid.")
  }
  return {
    receiverInstanceId: value["receiverInstanceId"].toLowerCase(),
    receiverBookId: value["bookId"],
  }
}

export type MatchResult =
  | { status: "automatic"; match: KoreaderSyncPreferences }
  | { status: "confirmation_required"; pending: PendingKoreaderMatch }
  | {
      status: "incompatible" | "unavailable" | "rejected"
      code?: string
      failedSample?: MatchSample & { index: number }
    }

export async function requestKoreaderMatch({
  receiver,
  clips,
  publicationIdentifier,
  sha256,
  fetchMatch = fetch,
  persistAutomatic,
  signal,
}: {
  receiver: KoreaderSyncReceiverPreference
  clips: ReadiumClip[]
  publicationIdentifier?: string
  sha256?(value: string): Promise<string>
  fetchMatch?: typeof fetch
  persistAutomatic(match: KoreaderSyncPreferences): Promise<unknown>
  signal?: AbortSignal
}): Promise<MatchResult> {
  const samples = selectRepresentativeSamples(clips)
  if (!samples.length)
    throw new Error("No usable read-aloud clips are available.")
  const publicationIdHash = await hashPublicationIdentifier(
    publicationIdentifier,
    sha256,
  )
  const body = JSON.stringify({ version: 1, publicationIdHash, samples })
  if (new TextEncoder().encode(body).length > MAX_BODY_BYTES) {
    throw new Error("Match request is too large.")
  }
  const response = await fetchMatch(
    new URL("/api/v1/match", `${receiver.baseUrl}/`),
    {
      method: "POST",
      headers: { "content-type": "application/json" },
      body,
      ...(signal ? { signal } : {}),
    },
  )
  const responseBody = await response.text()
  if (new TextEncoder().encode(responseBody).length > MAX_RESPONSE_BYTES) {
    throw new Error("Match response is too large.")
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(responseBody)
  } catch {
    throw new Error("Match response is not valid JSON.")
  }
  if (!parsed || typeof parsed !== "object") {
    throw new Error("Match response is invalid.")
  }
  const envelope = parsed as Record<string, unknown>
  if (!envelope["result"] || typeof envelope["result"] !== "object") {
    throw new Error("Match response has no result object.")
  }
  const value = envelope["result"] as Record<string, unknown>
  if (
    value["status"] !== "automatic" &&
    value["status"] !== "confirmation_required" &&
    value["status"] !== "incompatible" &&
    value["status"] !== "unavailable" &&
    value["status"] !== "rejected"
  ) {
    throw new Error("Match response has an unknown status.")
  }
  if (!response.ok && value["status"] !== "rejected") {
    throw new Error(`Match request failed with HTTP ${response.status}.`)
  }
  if (
    value["status"] === "incompatible" ||
    value["status"] === "unavailable" ||
    value["status"] === "rejected"
  ) {
    const code = boundedString(value["code"], 160) ? value["code"] : undefined
    const failedIndex = value["failedSample"]
    const failedSample =
      value["status"] === "incompatible" &&
      typeof failedIndex === "number" &&
      Number.isInteger(failedIndex) &&
      failedIndex >= 1 &&
      failedIndex <= samples.length
        ? { index: failedIndex, ...samples[failedIndex - 1]! }
        : undefined
    return {
      status: value["status"],
      ...(code ? { code } : {}),
      ...(failedSample ? { failedSample } : {}),
    }
  }
  const identity = validateIdentity(value, receiver)
  if (value["status"] === "automatic") {
    const match: KoreaderSyncPreferences = {
      enabled: false,
      matchedReceiverInstanceId: identity.receiverInstanceId,
      receiverBookId: identity.receiverBookId,
      matchMethod: "automatic",
    }
    await persistAutomatic(match)
    return { status: "automatic", match }
  }
  if (
    !boundedString(value["title"], 200) ||
    !boundedString(value["author"], 200) ||
    !boundedString(value["path"], 512)
  ) {
    throw new Error("Confirmation metadata exceeds protocol bounds.")
  }
  return {
    status: "confirmation_required",
    pending: {
      ...identity,
      title: value["title"],
      author: value["author"],
      path: value["path"],
    },
  }
}

export async function confirmKoreaderMatch(
  pending: PendingKoreaderMatch,
  receiver: KoreaderSyncReceiverPreference,
  persist: (match: KoreaderSyncPreferences) => Promise<unknown>,
) {
  if (pending.receiverInstanceId !== receiver.receiverInstanceId) {
    throw new Error("The active receiver changed before confirmation.")
  }
  const match: KoreaderSyncPreferences = {
    enabled: false,
    matchedReceiverInstanceId: pending.receiverInstanceId,
    receiverBookId: pending.receiverBookId,
    matchMethod: "confirmed",
  }
  await persist(match)
  return match
}
