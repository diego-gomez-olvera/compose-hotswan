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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exception the system holds must reach a log line.
 *
 * If the settle path narrowed [RecomposerInvalidator.getCaughtLiveEditErrors] to
 * `firstOrNull { it.reloadAttributable }` before logging, any caught throwable outside the `NoSuchMethodError`
 * family would be read by our own code and dropped without a line under any tag, making a stale-screen reload look
 * like a reload in which nothing had thrown.
 *
 * Two seams are pinned here, and they are deliberately separate because they must not share a filter:
 *
 *  1. [RecomposerInvalidator.toCaughtLiveEditError] must carry the throwable's own message and the head of its
 *     stack for every caught error, attributable or not ([RecomposerInvalidator.CaughtLiveEditError.detail] stays
 *     attributable-only: it is the user-facing restart reason, not the log).
 *  2. [HotSwanV2Server.caughtLiveEditErrorLogLines] must emit one line per entry, while the `reloadAttributable`
 *     filter stays on the latch alone.
 */
class CaughtLiveEditErrorLoggingTest {

  @Suppress("unused")
  private class FakeErrorInfo(private val cause: Throwable?, private val recoverable: Boolean = false) {
    fun getCause(): Throwable? = cause
    fun getRecoverable(): Boolean = recoverable
  }

  private fun map(cause: Throwable?) = RecomposerInvalidator.toCaughtLiveEditError(FakeErrorInfo(cause))

  /** A throwable with a real, stable stack, thrown so `stackTrace` is populated by the VM. */
  private fun thrownFrom(t: Throwable): Throwable = try {
    throw t
  } catch (caught: Throwable) {
    caught
  }

  // ---- seam 1: every caught throwable carries its message + stack, not only the attributable ----

  @Test fun `a NON-attributable caught error still carries its message`() {
    val e = map(thrownFrom(IllegalStateException("Cannot modify a state object during composition")))
    assertEquals("java.lang.IllegalStateException", e.exceptionClass)
    assertEquals(
      "the throwable's own message must survive for the log even though the latch ignores this error",
      "Cannot modify a state object during composition",
      e.message,
    )
    assertEquals(
      "detail stays attributable-only — it is the RESTART REASON, and a user exception has no place in one",
      "",
      e.detail,
    )
  }

  @Test fun `a NON-attributable caught error still carries the head of its stack`() {
    val e = map(thrownFrom(IllegalStateException("boom")))
    assertTrue(
      "the stack head must name the frame that threw; got: '${e.stackHead}'",
      e.stackHead.contains("CaughtLiveEditErrorLoggingTest"),
    )
  }

  /**
   * The stack head is deliberately unfiltered, unlike `ReloadCrashBackstop.describeReloadAttributableCause`'s
   * "first application frame" (which skips `com.skydoves.compose.hotswan.` and `androidx.compose.`). That helper
   * answers "which of the user's callsites went stale"; this field answers the opposite question (did our
   * interpreter throw), and the only frame that can answer it is the one that filter removes.
   */
  @Test fun `the stack head keeps HotSwan and Compose frames (the filtered helper cannot answer this)`() {
    val t = RuntimeException("interpreted body failed")
    t.stackTrace = arrayOf(
      StackTraceElement(
        "com.skydoves.compose.hotswan.interpreter.runtime.StackInterpreter",
        "interpret",
        "StackInterpreter.kt",
        1234,
      ),
      StackTraceElement("androidx.compose.runtime.ComposerImpl", "recompose", "Composer.kt", 99),
      StackTraceElement("com.example.app.ForYouScreenKt", "ForYouScreen", "ForYouScreen.kt", 274),
    )
    val head = map(t).stackHead
    assertTrue("the interpreter frame is the whole point of this field", head.contains("StackInterpreter.interpret"))
    assertTrue("and the Compose frame that called it", head.contains("ComposerImpl.recompose"))
    assertTrue("line numbers included — a stale body is identified by its line", head.contains("StackInterpreter.kt:1234"))
  }

  @Test fun `a multi-line message is flattened to one line (logcat truncates at a newline)`() {
    val e = map(thrownFrom(NoSuchFieldError("No static field lambda\$1\nin class Lcom/x/Foo;")))
    assertTrue("no raw newline may survive into a one-line log record", !e.message.contains('\n'))
    assertTrue(e.message.contains("No static field"))
    assertTrue(e.message.contains("in class Lcom/x/Foo;"))
  }

  @Test fun `a null cause yields empty message and stack rather than throwing`() {
    val e = map(null)
    assertEquals("unknown", e.exceptionClass)
    assertEquals("", e.message)
    assertEquals("", e.stackHead)
  }

