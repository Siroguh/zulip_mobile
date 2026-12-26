# Zurill mobile

- Keep platform code in its platform directory. Start with `android/README.md` and `shared/README.md`. Native Android uses Kotlin and Compose; a future iOS client should use SwiftUI and the same behavior contract.
- Keep `shared/fixtures` synthetic. Add an example and a regression test for new wire shapes. Never log account secrets, message bodies or server responses, or commit local SDK paths and signing material.
- `main` is the integration branch. Keep each commit focused and buildable. Run `android/scripts/check.sh` for Android changes. Validate user-visible flows on an emulator with the demo account and report the device and results.
- Document changes to platform behavior in the same commit. Check the [Zulip API](https://zulip.com/api/) before changing request fields or assuming server capabilities.
