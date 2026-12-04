/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.skydoves.compose.hotswan.interpreter.runtime

/**
 * Platform values [ReflectionArtBridge] gates on, read reflectively so the bridge's `MethodHandle`
 * logic stays platform-neutral and this module has no compile-time `android.*` reference. The gates
 * exist because ART's `java.lang.invoke.Transformers$Spreader` and the `privateLookupIn` super-call
 * path behave differently across Android API levels, which the desktop HotSpot JVM does not.
 * Portable policy lives in [ArtBridgePolicy].
 */
internal object ArtBridgePlatform {

  /** Android 13 (`Build.VERSION_CODES.TIRAMISU`), the API floor for the reworked MethodHandle transformers. */
  const val TIRAMISU_SDK: Int = 33

  /**
   * ART API level: `Build.VERSION.SDK_INT` on a device, `0` on a host or desktop JVM (there is no
   * `android.os.Build` to read, and this module's tests have no Android classes on the classpath).
   * The default for [ReflectionArtBridge]'s `sdkInt`; tests may inject a specific level.
   *
   * For every gate that reads this, `0` means host, not an ancient Android. A plain
   * `sdkInt < SOME_API` check would fire on desktop and disable a path HotSpot supports; write
   * `sdkInt in 1 until SOME_API`, or carve out `0` explicitly as [spreaderApiSafe] does.
   */
  val sdkInt: Int = runCatching {
    Class.forName("android.os.Build\$VERSION").getField("SDK_INT").getInt(null)
  }.getOrDefault(0)

  /**
   * Whether ART's `MethodHandle.asSpreader` binds positional arguments correctly. API 32 and below
   * mis-binds shapes the per-descriptor exclusions cannot catch, so the bridge avoids the spreader
   * below [TIRAMISU_SDK]. `sdkInt == 0` (host JVM, unit tests) keeps it on; HotSpot is always correct.
   */
  val spreaderApiSafe: Boolean = sdkInt == 0 || sdkInt >= TIRAMISU_SDK

  /**
   * True on a host or desktop JVM, false on an Android device.
   *
   * Used for user-visible reload messages: text written for Android ("resident in the install-time
   * DEX", "rebuild + reinstall") names a remedy a desktop user cannot perform.
   *
   * Derived from the absence of `android.os.Build`, not from `sdkInt == 0`. The two agree today, but a
   * desktop platform layer could report a high `sdkInt` to keep the ART quirk gates permissive, and
   * `sdkInt == 0` would then call desktop a device. [deriveIsHostJvm] pins this.
   *
   * True in every unit test of this module (no Android classes on the test classpath), so code that
   * branches on it takes it as an explicit parameter and tests choose the branch deliberately.
   */
  val isHostJvm: Boolean = deriveIsHostJvm(hasAndroidBuildClass(), sdkInt)

  /**
   * The [isHostJvm] predicate as a pure function. [sdkInt] is accepted and deliberately ignored, so
   * `deriveIsHostJvm(hasBuildClass = false, sdkInt = 9999)` must still answer `true` and a regression
   * to an `sdkInt`-based derivation fails that case. A device always has `android.os.Build`; a
   * HotSpot JVM never does.
   */
  internal fun deriveIsHostJvm(hasBuildClass: Boolean, sdkInt: Int): Boolean {
    // `sdkInt` is intentionally unused (see the KDoc); `PlatformSeamsTest` relies on that.
    @Suppress("UNUSED_EXPRESSION")
    sdkInt
    return !hasBuildClass
  }

  /**
   * True inside an app process on Android's runtime. Not [isHostJvm]'s negation: layoutlib (Android Studio's
   * Compose Preview) and Robolectric run on a desktop JVM with `android.os.Build` on the classpath. ART reports
   * `java.vm.name` as "Dalvik"; HotSpot and the JetBrains runtime do not.
   */
  val runsOnArt: Boolean = deriveRunsOnArt(System.getProperty("java.vm.name"))

  /** The [runsOnArt] predicate as a pure function. */
  internal fun deriveRunsOnArt(vmName: String?): Boolean = vmName?.startsWith("Dalvik") == true

  /**
   * Whether `android.os.Build` resolves here, without initializing it: running its static initializer
   * could fail on a device and wrongly report a host JVM, while resolution alone runs no code.
   */
  private fun hasAndroidBuildClass(): Boolean = runCatching {
    Class.forName("android.os.Build", false, ArtBridgePlatform::class.java.classLoader)
  }.isSuccess

  /**
   * Reads an Android system property via `android.os.SystemProperties.get(key)` (a JVM `-D` property
   * cannot be set for an Android app), or null off-device.
   */
  fun readSystemProperty(key: String): String? = runCatching {
    val m = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
    m.invoke(null, key) as? String
  }.getOrNull()
}
