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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The consumer Kotlin floor guard ([ConsumerKotlinFloor]).
 *
 * A consumer on a too-old Kotlin gets an `IrGenerationExtensionException` naming a raw JVM descriptor
 * and nothing else: no version, no requirement, no remedy, no mention of HotSwan. The guard puts those
 * facts on screen first, so these tests lock two things:
 *
 *  1. the threshold: a below-floor version must fire, and a supported one must never fire; and
 *  2. the content: the message must name the detected version, the required version, and what to do.
 *     A guard whose message names neither number has not fixed anything, and no threshold test would
 *     notice.
 *
 * The threshold is 2.3.20, not 2.3.21: every `org.jetbrains.kotlin.*` member reference in the shipped
 * compiler-plugin bytecode resolves against 2.3.20 and 2.3.21, while 2.3.10 and 2.3.0 fail on the same
 * symbols (the `IrDeclarationOrigin.Companion` getter retype, the new `IrAnnotation` vocabulary, and the
 * `FirSimpleFunction`→`FirNamedFunction` rename all landed in 2.3.20). Firing at 2.3.21 would warn users
 * whose builds link perfectly. The remedy still points at 2.3.21 (the declared, tested floor), which is
 * why the two constants are separate and why [belowFloorMessage_namesDetectedRequiredAndRemedy] checks
 * for both numbers.
 */
class ConsumerKotlinFloorTest {

  // ── Threshold: below the floor must fire ────────────────────────────────────────────────────────

  @Test
  fun kotlin230_isBelowFloor() {
    // A version that fails to resolve the plugin's compiler symbols.
    assertEquals(true, ConsumerKotlinFloor.isBelowFloor("2.3.0"))
  }

  @Test
  fun kotlin2310_isBelowFloor() {
    // 2.3.10 fails on the same symbol set as 2.3.0: every one of the three root causes landed in 2.3.20, so
    // there is no partial-support middle ground.
    assertEquals(true, ConsumerKotlinFloor.isBelowFloor("2.3.10"))
  }

  @Test
  fun olderMinorAndMajorLines_areBelowFloor() {
    // Guards the comparison against a naive string compare, where "2.10.0" < "2.3.0" lexically.
    assertEquals(true, ConsumerKotlinFloor.isBelowFloor("2.2.21"))
    assertEquals(true, ConsumerKotlinFloor.isBelowFloor("1.9.24"))
  }

  @Test
  fun belowFloorPreRelease_stillFires() {
    // A qualifier must not smuggle a broken version past the guard.
    assertEquals(true, ConsumerKotlinFloor.isBelowFloor("2.3.0-RC2"))
  }

  // ── Threshold: at or above the floor must stay silent ───────────────────────────────────────────

  @Test
  fun kotlin2320_theMeasuredFloor_isSilent() {
    // The false-positive guard. 2.3.20 resolves every referenced symbol, so its build works and it must never
    // be warned, even though the declared floor is 2.3.21.
    assertEquals(false, ConsumerKotlinFloor.isBelowFloor("2.3.20"))
  }

  @Test
  fun kotlin2321_theDeclaredFloor_isSilent() {
    assertEquals(false, ConsumerKotlinFloor.isBelowFloor("2.3.21"))
  }

  @Test
  fun newerVersions_areSilent() {
    assertEquals(false, ConsumerKotlinFloor.isBelowFloor("2.4.0"))
    assertEquals(false, ConsumerKotlinFloor.isBelowFloor("2.4.10"))
    // A future major must not be read as "below" by a patch-only comparison.
    assertEquals(false, ConsumerKotlinFloor.isBelowFloor("3.0.0"))
    // Two-digit patch vs one-digit: 2.3.100 is newer than 2.3.20, not older.
    assertEquals(false, ConsumerKotlinFloor.isBelowFloor("2.3.100"))
  }

  @Test
  fun floorPreRelease_isSilent() {
    // A pre-release of the floor is the floor for our purposes; warning it would be noise.
    assertEquals(false, ConsumerKotlinFloor.isBelowFloor("2.3.20-Beta2"))
    assertEquals(false, ConsumerKotlinFloor.isBelowFloor("2.4.0-dev-1234"))
  }

  // ── Unparseable ⇒ unknown ⇒ silent, and never an exception ──────────────────────────────────────

