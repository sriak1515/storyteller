import { useRouter } from "expo-router"
import { useState } from "react"
import { Platform, View } from "react-native"

import { type BookWithRelations } from "@/database/books"
import { type KoreaderSyncPreferences } from "@/database/preferencesTypes"
import { Storyteller } from "@/modules/readium"
import { useAppSelector } from "@/store/appState"
import {
  type PendingKoreaderMatch,
  confirmKoreaderMatch,
  requestKoreaderMatch,
} from "@/store/koreaderSync/match"
import {
  cardActionLabels,
  deliveryStatusLabel,
  matchStateLabel,
  matchViewState,
  toggleAction,
} from "@/store/koreaderSync/uiState"
import {
  useGetBookOverlayClipsQuery,
  useGetBookPreferencesQuery,
  useGetGlobalPreferencesQuery,
  useUpdateBookPreferenceMutation,
} from "@/store/localApi"

import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from "./ui/alert-dialog"
import { Button } from "./ui/button"
import { Switch } from "./ui/switch"
import { Text } from "./ui/text"

type MatchTransientState = "matching" | "incompatible" | "unavailable"

const unmatchedPreference: KoreaderSyncPreferences = {
  enabled: false,
  matchedReceiverInstanceId: null,
  receiverBookId: null,
  matchMethod: null,
}

