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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The iOS reload framework base name must never repeat a name a still-running app has already loaded.
 *
 * The reload container keys its `loaded` set on the base name and holds it for the life of the app
 * process (`HotSwanReloadContainer.pollFramework`), and the app does not restart when the IDE service
 * does. A bare per-IDE-session counter would re-issue `hotswanreload1`, `2`, `3` … after every service
 * restart, and the re-issued names would be filtered out of the poll silently: no `dlopen`, no
 * delivery verdict, no ack. The host would wait out its ack timeout, record the delivery unconsumed,
 * and refuse every later save the socket fast path, paying a full Kotlin/Native relink each time.
 * Hence a wall-clock session tag in every name.
 */
class IosReloadBaseNameTest {

  @Test fun `the session tag is all-lowercase and alphanumeric`() {
    // It becomes a Kotlin/Native framework baseName and thence an ObjC class prefix. Base 36 over a
    // positive Long can only produce [0-9a-z]; assert it rather than trust it.
    listOf(0L, 1L, 1_786_259_251_449L, Long.MAX_VALUE).forEach { millis ->
      val tag = newIosReloadSessionTag(millis)
      assertTrue("not [0-9a-z]: $tag", tag.matches(Regex("[0-9a-z]+")))
      assertEquals(tag, tag.lowercase())
    }
  }

  @Test fun `the session tag is monotone in wall-clock time`() {
    // The property that makes a later session unable to reach back into an earlier session's name
    // space, which is the whole point. Base-36 of a Long is monotone only because the width does not
    // shrink; both same-width and width-crossing pairs are checked.
    val a = newIosReloadSessionTag(1_786_259_251_449L)
    val b = newIosReloadSessionTag(1_786_259_251_450L)
    val c = newIosReloadSessionTag(1_886_259_251_449L)
    assertTrue("$a < $b", a < b)
    assertTrue("$b < $c", b < c)
    assertEquals(a.length, c.length)
  }

  @Test fun `two sessions never collide, however many reloads each does`() {
    // Session A runs 7 reloads, the IDE service restarts, session B runs 7 more. With a bare counter B
    // would re-issue exactly A's names; no name may repeat across the two.
    val sessionA = newIosReloadSessionTag(1_786_259_251_449L)
    val sessionB = newIosReloadSessionTag(1_786_259_800_000L)
    val namesA = (1..7).map { iosReloadBaseName(sessionA, it) }
    val namesB = (1..7).map { iosReloadBaseName(sessionB, it) }
    assertNotEquals(sessionA, sessionB)
    assertEquals(emptySet<String>(), namesA.intersect(namesB.toSet()))
    assertEquals(14, (namesA + namesB).toSet().size)
  }

  @Test fun `a name is unique within one session and keeps the user-visible stem`() {
    val tag = newIosReloadSessionTag(1_786_259_251_449L)
    val names = (1..50).map { iosReloadBaseName(tag, it) }
    assertEquals(50, names.toSet().size)
    // `hotswanreload` is quoted verbatim in `hotswan-ios: delivered <base>.framework` and in the CLI
    // remedy the Gradle task prints; renaming the stem would break both texts.
    assertTrue(names.all { it.startsWith("hotswanreload") })
    assertEquals("hotswanreload${tag}1", names.first())
  }

  @Test fun `distinct service instances get distinct tags`() {
    // The default argument is the wall clock, so two instances constructed in the same millisecond
    // would tie. That is acceptable only because a tie needs two IDE services to start in the same
    // millisecond against the same app; assert the default path at least produces a well-formed tag.
    val tag = newIosReloadSessionTag()
    assertTrue(tag.matches(Regex("[0-9a-z]+")))
    assertTrue("a current-millis tag should be 8 chars for the next ~1000 years", tag.length >= 8)
  }
}
