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

/**
 * The `:interpreter-compiler` oracle for the member-`@Composable` subject key.
 *
 * The adapter half of the literal `MemberSubjectKeyMirror` holds in `:interpreter-compiler-pre`. An
 * op-stream is installed by funKey: the producer mints the key as `OpStreamProducer.stableKey` and files
 * the stream under it in `op-stream-manifest.json`, while this module mints it as
 * [hotswanReloadableSubjectKey] and publishes it in `op-stream-adapter-subjects.json` next to the
 * `HotSwanBlocks.blockFor` site that consults it. The two are separate compiler plugins on separate
 * classpaths with no dependency between them, and `interpreter-compiler`'s test source set cannot even see
 * `:interpreter-compiler-pre`, so nothing but a shared literal can hold them together.
 *
 * One byte of divergence gives a false "covered": the `covered ∧ adapterEligible` intersection empties (or,
 * worse, matches the wrong body), the push reports a reload, and the screen keeps the old code.
 *
 * The golden region below is byte-identical to the one in
 * `interpreter-compiler-pre/src/test/kotlin/.../MemberSubjectKeyMirror.kt`, and
 * [MemberSubjectKeyCrossBuildParityTest] compares the two files on disk so neither can be edited alone.
 * Each module then asserts its own production behaviour against its own copy
 * ([RealComposeMemberSubjectKeyParityTest] here, `OpStreamManifestMemberSubjectTest` there), which makes a
 * one-sided formula drift fail on exactly the side that drifted.
 *
 * Same pattern as [GenericErasureAdmissionOracle], [MakeLambdaFingerprintOracle] and
 * [OmittedSlotIdOracle].
 */
internal object MemberSubjectKeyOracle {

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
