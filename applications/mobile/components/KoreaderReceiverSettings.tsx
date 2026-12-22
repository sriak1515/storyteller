import { useEffect, useState } from "react"
import { View } from "react-native"

import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Text } from "@/components/ui/text"
import {
  useActivateKoreaderReceiverMutation,
  useGetGlobalPreferencesQuery,
} from "@/store/localApi"

export function KoreaderReceiverSettings() {
  const { data: preferences } = useGetGlobalPreferencesQuery()
  const active = preferences?.koreaderSyncReceiver ?? null
  const [draft, setDraft] = useState(active?.baseUrl ?? "")
  const [error, setError] = useState<string | null>(null)
  const [activate, { isLoading }] = useActivateKoreaderReceiverMutation()

  useEffect(() => setDraft(active?.baseUrl ?? ""), [active?.baseUrl])

  async function verify() {
    setError(null)
    try {
      await activate({ draft }).unwrap()
    } catch (reason) {
      const message = reason as { data?: { error?: string }; error?: string }
      setError(
        (
          message.data?.error ??
          message.error ??
          "Could not verify receiver."
        ).slice(0, 400),
      )
    }
  }

  return (
    <View className="mt-8 gap-3">
      <Text variant="h2">KOReader sync</Text>
      <Text className="text-muted-foreground text-sm">
        The receiver uses unauthenticated HTTP. Configure it only on a trusted
        LAN or private overlay.
      </Text>
      <Input
        accessibilityLabel="KOReader receiver URL"
        autoCapitalize="none"
        autoCorrect={false}
        keyboardType="url"
        value={draft}
        onChangeText={setDraft}
      />
      <Button
        accessibilityLabel="Verify and save KOReader receiver"
        disabled={isLoading}
        size="flex"
        onPress={() => void verify()}
      >
        <Text>{isLoading ? "Verifying..." : "Verify and save"}</Text>
      </Button>
      {active && (
        <Text className="text-sm">
          Active receiver: {active.baseUrl} ({active.receiverInstanceId})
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
    </View>
  )
}
