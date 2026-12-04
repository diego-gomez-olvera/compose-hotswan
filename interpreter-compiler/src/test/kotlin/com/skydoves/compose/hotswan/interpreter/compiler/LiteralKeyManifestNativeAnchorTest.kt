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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * The literal key manifest must resolve a directory on Kotlin/Native, where there is no class output
 * directory to anchor on.
 *
 * The IDE seeds `LiteralDiffAnalyzer`'s baselines from these manifests. Without a native manifest, an iOS
 * save finds only manifests left by an Android build, declines with `reason=baseline-seeded` and takes the
 * much slower structural route. Nothing fails: the manifest's contract is that absence means "know
 * nothing", so the gap is invisible.
 */
class LiteralKeyManifestNativeAnchorTest {

  private val tail = LiteralKeyManifest.RELATIVE_DIR

  @Test
  fun `a source path resolves the module build dir with no output directory at all`() {
    val dir = LiteralKeyManifest.dirFor(
      "/w/app/shared/src/commonMain/kotlin/org/x/ScheduleScreen.kt",
      null,
    )
    assertEquals(File("/w/app/shared/build/$tail").absolutePath, dir?.absolutePath)
  }

  @Test
  fun `an output directory WINS over a source path, so JVM placement never moves`() {
    // Not the inverse: on JVM the class output is the anchor with an installed base (several
    // LiteralKeyManifestTest cases depend on it); the source path is only for the backend that has no
    // output directory.
    val out = File("/w/app/other/build/classes/kotlin/main")
    val dir = LiteralKeyManifest.dirFor("/w/app/shared/src/iosMain/kotlin/org/x/Screen.kt", out)
    assertEquals(LiteralKeyManifest.dirFor(out).absolutePath, dir?.absolutePath)
  }

  @Test
  fun `with no source path it falls back to the old output-directory walk, unchanged`() {
    val out = File("/w/app/shared/build/classes/kotlin/main")
    assertEquals(
      LiteralKeyManifest.dirFor(out).absolutePath,
      LiteralKeyManifest.dirFor(null, out)?.absolutePath,
    )
  }

  @Test
  fun `a blank source path is treated as absent, not as a resolvable anchor`() {
    val out = File("/w/app/shared/build/classes/kotlin/main")
    assertEquals(
      LiteralKeyManifest.dirFor(out).absolutePath,
      LiteralKeyManifest.dirFor("   ", out)?.absolutePath,
    )
  }

  @Test
  fun `a GENERATED source under build resolves, because it has no src ancestor`() {
    // Compose Multiplatform hands the compile generated resource collectors under
    // <module>/build/generated/..., and they can come first in the map.
    val dir = LiteralKeyManifest.dirFor(
      "/w/app/shared/build/generated/compose/resourceGenerator/kotlin/x/Res.kt",
      null,
    )
    assertEquals(File("/w/app/shared/build/$tail").absolutePath, dir?.absolutePath)
  }

  @Test
  fun `a package segment named build must not write into the user's source tree`() {
    // A single interleaved walk would meet this `build` three levels below `src` and answer
    // `…/com/example/build/generated/hotswan-v2/literal-keys`: inside the user's sources, where the
    // consumer never looks, so the feature would silently degrade and leave litter in their repo.
    val dir = LiteralKeyManifest.dirFor(
      "/w/app/shared/src/commonMain/kotlin/com/example/build/Foo.kt",
      null,
    )
    assertEquals(File("/w/app/shared/build/$tail").absolutePath, dir?.absolutePath)
  }

  @Test
  fun `a generated source whose path ALSO contains src still resolves to the module build dir`() {
    // The mirror of the case above: `src` wins when both are present, which is what makes the
    // two-pass order safe rather than merely different.
    val dir = LiteralKeyManifest.dirFor(
      "/w/app/shared/build/generated/ksp/src/commonMain/kotlin/Gen.kt",
      null,
    )
    // `src` is found first, so the module root is its parent: /w/app/shared/build/generated/ksp.
    assertEquals(
      File("/w/app/shared/build/generated/ksp/build/$tail").absolutePath,
      dir?.absolutePath,
    )
  }

  @Test
  fun `dirForAny skips candidates that do not resolve and takes the first that does`() {
    val dir = LiteralKeyManifest.dirForAny(
      listOf(
        "", // blank
        "/tmp/loose/Nowhere.kt", // no src and no build ancestor
        "/w/app/shared/src/commonMain/kotlin/x/Screen.kt",
      ),
      null,
    )
    assertEquals(File("/w/app/shared/build/$tail").absolutePath, dir?.absolutePath)
  }

  @Test
  fun `dirForAny with nothing resolvable is null, not an invented directory`() {
    assertNull(LiteralKeyManifest.dirForAny(listOf("", "/tmp/loose/A.kt"), null))
    assertNull(LiteralKeyManifest.dirForAny(emptyList(), null))
  }

  @Test
  fun `neither anchor resolvable yields null, so the caller skips the write as before`() {
    // A source path with no `src` ancestor is exactly the shape that must not invent a directory.
    assertNull(LiteralKeyManifest.dirFor("/tmp/loose/Screen.kt", null))
    assertNull(LiteralKeyManifest.dirFor(null, null))
  }
}
