import { type PayloadAction, createSlice } from "@reduxjs/toolkit"

import { type UUID } from "@/uuid"

export type KoreaderSyncStatus = {
  phase:
    | "idle"
    | "sending"
    | "scheduled-retry"
    | "success"
    | "receiver-error"
    | "timeout"
    | "network-error"
    | "session-paused"
    | "wrong-book-blocked"
  bookUuid?: UUID | undefined
  receiverBookId?: string | undefined
  streamId?: string | undefined
  sequence?: number | undefined
  httpStatus?: number | undefined
  diagnostic?: string | undefined
  retryScheduled?: boolean | undefined
}

const initialState: KoreaderSyncStatus = { phase: "idle" }
const MAX_IDENTIFIER_LENGTH = 160
const MAX_DIAGNOSTIC_LENGTH = 400

export const koreaderSyncSlice = createSlice({
  name: "koreaderSync",
  initialState,
  reducers: {
    statusChanged(_state, action: PayloadAction<KoreaderSyncStatus>) {
      return {
        ...action.payload,
        ...(action.payload.receiverBookId
          ? {
              receiverBookId: action.payload.receiverBookId.slice(
                0,
                MAX_IDENTIFIER_LENGTH,
              ),
            }
          : {}),
        ...(action.payload.streamId
          ? {
              streamId: action.payload.streamId.slice(0, MAX_IDENTIFIER_LENGTH),
            }
          : {}),
        ...(action.payload.diagnostic
          ? {
              diagnostic: action.payload.diagnostic.slice(
                0,
                MAX_DIAGNOSTIC_LENGTH,
              ),
            }
          : {}),
      }
    },
    reset() {
      return initialState
    },
  },
})
