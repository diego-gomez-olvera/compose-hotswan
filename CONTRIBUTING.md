# Contributing to Compose HotSwan

Thanks for your interest in improving Compose HotSwan. Bug reports, fixes, documentation and new
features are all welcome.

## Reporting issues

Open an issue at [github.com/skydoves/compose-hotswan/issues](https://github.com/skydoves/compose-hotswan/issues).
A useful report includes:

- the HotSwan version (the IDE plugin and the Gradle plugin should match),
- your IDE and its version, and your Kotlin, Android Gradle Plugin and Gradle versions,
- the platform you reload on (Android device or emulator, Compose Desktop, iOS simulator),
- the edit you made and what happened, including the output in the HotSwan tool window.

For security problems, follow [SECURITY.md](SECURITY.md) instead of opening a public issue.

## Building

The requirements and commands are the same as in the
[README](README.md#building-from-source): JDK 17, the Android SDK (platforms 36 and 35) with NDK
28.2.13676358 and CMake 3.22.1, and macOS on Apple Silicon with Xcode for the `hotswan-ios` build.

```bash
./gradlew publishToMavenLocal -Photswan.skipPluginFixtures=true --no-configuration-cache
./gradlew check
```

Two fixture modules, `:interpreter-fixtures:rewrite-canary` and `:interpreter-fixtures:suspend-coverage`,
apply the HotSwan Gradle plugin itself at the `VERSION_NAME` in `gradle.properties`, and the build
resolves HotSwan artifacts from Maven Local only. That is why the first command publishes to Maven
Local with those fixtures skipped. Run it again after changing the Gradle plugin, the compiler plugins
or the runtime, or the fixtures keep checking your previous build.

If you open the project in the IDE before that first publish, the Gradle sync fails with
`Plugin [id: 'com.github.skydoves.compose.hotswan.compiler', version: '<VERSION_NAME>'] was not found`.
Run the publish command first, or sync with `hotswan.skipPluginFixtures=true` in
`~/.gradle/gradle.properties` and remove it again once the plugin is published, so the fixtures are
built again.

The iOS runtime is a separate Gradle build; see [`hotswan-ios/README.md`](hotswan-ios/README.md).

## Testing

- `./gradlew check` runs the unit tests, the public API checks and the formatting check.
- `./gradlew :<module>:test` runs one module's tests, for example `./gradlew :interpreter-compiler:test`.
- `./gradlew :testbench-android:connectedDebugAndroidTest` runs the composition host on real ART. It
  needs a connected device or a running emulator (API 26 or newer), so `check` does not run it.
  `./gradlew :testbench-android:pullParityLegReport` runs it and copies its report for
  `./gradlew :testbench:parityMatrix`.
- `./gradlew :plugin:runIde` starts a sandbox IDE with your build of the plugin, for trying a change
  end to end against a project of your own.
- `./hotswan-ios/gradlew -p hotswan-ios macosArm64Test apiCheck spotlessCheck` checks the `hotswan-ios`
  build, which `./gradlew check` does not cover. The published `interpreter-runtime-ios` module and
  `:ui-consumer` only target iOS, so their tests run only under `iosSimulatorArm64Test`; run it as well
  when you change them.

Please add or update tests with your change, and make sure the tests you added actually ran.

## Code style

Formatting is enforced by [Spotless](https://github.com/diffplug/spotless):

- Kotlin sources in most modules are formatted with ktlint (2-space indentation).
- The `:plugin` module and the `hotswan-ios` build check license headers only.
- Every source file starts with the Apache 2.0 license header. The templates are in
  [`spotless/`](spotless).

Run this before you commit:

```bash
./gradlew spotlessApply
```

## Public API

Published modules use Kotlin's explicit API mode, and the
[binary-compatibility-validator](https://github.com/Kotlin/binary-compatibility-validator) compares
their public API with the dumps checked in under each module's `api/` directory.

- `./gradlew apiCheck` fails when the public API changed. It runs as part of `check`.
- After an intended API change, run `./gradlew apiDump` and commit the updated `.api` files with your
  change, so reviewers can see exactly what the public surface gained or lost.

The `hotswan-ios` build has its own klib dumps; run the same tasks there with
`./hotswan-ios/gradlew -p hotswan-ios apiCheck` and `apiDump`.

## Pull requests

- Keep a pull request focused on one change, and explain why the change is needed.
- Make sure `./gradlew check` passes, and, if you touched `hotswan-ios`, the `hotswan-ios` checks above.
- Update the documentation when you change behavior a user can see.

## License

Compose HotSwan is licensed under the [Apache License, Version 2.0](LICENSE). As described in
Section 5 of that license, any contribution you intentionally submit for inclusion in the project is
licensed under the same terms, without any additional terms or conditions.
