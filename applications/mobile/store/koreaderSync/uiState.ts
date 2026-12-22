import { type KoreaderSyncPreferences } from "@/database/preferencesTypes"

export type MatchViewState =
  | "unmatched"
  | "matching"
  | "automatic"
  | "confirmed"
  | "incompatible"
  | "stale"
  | "unavailable"

export type KoreaderCardAction =
  | "Configure receiver"
  | "Match open book"
  | "Retry KOReader sync"
  | "Re-match open book"

export type KoreaderToggleAction = "disable" | "enable" | "match"

export function matchViewState(
  preference: KoreaderSyncPreferences,
  activeReceiverInstanceId: string | undefined,
  transient?: "matching" | "incompatible" | "unavailable",
): MatchViewState {
  if (transient) return transient
  if (!preference.receiverBookId || !preference.matchedReceiverInstanceId) {
    return "unmatched"
  }
  if (preference.matchedReceiverInstanceId !== activeReceiverInstanceId) {
    return "stale"
  }
  return preference.matchMethod === "confirmed" ? "confirmed" : "automatic"
}

export function matchStateLabel(state: MatchViewState) {
  return {
    unmatched: "Not matched",
    matching: "Matching open book...",
    automatic: "Matched automatically",
    confirmed: "Matched by confirmation",
    incompatible: "Publications are incompatible",
    stale: "Match belongs to another receiver",
    unavailable: "Open the intended book in KOReader",
  }[state]
}

export function deliveryStatusLabel(phase: string) {
  return (
    {
      sending: "Sending",
      "scheduled-retry": "Waiting to retry",
      success: "Delivered",
      "receiver-error": "Receiver rejected the update",
      timeout: "Request timed out",
      "network-error": "Network failure",
      "session-paused": "KOReader unavailable; attempts paused",
      "wrong-book-blocked": "Wrong book open in KOReader",
    }[phase] ?? "Idle"
  )
}

export function cardActionLabels({
  hasReceiver,
  matchState,
  deliveryPhase,
}: {
  hasReceiver: boolean
  matchState: MatchViewState
  deliveryPhase: string
}): KoreaderCardAction[] {
  if (!hasReceiver) return ["Configure receiver"]

  const actions: KoreaderCardAction[] = []
  if (
    deliveryPhase === "session-paused" ||
    deliveryPhase === "wrong-book-blocked"
  ) {
    actions.push("Retry KOReader sync")
  }
  if (matchState === "automatic" || matchState === "confirmed") {
    actions.push("Re-match open book")
  } else if (matchState === "stale") {
    actions.push("Re-match open book")
  } else if (matchState !== "matching") {
    actions.push("Match open book")
  }
  return actions
}

export function toggleAction(
  checked: boolean,
  hasCurrentMatch: boolean,
): KoreaderToggleAction {
  if (!checked) return "disable"
  return hasCurrentMatch ? "enable" : "match"
}
