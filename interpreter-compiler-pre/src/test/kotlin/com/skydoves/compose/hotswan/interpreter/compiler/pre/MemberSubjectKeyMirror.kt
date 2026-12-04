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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

/**
 * The `:interpreter-compiler-pre` mirror of the member-`@Composable` subject key.
 *
 * The op-stream producer walks into classes, so a `@Composable` declared in a class, an `object`, a
 * `companion object` or a nested class is a manifest subject. An op-stream is installed by funKey, and the
 * two halves that must agree on that key are built by different compiler plugins on different classpaths
 * that take no dependency on one another:
 *  - the producer mints it as `OpStreamProducer.stableKey` and writes it to `op-stream-manifest.json`;
 *  - the adapter mints it as `FunKey.hotswanReloadableSubjectKey` and writes it to
 *    `op-stream-adapter-subjects.json`, next to the `HotSwanBlocks.blockFor` site that consults it.
 *
 * If the producer's string differs from the adapter's by one byte the install lands on nothing: the gate's
 * `covered ∧ adapterEligible` intersection empties, and the tool reports a reload the screen never
 * performs. A per-module fixture cannot catch that: each suite checks its own copy, both stay green, and
 * the two halves still disagree. So the fixture and the expected keys are one literal, asserted verbatim in
 * both modules:
 *  - here, against the producer's `reloadableDecls[].key` ([OpStreamManifestMemberSubjectTest]);
 *  - in `:interpreter-compiler`, against `op-stream-adapter-subjects.json`
 *    (`RealComposeMemberSubjectKeyParityTest`), whose `MemberSubjectKeyOracle` holds a byte-identical copy
 *    that `MemberSubjectKeyCrossBuildParityTest` compares against this file on disk.
 *
 * Same approach as [GenericErasureAdmissionMirror] (generic-erasure admission),
 * [MakeLambdaFingerprintMirror] (op-19 fingerprint) and [OmittedSlotIdMirror] (omitted slot id).
 *
 * A member's dispatch receiver is deliberately absent from the signature on both sides: a member's
 * `fqName` already carries its declaring class, so putting the receiver in would re-key every member
 * composable for no discriminating power. That is why `demo.Card.Content(kotlin.String)` and not
 * `demo.Card.Content(demo.Card,kotlin.String)` is the golden, and why a change to either side's
 * receiver-parameter filter is exactly the drift these two suites exist to catch.
 */
internal object MemberSubjectKeyMirror {

  // ─── SHARED GOLDEN ─────────────────────────────────────────────────────────────────────────
  // Byte-identical with the sibling build's copy; `MemberSubjectKeyCrossBuildParityTest` compares
  // the two regions verbatim, so neither half can be edited alone.
  /**
   * The shared golden fixture: one `@Composable` per member shape plus a top-level control.
   *
   * Every member is deliberately `final`, never reads `this`, and never calls `super`: those three shapes
   * are refused by the adapter for reasons of their own (`NO_COMPOSER_LOCAL`, `RECEIVER_CAPTURE`,
   * `RECEIVER_SUPER_CALL`), and a fixture that tripped one of them would make the parity assertion pass
   * for the wrong reason (both halves emitting nothing).
   */
  val FIXTURE: String = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Leaf(tag: String) { }

    // (A) a member of a top-level `object` — the `object X : Screen()` nav-route shape.
    object Panel {
      @Composable fun Content(tag: String) { Leaf(tag) }
    }

    // (B) a member of a top-level CLASS, (C) of its COMPANION, and (D) of a NESTED class.
    class Card {
      @Composable fun Content(tag: String) { Leaf(tag) }

      class Inner {
        @Composable fun Deep(tag: String) { Leaf(tag) }
      }

      companion object {
        @Composable fun Static(tag: String) { Leaf(tag) }
      }
    }
  """.trimIndent()

  /**
   * The shared golden subject keys the two halves must both mint for [FIXTURE], sorted.
   *
   * `demo.Leaf` is the top-level control: it pins that the member keys were not bought by moving the
   * formula for everything else.
   */
  val GOLDEN_MEMBER_KEYS: List<String> = listOf(
    "demo.Card.Companion.Static(kotlin.String)",
    "demo.Card.Content(kotlin.String)",
    "demo.Card.Inner.Deep(kotlin.String)",
    "demo.Panel.Content(kotlin.String)",
  )

  /** The top-level control key; the member-key formula must leave it unchanged. */
  const val GOLDEN_TOP_LEVEL_KEY: String = "demo.Leaf(kotlin.String)"

  /**
   * `GOLDEN_MEMBER_KEYS.map { it.hashCode() }`, pinned so a formula drift cannot hide behind an edited
   * string: these are the ints the manifest files each op-stream under and the runtime recomputes.
   */
  val GOLDEN_MEMBER_FUN_KEYS: List<Int> = listOf(
    -1_456_241_424,
    -1_048_103_475,
    37_696_060,
    -1_841_810_865,
  )
  // ─── END SHARED GOLDEN ───
}
