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
package com.skydoves.compose.hotswan.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host-side parse coverage for the RELOAD_HEALTH_RESPONSE (`0x16`) hand-rolled JSON. */
class ReloadHealthClientTest {

  @Test fun `parses a clean (no-error) reload-health reply`() {
    val h = ReloadHealthClient.parse("""{"caughtCount":0,"firstClass":null,"recoverable":false}""")
    assertEquals(0, h?.caughtCount)
    assertNull(h?.firstClass)
    assertFalse(h!!.recoverable)
  }

  @Test fun `parses a degraded reply with a caught exception class`() {
    val h = ReloadHealthClient.parse(
      """{"caughtCount":2,"firstClass":"java.lang.ClassCastException","recoverable":false}""",
    )
    assertEquals(2, h?.caughtCount)
    assertEquals("java.lang.ClassCastException", h?.firstClass)
    assertFalse(h!!.recoverable)
  }

  @Test fun `parses recoverable=true`() {
    val h = ReloadHealthClient.parse("""{"caughtCount":1,"firstClass":"X","recoverable":true}""")
    assertTrue(h!!.recoverable)
  }

  @Test fun `returns null on a malformed reply (no caughtCount)`() {
    assertNull(ReloadHealthClient.parse("""{"oops":true}"""))
  }

  // reloadAttributable: a ctor/method signature change hot reload can't apply.
  @Test fun `parses reloadAttributable=true (signature-change reply)`() {
    val h = ReloadHealthClient.parse(
      """{"caughtCount":1,"firstClass":"java.lang.NoSuchMethodError","recoverable":false,"reloadAttributable":true}""",
    )
    assertEquals("java.lang.NoSuchMethodError", h?.firstClass)
    assertTrue(h!!.reloadAttributable)
  }

  @Test fun `parses reloadAttributable=false`() {
    val h = ReloadHealthClient.parse(
      """{"caughtCount":1,"firstClass":"java.lang.ClassCastException","recoverable":true,"reloadAttributable":false}""",
    )
    assertFalse(h!!.reloadAttributable)
  }

  // Backward-compat: an older device runtime that omits the field ⇒ defaults to false (never a
  // false "signature changed" signal from a runtime that predates the field).
  @Test fun `defaults reloadAttributable to false when the field is absent`() {
    val h = ReloadHealthClient.parse("""{"caughtCount":0,"firstClass":null,"recoverable":false}""")
    assertFalse(h!!.reloadAttributable)
  }
}
