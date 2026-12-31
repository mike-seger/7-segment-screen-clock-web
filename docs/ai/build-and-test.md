# Build and test

## Web
- Local server: `python3 ./web/no-cache-server.py`
- Contract-style web tests: `cd web-test && npm install && npm run ui:gap:test`

## Android
- Build: `cd mobile/wv-clock && ./gradlew assembleDebug`
- Deploy: `cd mobile/wv-clock && ./gradlew deployToDevice`
- Wrapper bootstrap (if needed): `cd mobile/wv-clock && gradle wrapper`

## Desktop
- Install dependencies: `cd desktop && npm install`
- Start app: `cd desktop && npm start`
- Package mac app: `cd desktop && npm run package:mac`
- Build and install mac app into `/Applications`: `cd desktop && npm run package:install`
- Icon: `desktop/build/icon.icns` is generated from `web/icon.svg` on every package run (`desktop/scripts/generate-icon.sh`, requires `rsvg-convert` and macOS `iconutil`)
- Build info: every package run regenerates `desktop/build-info.json` (`buildTime`, `gitCommit`) via `desktop/scripts/generate-build-info.js`; bundled into the app for `/api/info` Build / Git commit

## Notes
- Build outputs are generated in [mobile/wv-clock/app/build/](../../mobile/wv-clock/app/build) and [desktop/dist/](../../desktop/dist) when packaging.
- The Android build copies the repository web tree into app assets before compilation.
