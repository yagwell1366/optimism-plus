# Contributing to Optimism +

Read the [setup guide](docs/getting-started.md) and [architecture map](docs/architecture.md). Start with a small change you can demonstrate using fictional data. For a security issue, follow [private reporting](SECURITY.md).

## Before a pull request

1. Branch from the current main branch. Describe the behavior you want to change and one example of it.
2. Keep Kotlin and Rust callers in sync when changing a JNI payload or local route. Pair fixes with a regression test. Cover offline behavior, cancellation and denied permissions where relevant.
3. Update the related documentation and [changelog](CHANGELOG.md). Use cropped screenshots from a disposable workspace for UI changes. Check light and dark themes, text scaling and keyboard visibility.
4. Review the diff, including new files. Exclude keys, provider URLs containing secrets, recordings, databases, local SDK paths and generated outputs. Describe what you tested and what you could not verify.

## Checks from the repository root

Use Python 3.11, JDK 17 or 21, the Android SDK and NDK in the setup guide, and rustup. The repository check inspects tracked and non-ignored untracked files. It checks relative links, common private files and key patterns, and the wrapper JAR digest. It cannot certify the absence of secrets.

```sh
python3 scripts/check_repo.py
python3 android/prepare_memory.py
python3 android/prepare_voice.py
rustup toolchain install 1.90.0 --profile minimal --component clippy,rustfmt --target aarch64-linux-android,x86_64-linux-android
```

From **each** of `android/assistant-core` and `android/native-audio` run the following. Cargo reads its toolchain pin from the current directory.

```sh
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
```

From **android/native-audio/** build the host library, then run the Android and JNI checks from **android/**.

```sh
cargo build --release --locked
cd ..
bash gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
java -Xcheck:jni -Djava.library.path=native-audio/target/release -cp app/build/tmp/kotlin-classes/debug native-audio/tests/AudioSmoke.java
```

On PowerShell use `python` and `.\gradlew.bat` in place of `python3` and `bash gradlew`. Quote the entire `"-Djava.library.path=native-audio/target/release"` argument. The [CI workflow](.github/workflows/checks.yml) uses Linux. Android lint writes its report under `android/app/build/reports/`.

## Isolated device checks

Use a disposable Android device or emulator with one authorized target. The probe has its own package and synthetic data. The default run uses a loopback chat fixture and also tries the public OpenRouter catalog. It needs no personal key. Run from **android/**.

```sh
bash gradlew -PisolatedProbe assembleDebug assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w com.ayaf.personalassistant.probe.test/com.ayaf.personalassistant.MemoryProbe
adb shell am instrument -w -e goals true com.ayaf.personalassistant.probe.test/com.ayaf.personalassistant.MemoryProbe
adb shell am instrument -w -e transcription true com.ayaf.personalassistant.probe.test/com.ayaf.personalassistant.MemoryProbe
# On an unlocked Android 10+ device, grant notifications to the probe first on Android 13+.
adb shell am instrument -w -e attachments true com.ayaf.personalassistant.probe.test/com.ayaf.personalassistant.MemoryProbe
```

Look for `PASS` and instrumentation code `-1`. Inspect any `failure` result. The probe and normal builds reuse the same APK output path. Rebuild **without** `-PisolatedProbe` before installing a normal debug update. Never uninstall the main app as a test setup step.

## Project etiquette

Focus reviews on the change, explain trade-offs and respect contributors' privacy. Submit only work you have the right to share under the [project license](LICENSE). Identify the source and terms of new third-party components in [the inventory](THIRD_PARTY.md).
