# Android conventions

- `core/` owns immutable domain values, screen state, navigation and cancellable work. Actions run on the UI dispatcher. Keep framework and wire types out of this module.
- `server/` implements `ChatClient` for HTTPS and for the demo. Keep wire DTOs private to this module. Read and write requests go through the same transport. Don't automatically retry sends.
- `app/` owns Android lifecycle, Keystore, DataStore, and Compose. Give rows immutable values and callbacks. Store drafts by conversation, never in the saved-state bundle. Route server operations through the store.
- Use `ui/Theme.kt`, `ui/Controls.kt`, Material Symbols and localized string resources. Keep hairline borders, small corners, 48 dp targets and readable widths. Check dark mode, keyboard insets and system Back when changing a screen.
- Keep dependency versions in `gradle/libs.versions.toml`. Use `scripts/check.sh`; `./gradlew :core:test :server:test` is the fast feedback loop. Use synthetic fixtures or MockWebServer, never real accounts, for tests.
