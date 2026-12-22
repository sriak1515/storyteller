import { type KoreaderSyncReceiverPreference } from "@/database/preferencesTypes"

const MAX_RESPONSE_BYTES = 8192
const MAX_URL_BYTES = 2048
const STATUS_TIMEOUT_MS = 5000
const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

export type ReceiverFetch = (
  input: string,
  init: { method: "GET"; signal: AbortSignal },
) => Promise<Pick<Response, "ok" | "status" | "headers" | "text">>

export function normalizeReceiverUrl(value: string): string {
  const draft = value.trim()
  if (new TextEncoder().encode(draft).length > MAX_URL_BYTES) {
    throw new Error("Receiver URL is too long.")
  }
  let url: URL
  try {
    url = new URL(draft)
  } catch {
    throw new Error("Enter a complete HTTP URL.")
  }
  if (
    url.protocol !== "http:" ||
    !url.hostname ||
    url.username ||
    url.password ||
    url.search ||
    url.hash
  ) {
    throw new Error(
      "Enter a complete HTTP URL without credentials or query data.",
    )
  }
  return url.toString().replace(/\/$/, "")
}

function parseReceiverInstanceId(value: unknown): string {
  if (typeof value !== "string" || !UUID_PATTERN.test(value)) {
    throw new Error("Receiver status has no valid persistent instance ID.")
  }
  return value.toLowerCase()
}

export async function verifyKoreaderReceiver(
  draft: string,
  fetchStatus: ReceiverFetch = fetch,
  timeoutMs = STATUS_TIMEOUT_MS,
): Promise<KoreaderSyncReceiverPreference> {
  const baseUrl = normalizeReceiverUrl(draft)
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  try {
    const response = await fetchStatus(
      new URL("/api/v1/status", `${baseUrl}/`).toString(),
      {
        method: "GET",
        signal: controller.signal,
      },
    )
    const contentLength = Number(response.headers.get("content-length"))
    if (Number.isFinite(contentLength) && contentLength > MAX_RESPONSE_BYTES) {
      throw new Error("Receiver status response is too large.")
    }
    const body = await response.text()
    if (new TextEncoder().encode(body).length > MAX_RESPONSE_BYTES) {
      throw new Error("Receiver status response is too large.")
    }
    if (!response.ok) {
      throw new Error(`Receiver status failed with HTTP ${response.status}.`)
    }
    let status: unknown
    try {
      status = JSON.parse(body)
    } catch {
      throw new Error("Receiver status is not valid JSON.")
    }
    if (!status || typeof status !== "object") {
      throw new Error("Receiver status is invalid.")
    }
    const envelope = status as Record<string, unknown>
    if (!envelope["result"] || typeof envelope["result"] !== "object") {
      throw new Error("Receiver status has no result object.")
    }
    const value = envelope["result"] as Record<string, unknown>
    if (value["matchVersion"] !== 1) {
      throw new Error(
        "Receiver does not support publication matching version 1.",
      )
    }
    return {
      baseUrl,
      receiverInstanceId: parseReceiverInstanceId(value["receiverInstanceId"]),
    }
  } finally {
    clearTimeout(timer)
  }
}

export async function activateKoreaderReceiver(
  draft: string,
  current: KoreaderSyncReceiverPreference | null,
  persist: (receiver: KoreaderSyncReceiverPreference) => Promise<unknown>,
  reconcileDelivery: (
    receiver: KoreaderSyncReceiverPreference | null,
  ) => Promise<unknown>,
  verify: (
    draft: string,
  ) => Promise<KoreaderSyncReceiverPreference> = verifyKoreaderReceiver,
) {
  const verified = await verify(draft)
  const replaced =
    current !== null &&
    current.receiverInstanceId !== verified.receiverInstanceId
  if (replaced) await reconcileDelivery(null)
  await persist(verified)
  await reconcileDelivery(verified)
  return { receiver: verified, replaced }
}