export function KoreaderSyncBookCard({ book }: { book: BookWithRelations }) {
  const router = useRouter()
  const { data: globalPreferences } = useGetGlobalPreferencesQuery()
  const { data: bookPreferences } = useGetBookPreferencesQuery({
    uuid: book.uuid,
  })
  const { data: clips } = useGetBookOverlayClipsQuery({ bookUuid: book.uuid })
  const [updateBookPreference] = useUpdateBookPreferenceMutation()
  const delivery = useAppSelector((state) => state.koreaderSync)
  const [transient, setTransient] = useState<MatchTransientState>()
  const [error, setError] = useState<string>()
  const [pending, setPending] = useState<PendingKoreaderMatch>()
  const [enableAfterMatch, setEnableAfterMatch] = useState(false)

  const receiver = globalPreferences?.koreaderSyncReceiver ?? null
  const preference = bookPreferences?.koreaderSync ?? unmatchedPreference
  const matchState = matchViewState(
    preference,
    receiver?.receiverInstanceId,
    transient,
  )
  const deliveryPhase =
    delivery.bookUuid === book.uuid ? delivery.phase : "idle"
  const actions = cardActionLabels({
    hasReceiver: receiver !== null,
    matchState,
    deliveryPhase,
  })
  const checked =
    transient === "matching" ? enableAfterMatch : preference.enabled

  async function persist(value: KoreaderSyncPreferences) {
    await updateBookPreference({
      bookUuid: book.uuid,
      name: "koreaderSync",
      value,
    }).unwrap()
  }

  async function beginMatch(enableOnSuccess: boolean) {
    if (!receiver) {
      setError("Configure and verify a KOReader receiver first.")
      return
    }

    setError(undefined)
    setEnableAfterMatch(enableOnSuccess)
    setTransient("matching")
    try {
      await persist(unmatchedPreference)
      const result = await requestKoreaderMatch({
        receiver,
        clips: clips ?? [],
        ...(book.readaloud?.epubManifest?.metadata.identifier
          ? {
              publicationIdentifier:
                book.readaloud.epubManifest.metadata.identifier,
            }
          : {}),
        persistAutomatic: (match) =>
          persist({ ...match, enabled: enableOnSuccess }),
      })
      if (result.status === "automatic") {
        setTransient(undefined)
      } else if (result.status === "confirmation_required") {
        setPending(result.pending)
      } else {
        setTransient(
          result.status === "incompatible" ? "incompatible" : "unavailable",
        )
        setError(
          matchFailureMessage(result.status, result.code, result.failedSample),
        )
      }
    } catch (reason) {
      setPending(undefined)
      setTransient("unavailable")
      setError(errorMessage(reason))
    }
  }

  async function approveConfirmation() {
    if (!pending || !receiver) return
    setError(undefined)
    try {
      await confirmKoreaderMatch(pending, receiver, (match) =>
        persist({ ...match, enabled: enableAfterMatch }),
      )
      setPending(undefined)
      setTransient(undefined)
    } catch (reason) {
      setPending(undefined)
      setTransient("unavailable")
      setError(errorMessage(reason))
    }
  }

  async function toggle(value: boolean) {
    setError(undefined)
    const action = toggleAction(
      value,
      !!receiver &&
        !!preference.receiverBookId &&
        preference.matchedReceiverInstanceId === receiver.receiverInstanceId,
    )
    if (action === "disable") {
      await persist({ ...preference, enabled: false }).catch((reason) =>
        setError(errorMessage(reason)),
      )
      return
    }
    if (action === "enable") {
      await persist({ ...preference, enabled: true }).catch((reason) =>
        setError(errorMessage(reason)),
      )
      return
    }
    await beginMatch(true)
  }

  const detail =
    delivery.bookUuid === book.uuid
      ? [
          delivery.sequence === undefined
            ? null
            : `sequence ${delivery.sequence}`,
          delivery.diagnostic,
        ]
          .filter(Boolean)
          .join("; ")
      : ""

  return (
    <View className="border-border bg-card mt-6 gap-3 rounded-lg border p-4">
      <View className="flex-row items-center justify-between gap-4">
        <Text className="shrink text-lg font-semibold">KOReader sync</Text>
        <Switch
          accessibilityLabel="Enable KOReader sync for this book"
          checked={checked}
          disabled={transient === "matching"}
          onCheckedChange={(value) => void toggle(value)}
        />
      </View>
      <Text className="text-sm">Match: {matchStateLabel(matchState)}</Text>
      <Text className="text-muted-foreground text-sm" numberOfLines={1}>
        Delivery: {deliveryStatusLabel(deliveryPhase)}
        {detail ? ` (${detail})` : ""}
      </Text>
      {deliveryPhase === "wrong-book-blocked" && (
        <Text className="text-muted-foreground text-sm">
          Open the expected publication in KOReader, then retry or re-match.
        </Text>
      )}
      {error && (
        <Text
          accessibilityLiveRegion="polite"
          className="text-destructive text-sm"
          role="alert"
        >
          {error}
        </Text>
      )}
      <View className="flex-row flex-wrap gap-2">
        {actions.map((label) => (
          <Button
            key={label}
            accessibilityLabel={label}
            disabled={transient === "matching"}
            size="sm"
            variant="outline"
            onPress={() => {
              if (label === "Configure receiver") router.push("/settings")
              else if (label === "Retry KOReader sync") {
                if (Platform.OS === "android") {
                  void Storyteller.retryKoreaderSync().catch((reason) =>
                    setError(errorMessage(reason)),
                  )
                }
              } else {
                void beginMatch(
                  label === "Re-match open book" && preference.enabled,
                )
              }
            }}
          >
            <Text>
              {label === "Retry KOReader sync"
                ? "Retry"
                : label === "Re-match open book"
                  ? "Re-match"
                  : label}
            </Text>
          </Button>
        ))}
      </View>
      <AlertDialog open={pending !== undefined} onOpenChange={() => {}}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>Match this open KOReader book?</AlertDialogTitle>
            <AlertDialogDescription>
              The locators are compatible, but the publication identifiers do
              not match. Confirm the book currently open in KOReader.
            </AlertDialogDescription>
          </AlertDialogHeader>
          {pending && (
            <View className="gap-2">
              <Text>Title: {pending.title}</Text>
              <Text>Author: {pending.author}</Text>
              <Text className="text-muted-foreground text-xs" selectable>
                Full path: {pending.path}
              </Text>
            </View>
          )}
          <AlertDialogFooter>
            <AlertDialogCancel asChild>
              <Button
                accessibilityLabel="Cancel KOReader book match"
                variant="outline"
                onPress={() => {
                  setPending(undefined)
                  setTransient(undefined)
                }}
              >
                <Text>Cancel</Text>
              </Button>
            </AlertDialogCancel>
            <AlertDialogAction asChild>
              <Button
                accessibilityLabel="Confirm KOReader book match"
                onPress={() => void approveConfirmation()}
              >
                <Text>Confirm match</Text>
              </Button>
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </View>
  )
}

function errorMessage(reason: unknown) {
  return (
    reason instanceof Error ? reason.message : "KOReader request failed."
  ).slice(0, 400)
}

function matchFailureMessage(
  status: string,
  code?: string,
  failedSample?: { index: number; href: string; fragment: string },
) {
  const message =
    status === "incompatible"
      ? "The open KOReader publication is not compatible with this book."
      : status === "rejected"
        ? "KOReader rejected the match request."
        : "Open the intended book in KOReader and try again."
  const detail = failedSample
    ? ` Sample ${failedSample.index}: ${failedSample.href}#${failedSample.fragment}.`
    : ""
  return `${message}${detail}${code ? ` (${code})` : ""}`.slice(0, 400)
}
