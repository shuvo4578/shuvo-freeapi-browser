# FreeAPI Browser

A standalone Android browser and local API gateway built with Kotlin and Mozilla GeckoView. It keeps browser profiles isolated on-device and exposes an OpenAI-compatible endpoint on the device for clients that need to connect to a signed-in browser session.

## Features

- Firefox GeckoView engine with separate browser contexts for user profiles.
- On-device profile and session management; browser cookies are not included in this repository.
- Local OpenAI-compatible HTTP API with model listing, chat completions, streaming, and tool-call translation.
- Round-robin selection across available profiles, with cooldown and fallback handling.
- Foreground service and optional boot receiver for keeping the local service available.
- Android build workflow produces a debug APK artifact.

## Build

Requirements: JDK 17, Android SDK platform 36, and Gradle 8.14.3.

```sh
cd android
gradle :app:assembleDebug --no-daemon
```

GitHub Actions builds the debug APK. Local builds require the Android SDK and JDK 17. No APK, browser cookie, signing key, account data, or API key is stored in this repository.

## Run

Install the debug APK on an Android device (minimum Android API 26). Create a local browser profile in the app and configure the service from its dashboard. The API binds to `127.0.0.1:8787`; clients on the same device can use `http://127.0.0.1:8787/v1` and the local API key displayed by the app.

## Limitations

- The upstream web service is unofficial and may change or block requests.
- Authentication, streaming, account fallback, battery use, and Android background behavior need device testing.
- Tool-enabled replies are buffered while tool calls are parsed; some generation settings are best-effort.
- This project is for local development and learning. Use only accounts and services you are authorized to access.

## Privacy

Profiles, cookies, and generated API keys are local app data. They are intentionally excluded from source control. Keep the service bound to the device and do not share profile data or credentials.
