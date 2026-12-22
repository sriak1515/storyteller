import { NativeModule, requireNativeModule } from "expo-modules-core"

import { type UUID } from "@/uuid"

import {
  type ReadiumClip,
  type ReadiumLink,
  type ReadiumLocator,
  type ReadiumManifest,
  type ReadiumTextFragment,
  type StorytellerTrack,
} from "./Readium.types"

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
  retryScheduled: boolean
  bookUuid?: UUID
  receiverBookId?: string
  streamId?: string
  sequence?: number
  httpStatus?: number
  diagnostic?: string
}

export type NativeKoreaderSyncConfiguration = {
  bookUuid: UUID
  enabled: boolean
  receiverBaseUrl: string
  receiverInstanceId: string
  receiverBookId: string
}

export type KoreaderBenchmarkEvidence = {
  schemaVersion: 1
  scenario: string
  streamId: string
  sequence: number
  clipDurationMs: number
  playbackRate: number
  mediaDurationMs: number
  wallDurationMs: number
  wallFloorEligible: boolean
  preempted: boolean
  device: {
    deviceId: string
    model: string
    osVersion: string
    buildId: string
  }
  result: string
  timing: {
    expectedBoundaryElapsedMs: number
    wallLeadMs: number | null
    mediaLeadMs: number | null
    callbackDriftWallMs: number | null
    callbackElapsedMs: number
    offerElapsedMs: number
    transportStartElapsedMs: number | null
    transportCompleteElapsedMs: number | null
    replacedBySequence: number | null
  }
}

// eslint-disable-next-line @typescript-eslint/no-explicit-any
export type EventsMap = Record<string, (...args: any[]) => void>

interface ReadiumEvents extends EventsMap {
  clipChanged(clip: ReadiumClip): void
  isPlayingChanged(event: { isPlaying: boolean }): void
  positionChanged(event: { position: number }): void
  sleepTimerExpired(event: { deadline: number }): void
  trackChanged(event: {
    track: StorytellerTrack
    position: number
    index: number
  }): void
  koreaderSyncStatusChanged(status: KoreaderSyncStatus): void
}

declare class ReadiumModule extends NativeModule<ReadiumEvents> {
  extractArchive(archiveUrl: string, extractedUrl: string): Promise<void>
  openPublication(
    bookUuid: UUID,
    expandedBookUri: string,
    clips?: ReadiumClip[],
  ): Promise<ReadiumManifest | string>
  buildAudiobookManifest(bookUuid: UUID): Promise<ReadiumManifest>
  locateLink(bookUuid: UUID, link: ReadiumLink): Promise<ReadiumLocator>
  getPositions(bookUuid: UUID): Promise<ReadiumLocator[]>
  getResource(bookUuid: UUID, link: ReadiumLink): Promise<string>
  getClip(bookUuid: UUID, locator: ReadiumLocator): Promise<ReadiumClip>
  getOverlayClips(bookUuid: UUID): Promise<ReadiumClip[]>
  getFragment(
    bookUuid: UUID,
    clipUrl: string,
    position: number,
  ): Promise<ReadiumTextFragment | null>
  getNextFragment(
    bookUuid: UUID,
    locator: ReadiumLocator,
  ): Promise<ReadiumTextFragment | null>
  getPreviousFragment(
    bookUuid: UUID,
    locator: ReadiumLocator,
  ): Promise<ReadiumTextFragment | null>

  loadTracks(tracks: StorytellerTrack[]): Promise<void>
  /**
   * Attaches a controller to a playback session that is already running (e.g.
   * one started from Android Auto) without re-queueing or seeking the player,
   * so the existing native -> JS event pipeline starts emitting for it. The
   * tracks are used to populate the player's lookup maps; they must match the
   * queue the session is already playing.
   */
  connectToActiveSession(tracks: StorytellerTrack[]): Promise<void>
  getPosition(): Promise<number>
  getCurrentTrack(): Promise<StorytellerTrack | null>
  getCurrentTrackIndex(): Promise<number>
  getTracks(): Promise<StorytellerTrack[]>
  seekTo(relativeUri: string, position: number, skipEmit?: true): Promise<void>
  seekBy(amount: number): Promise<void>
  skip(position: number): Promise<void>
  next(): Promise<void>
  prev(): Promise<void>
  unload(): Promise<void>
  setRate(rate: number): Promise<void>
  setAutomaticRewind(config: {
    enabled: boolean
    afterInterruption: number
    afterBreak: number
  }): Promise<void>
  play(automaticRewind?: boolean): Promise<void>
  pause(): Promise<void>
  setSleepTimer(deadline: number | null): Promise<void>
  getIsPlaying(): Promise<boolean>
  getCurrentClip(): Promise<ReadiumClip | null>
  setKoreaderSyncConfiguration(
    bookUuid: UUID,
    enabled: boolean,
    receiverBaseUrl: string,
    receiverInstanceId: string,
    receiverBookId: string,
  ): Promise<void>
  removeKoreaderSyncConfiguration(bookUuid: UUID): Promise<void>
  replaceAllKoreaderSyncConfigurations(
    configurations: NativeKoreaderSyncConfiguration[],
  ): Promise<void>
  getKoreaderSyncStatus(): Promise<KoreaderSyncStatus>
  retryKoreaderSync(): Promise<void>
  setKoreaderBenchmarkDiagnostics(
    enabled: boolean,
    scenario: string,
  ): Promise<void>
  getKoreaderBenchmarkEvidence(): Promise<KoreaderBenchmarkEvidence[]>
}

// It loads the native module object from the JSI or falls back to
// the bridge module (from NativeModulesProxy) if the remote debugger is on.
export default requireNativeModule<ReadiumModule>("Readium")
