import { type ExpoConfig } from "expo/config"
import { withAppBuildGradle } from "expo/config-plugins"

const signingConfig = `        kostoryteller {
            def keystorePath = System.getenv("KOSTORYTELLER_KEYSTORE_FILE")
            def storePasswordPath = System.getenv("KOSTORYTELLER_STORE_PASSWORD_FILE")
            def keyAliasPath = System.getenv("KOSTORYTELLER_KEY_ALIAS_FILE")
            def keyPasswordPath = System.getenv("KOSTORYTELLER_KEY_PASSWORD_FILE")
            if ([keystorePath, storePasswordPath, keyAliasPath, keyPasswordPath].any { !it }) {
                throw new GradleException("KOStoryteller release signing files are required")
            }
            storeFile file(keystorePath)
            storePassword file(storePasswordPath).text.trim()
            keyAlias file(keyAliasPath).text.trim()
            keyPassword file(keyPasswordPath).text.trim()
        }
`

export default function withKostorytellerSigning(config: ExpoConfig) {
  return withAppBuildGradle(config, async (config) => {
    const signingConfigs = "    signingConfigs {\n"
    const releaseSigning = "            signingConfig signingConfigs.debug\n"
    if (!config.modResults.contents.includes(signingConfig)) {
      config.modResults.contents = config.modResults.contents.replace(
        signingConfigs,
        signingConfigs + signingConfig,
      )
    }
    const releaseStart = config.modResults.contents.indexOf(
      "        release {\n",
    )
    const signingIndex = config.modResults.contents.indexOf(
      releaseSigning,
      releaseStart,
    )
    if (releaseStart < 0 || signingIndex < 0) {
      throw new Error("could not configure KOStoryteller release signing")
    }
    config.modResults.contents =
      config.modResults.contents.slice(0, signingIndex) +
      "            signingConfig signingConfigs.kostoryteller\n" +
      config.modResults.contents.slice(signingIndex + releaseSigning.length)
    return config
  })
}
