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
package com.skydoves.compose.hotswan.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A screenshot read must be bounded by its deadline, not by the child process exiting.
 *
 * A naive capture does:
 *
 * ```
 * val process = ProcessBuilder(cmd).start()
 * val bytes = process.inputStream.readBytes()           // blocks until EOF, forever
 * val completed = process.waitFor(10, TimeUnit.SECONDS) // unreachable while the read blocks
 * ```
 *
 * `readBytes()` returns only at end-of-stream, and a child reaches end-of-stream only by exiting or
 * closing stdout, so the 10 s bounds nothing. A wedged `adb`/`screencap` would park the calling thread
 * indefinitely, and on the reload path that thread is the reload coroutine holding the gate latched
 * `RELOADING`: hot reload would stop for the session, with no error and no recovery.
 *
 * These drive a real child process with no adb and no device. In the first test the child emits a
 * PNG header and then never exits, and the assertion is on elapsed time, so it fails rather than
 * hangs if the bound is ever removed.
 *
 * The second half pins `sampledByMs`, the instant that lets a "before" screenshot be proven to predate
 * a reload (see `SnapshotPairingTest`).
 */
class ScreencapReadBoundTest {

  @get:Rule val tmp = TemporaryFolder()

  private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

  @Before fun posixOnly() {
    // The children below are `/bin/sh` and `cat`; the production path is `adb`, which is identical on
    // every host. Skipping here loses no coverage on the platforms the plugin is tested on.
    assumeFalse(System.getProperty("os.name").orEmpty().lowercase().contains("win"))
  }

  private fun payload(name: String, prefix: ByteArray = ByteArray(0), image: Boolean = true): File {
    val f = tmp.newFile(name)
    val body = if (image) pngSignature + ByteArray(512) else ByteArray(512) { 'A'.code.toByte() }
    f.writeBytes(prefix + body)
    return f
  }

  // ── the bound ─────────────────────────────────────────────────────────────────────────────────

  @Test fun `THE HANG — a child that emits an image header and never exits is cut off at the deadline`() {
    val file = payload("wedged.png")
    // `cat` then `sleep`: stdout stays open while the shell sleeps, which is exactly the shape of a
    // `screencap` that produced some bytes and then wedged. An unbounded `readBytes()` would sit here
    // for the full 30 s (and in production, forever).
    val builder = ProcessBuilder("/bin/sh", "-c", "cat '${file.absolutePath}'; sleep 30")
    val startedAt = System.currentTimeMillis()
    val result = readImageStreamBounded(builder, timeoutMs = 1_500L)
    val elapsed = System.currentTimeMillis() - startedAt

    assertNull("a capture that could not complete must yield NOTHING, never a truncated image", result)
    assertTrue(
      "the read was not bounded: it took ${elapsed}ms for a 1500ms deadline (an unbounded read takes ~30000ms here)",
      elapsed < 10_000L,
    )
  }

  @Test fun `a child that never writes anything is also bounded`() {
    val builder = ProcessBuilder("/bin/sh", "-c", "sleep 30")
    val startedAt = System.currentTimeMillis()
    val result = readImageStreamBounded(builder, timeoutMs = 1_000L)
    assertNull(result)
    assertTrue(System.currentTimeMillis() - startedAt < 10_000L)
  }

  @Test fun `a command that does not exist fails fast instead of throwing out`() {
    val result = readImageStreamBounded(
      ProcessBuilder("hotswan-no-such-binary-${System.nanoTime()}"),
      timeoutMs = 1_000L,
    )
    assertNull(result)
  }

  // ── the happy path still works, byte for byte ─────────────────────────────────────────────────

  @Test fun `a clean capture returns the image and an instant inside the call`() {
    val file = payload("clean.png")
    val before = System.currentTimeMillis()
    val result = readImageStreamBounded(ProcessBuilder("cat", file.absolutePath), timeoutMs = 10_000L)
    val after = System.currentTimeMillis()

    assertNotNull(result)
    assertEquals(520, result!!.bytes.size)
    assertTrue(result.bytes.take(8).toByteArray().contentEquals(pngSignature))
    assertTrue(
      "sampledByMs=${result.sampledByMs} must fall inside [$before, $after]",
      result.sampledByMs in before..after,
    )
  }

  @Test fun `an adb warning before the image is stripped, and does NOT start the clock`() {
    // Multi-display emulators print a warning to stdout ahead of the PNG. The sample instant must be
    // the moment the image began arriving: timestamping the first byte of the warning would bound
    // nothing (the framebuffer had not been read yet) and could license a "before" taken after the
    // change. So the child pauses between the two, and the recorded instant must fall after the pause.
    val file = payload("prefixed-image.png")
    val builder = ProcessBuilder(
      "/bin/sh", "-c", "printf 'WARNING: multiple displays\\n'; sleep 0.6; cat '${file.absolutePath}'",
    )
    val before = System.currentTimeMillis()
    val result = readImageStreamBounded(builder, timeoutMs = 10_000L)

    assertNotNull(result)
    assertEquals(520, result!!.bytes.size)
    assertTrue("the warning must be stripped", result.bytes.take(8).toByteArray().contentEquals(pngSignature))
    assertTrue(
      "sampledByMs=${result.sampledByMs} is only ${result.sampledByMs - before}ms in — the clock " +
        "started on the warning, not on the image",
      result.sampledByMs - before >= 400L,
    )
  }

  @Test fun `a stream with no image signature reports an UNMEASURED instant, never a guess`() {
    val file = payload("garbage.bin", image = false)
    val result = readImageStreamBounded(ProcessBuilder("cat", file.absolutePath), timeoutMs = 10_000L)
    assertNotNull(result)
    // -1 is the protocol-wide "not measured"; `beforeShotDisposition` refuses to pair on it.
    assertEquals(-1L, result!!.sampledByMs)
  }

  @Test fun `too few bytes is a failure, not a tiny screenshot`() {
    val f = tmp.newFile("tiny.png")
    f.writeBytes(pngSignature)
    assertNull(readImageStreamBounded(ProcessBuilder("cat", f.absolutePath), timeoutMs = 10_000L))
  }

  @Test fun `a non-zero exit yields nothing even when bytes arrived`() {
    val file = payload("failing.png")
    val builder = ProcessBuilder("/bin/sh", "-c", "cat '${file.absolutePath}'; exit 3")
    assertNull(readImageStreamBounded(builder, timeoutMs = 10_000L))
  }

  // ── the signature scan itself ─────────────────────────────────────────────────────────────────

  @Test fun `imageSignatureIndex finds PNG at zero, after a prefix, and JPEG, and answers -1 otherwise`() {
    val png = pngSignature + ByteArray(4)
    assertEquals(0, imageSignatureIndex(png, png.size))

    val prefixed = "warn\n".toByteArray() + pngSignature
    assertEquals(5, imageSignatureIndex(prefixed, prefixed.size))

    val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00)
    assertEquals(0, imageSignatureIndex(jpeg, jpeg.size))

    val none = ByteArray(64) { 'z'.code.toByte() }
    assertEquals(-1, imageSignatureIndex(none, none.size))
  }

  @Test fun `imageSignatureIndex respects len — it never reads past what has arrived`() {
    // The scan runs incrementally over a partly-filled buffer, so honouring `len` is what stops it
    // matching stale bytes from a previous chunk and stamping the clock early.
    val buf = ByteArray(64)
    pngSignature.copyInto(buf, 16)
    assertEquals(-1, imageSignatureIndex(buf, 16))
    assertEquals(-1, imageSignatureIndex(buf, 20))
    assertEquals(16, imageSignatureIndex(buf, 24))
  }
}
