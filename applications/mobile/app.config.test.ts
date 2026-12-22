import assert from "node:assert/strict"
import test from "node:test"

import { type ConfigContext } from "expo/config"

import appConfig from "./app.config"

test("kostoryteller uses an independent Android identity", () => {
  process.env["APP_VARIANT"] = "kostoryteller"
  process.env["ENABLE_SENTRY"] = "true"
  try {
    const config = appConfig({ config: {} } as ConfigContext)

    assert.equal(config.name, "KOStoryteller")
    assert.equal(config.slug, "kostoryteller")
    assert.deepEqual(config.scheme, ["storyteller", "io.raph.kostoryteller"])
    assert.equal(config.android?.package, "io.raph.kostoryteller")
    assert.equal(config.version, "2.11.1-ko.5")
    assert.equal(config.android?.versionCode, 2110105)
    assert.equal(config.android?.adaptiveIcon?.backgroundColor, "#173f3f")
    assert.equal(config.owner, undefined)
    assert.equal(config.extra, undefined)
    assert.equal(
      config.plugins?.some(
        (plugin) =>
          Array.isArray(plugin) &&
          plugin[0] === "./plugins/withKostorytellerSigning.ts",
      ),
      true,
    )
    assert.equal(
      config.plugins?.some(
        (plugin) =>
          plugin === "@sentry/react-native/expo" ||
          (Array.isArray(plugin) && plugin[0] === "@sentry/react-native/expo"),
      ),
      false,
    )
  } finally {
    delete process.env["APP_VARIANT"]
    delete process.env["ENABLE_SENTRY"]
  }
})