  @Test
  fun unparseableVersions_areUnknownNotBelow() {
    // `null` (not `true`) is the contract: this runs at configuration time on every consumer build, so a
    // version string in a shape we did not anticipate must produce silence: never a scary message about a
    // project that is probably fine, and never a thrown exception that would break a healthy build.
    listOf(
      "",
      "   ",
      "abc",
      "2.x.1",
      "2..1",
      "-2.3.0",
      "2.3.-1",
    ).forEach { assertNull("'$it' must be UNKNOWN, not a verdict", ConsumerKotlinFloor.isBelowFloor(it)) }
  }

  @Test
  fun twoComponentVersion_isUnknownRatherThanGuessed() {
    // Deliberately not read as 2.3.0. KGP always reports three components, so two means our format
    // assumption is already wrong, and guessing the missing patch (`"2.3"` as `2.3.0`) would fire the guard
    // on a guess.
    assertNull(ConsumerKotlinFloor.isBelowFloor("2.3"))
    assertNull(ConsumerKotlinFloor.isBelowFloor("2"))
    assertNull(ConsumerKotlinFloor.isBelowFloor("2.3.21.1"))
  }

  // ── The message must stay actionable ────────────────────────────────────────────────────────────

  @Test
  fun belowFloorMessage_namesDetectedRequiredAndRemedy() {
    val message = ConsumerKotlinFloor.belowFloorMessage("2.3.0")
    // (1) the version we detected: without it the user cannot tell which of their versions is meant.
    assertTrue("must name the detected version: $message", message.contains("2.3.0"))
    // (2) the version we require, and (3) the version to move to. Both numbers, on purpose.
    assertTrue(
      "must name the required minimum: $message",
      message.contains(ConsumerKotlinFloor.MIN_LINKABLE_KOTLIN_VERSION),
    )
    assertTrue(
      "must name the recommended/declared floor as the remedy target: $message",
      message.contains(ConsumerKotlinFloor.RECOMMENDED_CONSUMER_KOTLIN_VERSION),
    )
    // (4) an action, not just a diagnosis. This is the half the raw compiler error omits entirely.
    assertTrue("must say what to do: $message", message.contains("To fix it"))
    // (5) attribution: the raw error never mentions HotSwan, which is why users conclude HotSwan is broken
    // rather than that their Kotlin is old.
    assertTrue("must identify itself as HotSwan: $message", message.startsWith("hotswan:"))
    // (6) name the error the user is about to see, so they can connect the two.
    assertTrue(
      "must connect to the error the user will see next: $message",
      message.contains("Internal compiler error"),
    )
  }

  // ── End-to-end on a real Project: fires once, and only when it should ───────────────────────────

  @Test
  fun warnIfBelowFloor_firesOncePerBuild_notOncePerModule() {
    // A real multi-module consumer applies this plugin to every module. Thirty identical copies of a
    // long message is how a real warning gets scrolled past, so the second module must be silent.
    val root = ProjectBuilder.builder().withName("root").build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    val ui = ProjectBuilder.builder().withName("ui").withParent(root).build()

    assertTrue("the first below-floor module must warn", ConsumerKotlinFloor.warnIfBelowFloor(app, "2.3.0"))
    assertFalse("a second module must NOT repeat the warning", ConsumerKotlinFloor.warnIfBelowFloor(ui, "2.3.0"))
    assertFalse("nor must the same module twice", ConsumerKotlinFloor.warnIfBelowFloor(app, "2.3.0"))
  }

  @Test
  fun warnIfBelowFloor_isSilentForSupportedAndUnknownVersions() {
    // "Off ⇒ unchanged": a supported consumer must observe nothing at all. Each case gets a fresh root so a
    // previous test's once-per-build claim cannot be what makes this pass.
    fun freshProject() = ProjectBuilder.builder().withName("app")
      .withParent(ProjectBuilder.builder().withName("root").build()).build()

    assertFalse("the lowest tested version must not warn", ConsumerKotlinFloor.warnIfBelowFloor(freshProject(), "2.3.20"))
    assertFalse("the declared floor must not warn", ConsumerKotlinFloor.warnIfBelowFloor(freshProject(), "2.3.21"))
    assertFalse("a newer Kotlin must not warn", ConsumerKotlinFloor.warnIfBelowFloor(freshProject(), "2.4.10"))
    // Unparseable ⇒ silent.
    assertFalse("an unreadable version must not warn", ConsumerKotlinFloor.warnIfBelowFloor(freshProject(), "banana"))
    // `null` is the "we could not ask" case (no Kotlin plugin applied, or the accessor threw). It must
    // be silent and must not throw: this is the path that would otherwise break innocent builds.
    assertFalse("an absent version must not warn", ConsumerKotlinFloor.warnIfBelowFloor(freshProject(), null))
  }

