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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Pins the [HotLog] logging seam that concentrates the runtime's single `android.util.Log` dependency behind a
 * settable [HotLog.Sink]. This lets the portable core log platform-neutrally (`HotLog.i(TAG, msg)`) while
 * Android routes to `android.util.Log` and the desktop `jvmMain` shell routes elsewhere.
 */
class HotLogTest {

  private val original = HotLog.sink

  @After fun tearDown() {
    HotLog.sink = original
  }

  private class Recorder : HotLog.Sink {
    data class Line(val level: Char, val tag: String, val msg: String, val t: Throwable?)
    val lines = mutableListOf<Line>()
    override fun log(level: Char, tag: String, msg: String, t: Throwable?) {
      lines += Line(level, tag, msg, t)
    }
  }

  @Test fun `i, w, e route level, tag, and message to the installed sink`() {
    val rec = Recorder()
    HotLog.sink = rec

    HotLog.i("T", "info-msg")
    HotLog.w("T", "warn-msg")
    HotLog.e("T", "err-msg")

    assertEquals(3, rec.lines.size)
    assertEquals(Recorder.Line('I', "T", "info-msg", null), rec.lines[0])
    assertEquals(Recorder.Line('W', "T", "warn-msg", null), rec.lines[1])
    assertEquals(Recorder.Line('E', "T", "err-msg", null), rec.lines[2])
  }

  @Test fun `w and e forward the optional throwable, i never carries one`() {
    val rec = Recorder()
    HotLog.sink = rec
    val boom = IllegalStateException("boom")

    HotLog.i("T", "no-throwable")
    HotLog.w("T", "warn", boom)
    HotLog.e("T", "err", boom)

    assertNull("i() must never carry a throwable", rec.lines[0].t)
    assertSame("w() forwards the throwable verbatim", boom, rec.lines[1].t)
    assertSame("e() forwards the throwable verbatim", boom, rec.lines[2].t)
  }

  @Test fun `a swapped sink fully replaces the previous one (no fan-out)`() {
    val a = Recorder()
    val b = Recorder()
    HotLog.sink = a
    HotLog.i("T", "to-a")
    HotLog.sink = b
    HotLog.i("T", "to-b")

    assertEquals(1, a.lines.size)
    assertEquals("to-a", a.lines[0].msg)
    assertEquals(1, b.lines.size)
    assertEquals("to-b", b.lines[0].msg)
  }
}
