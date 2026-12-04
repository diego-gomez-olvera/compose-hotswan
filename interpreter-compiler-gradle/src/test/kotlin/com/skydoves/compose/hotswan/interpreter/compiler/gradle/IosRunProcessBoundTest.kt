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
 * `runProcess`'s deadline must actually bound the call.
 *
 * A blocking defect can only be disproved by a test that would hang without the bound, the standard
 * `DeviceBridge.readImageStreamBounded`'s own suite sets for the same bug on the Android side. Each test
 * here drives a real child process that behaves exactly like a wedged `xcrun simctl`, with no simulator
 * and no Xcode, and asserts on elapsed time. A body that reads stdout to EOF before waiting
 * (`readBytes()` … `readBytes()` … `waitFor`) runs every one of them until the child's own sleep ends.
 */
class IosRunProcessBoundTest {

  @Test fun `a child that never exits is killed at the deadline, not waited on`() {
    // The wedged-simctl shape: it writes something, then holds its stdout open forever. `readBytes()`
    // parks in `read` until EOF, and the child's sleep is the only thing that ever produces one, so a
    // read-to-EOF body could not honour the 2 s deadline.
    val started = System.currentTimeMillis()
    val result = runProcess(listOf("/bin/sh", "-c", "echo wedged; sleep 40"), timeoutSec = 2)
    val elapsed = System.currentTimeMillis() - started

    assertTrue("the deadline must be enforced; took ${elapsed}ms", elapsed < 15_000)
    assertEquals("a killed child is a failure, like any other", -1, result.exit)
    assertTrue(
      "…and it must SAY it was killed rather than look like an empty answer. Got: ${result.err}",
      result.err.contains("did not finish within 2s and was killed"),
    )
    assertTrue("output written before the kill is still collected. Got: ${result.out}", result.out.contains("wedged"))
  }

  @Test fun `stderr filling its pipe cannot deadlock the child`() {
    // The second half, which needs no wedge at all: draining stdout to EOF first means a child that fills
    // its stderr pipe buffer blocks in `write` and never closes stdout. `redirectErrorStream(false)` keeps
    // the pipes separate, so this is reachable. 512 KiB is comfortably past the 64 KiB pipe buffer.
    val started = System.currentTimeMillis()
    val result = runProcess(
      listOf("/bin/sh", "-c", "yes hotswan | head -c 524288 >&2; echo done"),
      timeoutSec = 30,
    )
    val elapsed = System.currentTimeMillis() - started

    assertEquals("the child must exit cleanly, not deadlock. err=${result.err.length} bytes", 0, result.exit)
    assertTrue("stdout must still arrive. Got: ${result.out}", result.out.contains("done"))
    assertTrue("and all of stderr, drained concurrently", result.err.length >= 500_000)
    assertTrue("with no deadline anywhere near being hit; took ${elapsed}ms", elapsed < 25_000)
  }

  @Test fun `an ordinary command is unchanged`() {
    val result = runProcess(listOf("/bin/sh", "-c", "printf out; printf err >&2; exit 3"), timeoutSec = 30)
    assertEquals(3, result.exit)
    assertEquals("out", result.out)
    assertEquals("err", result.err)
  }
}
