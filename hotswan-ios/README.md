# hotswan-ios

The iOS simulator runtime for Compose HotSwan. It is a separate Gradle build, with its own wrapper and
settings (root project `interpreter-runtime-ios`), because it compiles Kotlin/Native and is published
once per Kotlin line.

Apps do not depend on these artifacts directly. The HotSwan Gradle plugin adds
`interpreter-runtime-ios` to the module that declares your iOS framework, exports it on debug
frameworks, and wraps your Compose entry point so it can be reloaded. See the
[main README](../README.md) for setup.

## How the iOS leg reloads

Kotlin/Native has no in-place code swap, so each save takes one of three tiers, and the IDE reports
which one it took:

- **Instant.** The edit is sent as an op-stream over a loopback socket into the running app and
  interpreted in place. There is no link and no new image.
- **Reload delta** (the default on the simulator). The changed code is built into a small dynamic
  image that the running app loads. The process and the composition stay as they are.
- **Full.** A warm restart: the framework is relinked, the app's reload container loads it and swaps
  the root view controller, and saveable state is restored from a file in the same process.

## Modules

| Module | Published | Role |
|---|---|---|
| `:` (root) | `interpreter-runtime-ios` | App-side shell: reload container, `HotSwanReloadableRoot`, saved-state codec and savers, delta delivery. |
| `:interpreter-runtime-native` | `interpreter-runtime-native` | Transport: loopback socket server, wire codec, reload handler. |
| `:interpreter-runtime-compose` | `interpreter-runtime-compose` | Compose side of the op-stream path: reload registry, op-stream interpreter, slot-key differ. |
| `:interpreter-testbed` | no | Tests for the op-stream engine, runnable headless on macOS. |
| `:cross-module-consumer`, `:ui-consumer` | no | Test fixtures compiled with the HotSwan compiler plugin. |

The published modules target `iosSimulatorArm64` and `iosArm64`; reload itself runs on the simulator
only. `:interpreter-runtime-native` and `:interpreter-runtime-compose` also target `macosArm64`, which
is what the headless tests run on.

## Building and testing

You need macOS on Apple Silicon, Xcode with an iOS simulator runtime installed, and JDK 17.

The test fixtures compile against the root build's compiler plugin at the root `VERSION_NAME`, and
this build resolves HotSwan artifacts from Maven Local only. Publish the root build there before
building or testing:

```bash
./gradlew publishToMavenLocal -Photswan.skipPluginFixtures=true --no-configuration-cache
```

Then, from the repository root:

```bash
./hotswan-ios/gradlew -p hotswan-ios assemble
./hotswan-ios/gradlew -p hotswan-ios macosArm64Test          # headless tests
./hotswan-ios/gradlew -p hotswan-ios iosSimulatorArm64Test   # tests on the iOS simulator
```

Spotless checks license headers in this build (`spotlessApply` fixes them), and the public klib API
is checked against the dumps in `api/` with `apiCheck` and `apiDump`, the same as the root build.

## Kotlin lines and publishing

A Kotlin/Native klib records an ABI version, and a compiler refuses a klib built by a newer Kotlin
than itself. The runtime is therefore built once per Kotlin line. The default line is built with the
Kotlin version in `hotswanIosKotlinVersion` (2.4.21) and published under the plain version. Each
version listed in `hotswanIosExtraKotlinLines` (currently 2.3.21) is published with a
`-kotlin<major>.<minor>` suffix, for example `2.3.0-kotlin2.3`. The Gradle plugin picks the
coordinate from the consumer's Kotlin version: 2.4 and newer resolve the plain version, 2.3.x
resolves the `-kotlin2.3` variant, and on older versions the iOS leg stays inert and says so.

Publish every line with `scripts/publish-ios-runtime-lines.sh`. It runs `publishToMavenLocal` by
default (`--task` picks another publishing task), refuses to run when this build's `VERSION_NAME`
differs from the root build's, and finishes with `scripts/ios-runtime-line-parity.sh`, which checks
that each published line carries the ABI version and the symbols its coordinate promises. A plain
`publishToMavenLocal` in this build publishes only the default line.

## State

What survives an iOS reload depends on the tier:

- **Instant and reload delta** keep the process and the composition, so `remember`,
  `rememberSaveable`, scroll position and the navigation stack are untouched. An edit that changes a
  composable's own slot shape may re-create that composable's group, which resets its `remember`
  state and everything it composes; state in its caller is untouched. A composable whose reloaded
  body throws is contained, and that resets its state too.
- **Full** restarts the Kotlin world in the same process. `rememberSaveable` state, `LazyColumn`
  scroll position and the navigation back stack are restored from a file the app saves periodically,
  so a change made just before the swap can come back as its previous value. Plain `remember` of
  serializable values (primitives, `String`, enums, `@Serializable` types, snapshot collections) is
  promoted to `rememberSaveable` at compile time and survives as well (`iosPromoteRemember`, on by
  default). Non-serializable values such as `CoroutineScope`, `Job`, `Flow`, `ViewModel`, live
  handles and lambdas reset, the same as across Android process death.
- A structural edit that shifts positional keys can leave saved state unreachable, so that state
  resets.

`hotswanRemember(key) { ... }` is deprecated. No compiler pass emits it and it sits outside the
guarantees of the automatic promotion. There is no supported one-line remedy today for state that a
structural edit resets.