  @Test
  fun warnIfBelowFloor_stillFiresForABelowFloorProjectAfterSilentOnes() {
    // Ordering guard: the silent cases above must not consume the once-per-build claim. If a supported
    // module were to "spend" the claim, a genuinely below-floor module later in the build would go unwarned.
    val root = ProjectBuilder.builder().withName("root").build()
    val supported = ProjectBuilder.builder().withName("supported").withParent(root).build()
    val old = ProjectBuilder.builder().withName("old").withParent(root).build()

    assertFalse(ConsumerKotlinFloor.warnIfBelowFloor(supported, "2.4.10"))
    assertTrue("the below-floor module must still warn", ConsumerKotlinFloor.warnIfBelowFloor(old, "2.3.0"))
  }

  // ── Newer than the newest verified Kotlin ───────────────────────────────────────────────────────

  @Test
  fun newerThanVerified_keysOnTheKotlinLine() {
    val verified = ConsumerKotlinFloor.NEWEST_VERIFIED_KOTLIN_VERSION.split('.').map { it.toInt() }
    val (major, minor) = verified[0] to verified[1]
    assertEquals(false, ConsumerKotlinFloor.isNewerThanVerified(ConsumerKotlinFloor.NEWEST_VERIFIED_KOTLIN_VERSION))
    assertEquals("a later patch of the verified line", false, ConsumerKotlinFloor.isNewerThanVerified("$major.$minor.99"))
    assertEquals("an older line", false, ConsumerKotlinFloor.isNewerThanVerified("$major.${minor - 1}.21"))
    assertEquals("the next line", true, ConsumerKotlinFloor.isNewerThanVerified("$major.${minor + 1}.0"))
    assertEquals("its pre-release", true, ConsumerKotlinFloor.isNewerThanVerified("$major.${minor + 1}.0-Beta1"))
    assertEquals("the next major", true, ConsumerKotlinFloor.isNewerThanVerified("${major + 1}.0.0"))
    assertNull(ConsumerKotlinFloor.isNewerThanVerified("banana"))
  }

  @Test
  fun newestVerified_isTheCatalogCeiling() {
    val catalog = java.io.File("../gradle/libs.versions.toml").readLines()
      .single { it.startsWith("kotlin-consumer-ceiling") }.substringAfter('"').substringBefore('"')
    assertEquals(catalog, ConsumerKotlinFloor.NEWEST_VERIFIED_KOTLIN_VERSION)
  }

  @Test
  fun warnIfNewerThanVerified_firesOncePerBuild_andNamesBothVersions() {
    val root = ProjectBuilder.builder().withName("root").build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    val ui = ProjectBuilder.builder().withName("ui").withParent(root).build()
    assertTrue(ConsumerKotlinFloor.warnIfNewerThanVerified(app, "9.0.0"))
    assertFalse(ConsumerKotlinFloor.warnIfNewerThanVerified(ui, "9.0.0"))
    val fresh = ProjectBuilder.builder().withName("app").withParent(ProjectBuilder.builder().withName("r").build()).build()
    assertFalse(
      "the verified Kotlin must not warn",
      ConsumerKotlinFloor.warnIfNewerThanVerified(fresh, ConsumerKotlinFloor.NEWEST_VERIFIED_KOTLIN_VERSION),
    )
    assertFalse("an absent version must not warn", ConsumerKotlinFloor.warnIfNewerThanVerified(fresh, null))
    val message = ConsumerKotlinFloor.newerThanVerifiedMessage("9.0.0")
    assertTrue(
      message,
      message.startsWith("hotswan:") && "9.0.0" in message &&
        ConsumerKotlinFloor.NEWEST_VERIFIED_KOTLIN_VERSION in message,
    )
  }
}
