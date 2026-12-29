# Repository Guidelines

## Project Structure & Module Organization

- `:okcronet` is the Android library (min SDK 21). Start in `okcronet/src/main/java/okcronet/`. `CronetClient` creates calls, `RealCall` runs the interceptor chain, and `CallCronetInterceptor` sends requests through Cronet. HTTP types such as `Request`, `Response`, and `Headers` live in `http/`.
- `:app` is the demo (min SDK 24). Find `MainActivity.kt` and `LogInterceptor.kt` under `app/src/main/java/`, and layouts, strings, and icons under `app/src/main/res/`.
- The library declares Cronet as `compileOnly`. The demo supplies the runtime. When upgrading Cronet, check both `gradle/libs.versions.toml` and `app/build.gradle.kts`.

## Build, Test, and Development Commands

Use JDK 17 and install Android SDK platforms 34 (library) and 37 (demo). Run the Gradle wrapper from the repository root.

| Command | Purpose |
| --- | --- |
| `./gradlew :okcronet:assembleDebug :app:assembleDebug` | Build the library AAR and demo APK. |
| `./gradlew :app:installDebug` | Install the demo on a connected device or emulator. |
| `./gradlew :app:testDebugUnitTest` | Run local JVM tests. |
| `./gradlew :app:connectedDebugAndroidTest` | Run instrumented tests on a device or emulator. |
| `./gradlew :okcronet:lintDebug :app:lintDebug` | Run Android Lint on both modules. |

For a smoke test, open **okcronet**, tap **Test**, and check the HTTP status, negotiated protocol, and timing for the GitHub request.

## Coding Style & Naming Conventions

Follow the official Kotlin style configured in `gradle.properties`. Use four spaces, PascalCase for types, lowerCamelCase for functions and properties, and snake_case for Android resources. Keep implementation classes `internal` and follow the existing `Builder` pattern for client options.

## Testing Guidelines

The demo contains example tests only. Add JUnit 4 tests under `app/src/test/java/` and AndroidJUnit4 tests under `app/src/androidTest/java/`. Name classes `*Test` and describe expected behavior in methods such as `cancelBeforeExecute_throwsIOException`. For call lifecycle changes, check both `execute()` and `enqueue()`. The build sets no coverage threshold.

## Commits & Pull Requests

Recent commits favor `type(scope): summary`, often in Chinese. Use a focused subject such as `feat(core): support request cancellation` or `docs(readme): update setup examples`.

Describe the behavior change, link related issues, and list checks run. Include screenshots for visible demo changes. Keep `README.md` and `README_CN.md` in sync when changing public examples.
