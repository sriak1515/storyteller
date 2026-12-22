# KOStoryteller Android on GitHub

Pull requests and pushes to `kostoryteller` run the fast checks. Android
verification also runs unless the entire change is confined to mobile routes
and UI components. Dispatch **Verify KOStoryteller** to run both on demand.

**Build signed KOStoryteller snapshot** uses the reviewed `kostoryteller`
revision selected at dispatch. It retains the arm64 APK and accompanying
SHA-256 file for 14 days. It uses the tracked version code and release
certificate, so a snapshot may carry the same or a lower version code than
the device's installed build.

## Configure GitHub before enabling signed jobs

- Protect `kostoryteller` with the verification checks and restrict changes to
  trusted maintainers. Restrict creation of `mobile-v*-ko.*` tags to the release
  maintainer. Prevent updates and deletions of these tags.
- Configure `mobile-snapshot` for the `kostoryteller` branch and
  `mobile-release` for that branch and tags matching `mobile-v*-ko.*`. Require
  environment review and disable administrator bypass. If a separate reviewer
  is available, prevent self-review.
- Install `MOBILE_KEYSTORE_BASE64`, `MOBILE_KEYSTORE_PASSWORD`,
  `MOBILE_KEY_ALIAS`, and `MOBILE_KEY_PASSWORD` as secrets in those two
  environments. Use the existing APK signing key. Enable immutable releases
  before publishing.

## Dry run and release

1. Advance the tracked release metadata. Set the `mobile-release` variable
   `MOBILE_PREVIOUS_VERSION_CODE` to the largest Android version code already
   distributed, including builds distributed before GitHub. The last stable
   release before this migration was `2110104`.
2. Run the separate project's pinned integration job against the exact reviewed
   Storyteller commit. Review the successful run and store its
   `integration.json` as compact JSON in the `mobile-release` environment secret
   `MOBILE_INTEGRATION_RECORD` so the private project revision stays out of
   public logs. The mobile release job confirms the revision
   and version against its checkout before generating the tested-set manifest.
3. Dispatch **Release KOStoryteller** on `kostoryteller`. Confirm it pauses for
   environment review. After approval, download the one-day artifact and
   verify its SHA-256 with `sha256sum -c kostoryteller-*.apk.sha256`. Install
   it over the last distributed APK on a physical device, preserving existing
   settings and login, and confirm playback and OAuth. A dispatch has no
   publication job.
4. Push the matching protected release tag at the verified commit and approve
   the signed build. GitHub attaches the APK, checksum, tested-set manifest and
   notes to the release at that tag. Verify the published assets and advance
   the version-code floor before another release. If asset upload leaves a
   draft, inspect it before retrying. For a published version, correct issues
   with a superseding higher-version build.
