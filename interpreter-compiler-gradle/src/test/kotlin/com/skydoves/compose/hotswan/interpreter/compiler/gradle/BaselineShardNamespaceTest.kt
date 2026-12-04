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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **A baseline-shard row the splitter does not recognise must never become a fingerprint.**
 *
 * As `splitBaselineShard`'s KDoc states, a row left in the fingerprint map is a key the manifest cannot
 * contain, i.e. a permanent `removed` that disables the fast path outright. If the splitter's `else`
 * sent every unrecognised key to the fingerprint half, a new namespace such as `@promo:` would turn
 * every one of its rows into a phantom removal on any host that predates it. This pins both halves:
 * the new namespace is returned, and an unknown one is dropped rather than misfiled.
 */
class BaselineShardNamespaceTest {

  @Test fun `a promotion row is returned as its own half, not as a fingerprint`() {
    val (fps, sigs, promo) = splitBaselineShard(
      linkedMapOf(
        "demo.Decl()" to "fp1",
        BASELINE_SIGNATURE_KEY_PREFIX + "demo.Decl()" to "sig1",
        BASELINE_PROMOTION_KEY_PREFIX + "demo.Helper" to "1",
      ),
    )
    assertEquals(mapOf("demo.Decl()" to "fp1"), fps)
    assertEquals(mapOf("demo.Decl()" to "sig1"), sigs)
    assertEquals(mapOf("demo.Helper" to "1"), promo)
  }

  /**
   * **A promoted name reaches the shard as a `@promo:` row**, so the router has a stored promotion set
   * to diff the current one against. Pure on purpose: the promote site reads the sidecar and hands the
   * names in, so the row-building rule is testable without touching a file or a device.
   */
  /**
   * **"Unknown" and "empty" are different, and only one of them may refuse.** A host or a shard that
   * predates the field must fall back to the plain behaviour, never to a refusal. A `null` on either side
   * means the set is unknown; treating that as "everything was lost" would refuse every delta on the
   * first build after an upgrade.
   */
  /**
   * **Only `EARLY_RETURN_GROUP_EXIT` callers come back.** Shape edits above a `NON_UNIT_RETURN` callee
   * and above an `ARITY_UNSUPPORTED` callee both land, so a reader that returned every exclusion's
   * callers would make the refusal catch those cells, a coverage loss rather than a fix. So the reason
   * filter lives in the reader, with a test.
   */
  @Test fun `only EARLY_RETURN_GROUP_EXIT callers are returned`() {
    val json = """
      {
        "schemaVersion": 2,
        "excluded": [
          {
            "key": null, "fqName": "demo.EarlyReturn", "reason": "EARLY_RETURN_GROUP_EXIT",
            "detail": "d", "sourceFile": null, "callers": ["demo.ScreenA", "demo.ScreenB"]
          },
          {
            "key": null, "fqName": "demo.ThemeGetter", "reason": "NON_UNIT_RETURN",
            "detail": "d", "sourceFile": null, "callers": ["demo.Everything"]
          },
          {
            "key": null, "fqName": "demo.BigArity", "reason": "ARITY_UNSUPPORTED",
            "detail": "d", "sourceFile": null, "callers": ["demo.SessionCard"]
          }
        ]
      }
    """.trimIndent()
    assertEquals(
      "a NON_UNIT_RETURN or ARITY_UNSUPPORTED caller must NOT be returned — both land correctly",
      setOf("demo.ScreenA", "demo.ScreenB"),
      parseEarlyReturnCallers(json),
    )
    assertTrue(
      "a sidecar with no callers field at all (schema 1) yields nothing, not everything",
      parseEarlyReturnCallers("""{"schemaVersion":1,"excluded":[]}""").isEmpty(),
    )
  }

  @Test fun `an unknown promotion set loses nothing, and additions are not losses`() {
    assertEquals(
      "names present at baseline and gone now are the loss",
      setOf("gone"),
      promotionLostSince(baseline = setOf("kept", "gone"), current = setOf("kept")),
    )
    assertTrue(
      "an added name is not a loss",
      promotionLostSince(baseline = setOf("kept"), current = setOf("kept", "new")).isEmpty(),
    )
    assertTrue(
      "a null BASELINE is unknown, not a total loss — refusing here would break the first build " +
        "after an upgrade on every project",
      promotionLostSince(baseline = null, current = setOf("kept")).isEmpty(),
    )
    assertTrue(
      "a null CURRENT is unknown too",
      promotionLostSince(baseline = setOf("kept"), current = null).isEmpty(),
    )
  }

  @Test fun `promoted names become promo rows in the shard`() {
    val rows = baselineShardRows(
      decls = emptyList(),
      promoted = listOf("demo.Helper", "demo.Other"),
    )
    assertEquals(
      "the promotion half must be namespaced, so splitBaselineShard can return it and an older host " +
        "drops it instead of reading it as a declaration",
      mapOf(
        BASELINE_PROMOTION_KEY_PREFIX + "demo.Helper" to "1",
        BASELINE_PROMOTION_KEY_PREFIX + "demo.Other" to "1",
      ),
      rows,
    )
    // …and it round-trips through the splitter this class already pins.
    val (fps, _, promo) = splitBaselineShard(rows)
    assertTrue("no promotion row may leak into the fingerprint half — was $fps", fps.isEmpty())
    assertEquals(setOf("demo.Helper", "demo.Other"), promo.keys)
  }

  @Test fun `an unknown namespace is dropped, never misfiled as a fingerprint`() {
    val (fps, sigs, promo) = splitBaselineShard(
      linkedMapOf(
        "demo.Decl()" to "fp1",
        "@somethingNobodyHasWrittenYet:demo.X" to "v",
      ),
    )
    assertTrue(
      "an unrecognised namespace row reached the fingerprint map, which makes it a permanent `removed` " +
        "and disables the fast path outright — was $fps",
      fps.keys == setOf("demo.Decl()"),
    )
    assertTrue(sigs.isEmpty())
    assertTrue(promo.isEmpty())
  }
}
