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
package com.skydoves.compose.hotswan.watcher

import com.skydoves.compose.hotswan.watcher.FileChangeWatcher.Companion.isWatchableSourceSetPath
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The watcher's production-source predicate. A case-sensitive allow-list of literal segments would
 * make any differently spelled source set invisible: no auto-reload, and nothing logged, because a
 * filtered-out VFS event never arrives (a KMP project's `src/iOSMain/`, for example).
 *
 * Every case below is a source-set spelling a real consumer ships, so the list doubles as the compatibility
 * statement for what an IDE-driven reload will notice.
 */
class WatchableSourceSetPathTest {

  @Test fun `the six spellings the old allow-list had are still watched`() {
    for (set in listOf("main", "commonMain", "androidMain", "iosMain", "debug", "release")) {
      assertTrue(set, isWatchableSourceSetPath("/p/app/src/$set/kotlin/A.kt"))
    }
  }

  @Test fun `iOSMain with a capital OS is watched`() {
    // Kotlin's default-hierarchy source set is `iosMain`, whose default srcDir resolves to an on-disk
    // `src/iOSMain/` on a case-insensitive macOS filesystem, so the build is happy while a case-sensitive
    // watcher would be blind and iOS-specific edits would silently never trigger a reload.
    assertTrue(isWatchableSourceSetPath("/p/common/src/iOSMain/kotlin/com/surrus/common/ui/ISSMapView.ios.kt"))
    assertTrue(isWatchableSourceSetPath("/p/common/src/IOSMAIN/kotlin/A.kt"))
  }

  @Test fun `desktop apple and per-target source sets are watched`() {
    // `jvmMain`/`desktopMain` are the Compose Desktop leg.
    for (set in listOf(
      "jvmMain",
      "desktopMain",
      "appleMain",
      "nativeMain",
      "iosSimulatorArm64Main",
      "iosArm64Main",
      "wasmJsMain",
      "jsMain",
    )) {
      assertTrue(set, isWatchableSourceSetPath("/p/shared/src/$set/kotlin/A.kt"))
    }
  }

  @Test fun `test source sets are NOT watched`() {
    for (set in listOf(
      "test",
      "commonTest",
      "androidTest",
      "iosTest",
      "iosSimulatorArm64Test",
      "androidInstrumentedTest",
      "androidUnitTest",
      "jvmTest",
      "androidDeviceTest",
    )) {
      assertFalse(set, isWatchableSourceSetPath("/p/app/src/$set/kotlin/ATest.kt"))
    }
  }

  @Test fun `test exclusion is case-insensitive`() {
    assertFalse(isWatchableSourceSetPath("/p/app/src/CommonTEST/kotlin/A.kt"))
  }

  @Test fun `a path with no src segment is not watched`() {
    assertFalse(isWatchableSourceSetPath("/p/app/build/generated/A.kt"))
    assertFalse(isWatchableSourceSetPath("/p/app/build.gradle.kts"))
  }

  @Test fun `a file directly under src belongs to no source set`() {
    assertFalse(isWatchableSourceSetPath("/p/app/src/A.kt"))
    assertFalse(isWatchableSourceSetPath("/p/app/src/"))
  }

  @Test fun `a nested directory named test does not disqualify a production source set`() {
    // Only the first segment after `/src/` decides: a `test` package or resource dir inside a production
    // source set is still production source.
    assertTrue(isWatchableSourceSetPath("/p/app/src/main/kotlin/com/example/test/Helper.kt"))
    assertTrue(isWatchableSourceSetPath("/p/app/src/commonMain/composeResources/values/test.xml"))
  }
}