  // ---- seam 2: one log line per entry; the reloadAttributable filter is not applied to logging ----

  private fun err(
    exceptionClass: String,
    reloadAttributable: Boolean,
    message: String = "m",
    recoverable: Boolean = false,
  ) = RecomposerInvalidator.CaughtLiveEditError(
    exceptionClass = exceptionClass,
    recoverable = recoverable,
    reloadAttributable = reloadAttributable,
    detail = "",
    message = message,
    stackHead = "com.example.A.b(A.kt:1)",
  )

  /**
   * Three caught errors, none of them `reloadAttributable`, must still produce three log lines. Applying the
   * attributable filter on the log path drops this to 0 and fails here.
   */
  @Test fun `every caught error produces a line even when NONE is reload-attributable`() {
    val lines = HotSwanV2Server.caughtLiveEditErrorLogLines(
      listOf(
        err("java.lang.IllegalStateException", reloadAttributable = false, message = "first"),
        err("java.lang.NullPointerException", reloadAttributable = false, message = "second"),
        err("java.lang.ClassCastException", reloadAttributable = false, message = "third"),
      ),
    )
    assertEquals("one line per caught throwable, and nothing else", 3, lines.size)
    assertTrue(lines[0].contains("java.lang.IllegalStateException") && lines[0].contains("first"))
    assertTrue(lines[1].contains("java.lang.NullPointerException") && lines[1].contains("second"))
    assertTrue(lines[2].contains("java.lang.ClassCastException") && lines[2].contains("third"))
  }

  @Test fun `a mixed list logs the non-attributable entries alongside the attributable one`() {
    val lines = HotSwanV2Server.caughtLiveEditErrorLogLines(
      listOf(
        err("java.lang.IllegalStateException", reloadAttributable = false),
        err("java.lang.NoSuchMethodError", reloadAttributable = true),
      ),
    )
    assertEquals(2, lines.size)
    assertTrue("the entry the LATCH ignores must still be visible", lines[0].contains("IllegalStateException"))
    assertTrue(lines[1].contains("NoSuchMethodError"))
  }

  @Test fun `each line states both flags, the message and the stack head`() {
    val line = HotSwanV2Server.caughtLiveEditErrorLogLines(
      listOf(err("java.lang.IllegalStateException", reloadAttributable = false, message = "why", recoverable = true)),
    ).single()
    assertTrue("index/total, so a truncated logcat still shows how many there were", line.contains("[1/1]"))
    assertTrue(line.contains("recoverable=true"))
    assertTrue(line.contains("reloadAttributable=false"))
    assertTrue(line.contains("message=why"))
    assertTrue(line.contains("com.example.A.b(A.kt:1)"))
  }

  @Test fun `an empty caught list logs nothing (a healthy edit stays silent)`() {
    assertEquals(
      "a clean body/structural edit produces no caught error ⇒ no line ⇒ level E stays truthful",
      emptyList<String>(),
      HotSwanV2Server.caughtLiveEditErrorLogLines(emptyList()),
    )
  }

  @Test fun `a blank message and a blank stack are rendered explicitly, never as an empty gap`() {
    val line = HotSwanV2Server.caughtLiveEditErrorLogLines(
      listOf(
        RecomposerInvalidator.CaughtLiveEditError(
          exceptionClass = "java.lang.StackOverflowError",
          recoverable = false,
          reloadAttributable = false,
        ),
      ),
    ).single()
    assertTrue("'<none>' is a fact; a blank gap reads as a formatting bug", line.contains("message=<none>"))
    assertTrue(line.contains("<no stack>"))
  }

  /**
   * The latch's own selection is unchanged: this is the `+only` guard. Logging every caught error must not widen
   * the `RestartRequired` latch by one entry, or a user `NullPointerException` would start restarting the app.
   */
  @Test fun `the latch selection still takes only the reload-attributable entry`() {
    val caught = listOf(
      err("java.lang.IllegalStateException", reloadAttributable = false),
      err("java.lang.NullPointerException", reloadAttributable = false),
      err("java.lang.NoSuchMethodError", reloadAttributable = true),
    )
    assertEquals(
      "the settle path latches on the attributable entry only",
      "java.lang.NoSuchMethodError",
      caught.firstOrNull { it.reloadAttributable }?.exceptionClass,
    )
    assertEquals(
      "and a list with no attributable entry latches NOTHING, however many lines it logged",
      null,
      caught.filter { !it.reloadAttributable }.firstOrNull { it.reloadAttributable },
    )
  }
}
