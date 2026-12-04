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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **`adb: error: device '' not found`, on a machine with one device and no `ANDROID_SERIAL` in any
 * shell.**
 *
 * A Gradle daemon launched by Android Studio can carry `ANDROID_SERIAL=""` in its real process environ,
 * while Gradle reconciles `System.getenv()` to the client's environment (so this code reads `null` and
 * [adbArgv] correctly omits `-s`), and `ProcessBuilder.start()` hands the child that real environ
 * whenever `environment()` was never called. Every `adb` the task spawned would then resolve the device
 * named `''` and exit 1: `adb forward` loudly, `run-as` port discovery silently.
 *
 * These pin the rule that closes it: **the child's `ANDROID_SERIAL` is exactly HotSwan's device
 * decision**, the name it chose or no name at all. See [alignAdbSerialEnv].
 */
class AdbSerialEnvAlignmentTest {

  @Test
  fun `a blank serial strips an inherited empty ANDROID_SERIAL`() {
    // The defect: adb inherits "" and resolves the device named '' instead of the only one.
    val env = mutableMapOf("ANDROID_SERIAL" to "", "PATH" to "/usr/bin")
    alignAdbSerialEnv(env, "")
    assertFalse("an empty serial must not survive into the child", env.containsKey("ANDROID_SERIAL"))
    assertEquals("unrelated variables are untouched", "/usr/bin", env["PATH"])
  }

  @Test
  fun `a blank serial strips an inherited real ANDROID_SERIAL too`() {
    // A serial this code cannot see (Gradle's getenv reconciliation hides it) is exactly the
    // divergence the IDE's own ANDROID_SERIAL export exists to prevent: the task derives its ports
    // from `serial = ""` while adb would talk to a different device.
    val env = mutableMapOf("ANDROID_SERIAL" to "STALE9999")
    alignAdbSerialEnv(env, "")
    assertFalse(env.containsKey("ANDROID_SERIAL"))
  }

  @Test
  fun `a blank serial on an already-clean environment is a no-op`() {
    val env = mutableMapOf("PATH" to "/usr/bin")
    alignAdbSerialEnv(env, "   ")
    assertEquals(mapOf("PATH" to "/usr/bin"), env)
  }

  @Test
  fun `a named serial is handed to the child, matching the argv`() {
    val env = mutableMapOf<String, String>()
    alignAdbSerialEnv(env, "PHONE000001")
    assertEquals("PHONE000001", env["ANDROID_SERIAL"])
    // …and the argv names the same device, so env and argv can never disagree.
    assertEquals(
      listOf("adb", "-s", "PHONE000001", "forward", "tcp:8640", "tcp:8601"),
      adbForwardArgv("PHONE000001", 8640, 8601),
    )
  }

  @Test
  fun `a named serial overrides whatever was inherited`() {
    val env = mutableMapOf("ANDROID_SERIAL" to "STALE9999")
    alignAdbSerialEnv(env, "PHONE000001")
    assertEquals("PHONE000001", env["ANDROID_SERIAL"])
  }

  @Test
  fun `the shared builder materialises an explicit env instead of leaking the real environ`() {
    // The load-bearing half is that `environment()` is called at all: that is what makes the JVM
    // pass an explicit `envp` rather than `null`, i.e. what stops the daemon's stale real environ
    // from reaching adb behind this code's back. A blank serial must leave no ANDROID_SERIAL.
    val blank = adbProcessBuilder("", adbForwardArgv("", 8640, 8601))
    assertFalse(blank.environment().containsKey("ANDROID_SERIAL"))
    assertTrue("stderr must still be folded in", blank.redirectErrorStream())
    assertEquals(
      listOf("forward", "tcp:8640", "tcp:8601"),
      blank.command().drop(1),
    )

    val named = adbProcessBuilder("PHONE000001", adbForwardArgv("PHONE000001", 8640, 8601))
    assertEquals("PHONE000001", named.environment()["ANDROID_SERIAL"])
    assertEquals(
      listOf("-s", "PHONE000001", "forward", "tcp:8640", "tcp:8601"),
      named.command().drop(1),
    )
  }

  @Test
  fun `discovery spawns through the same builder, so run-as cannot be misrouted either`() {
    val pb = adbProcessBuilder("", devicePortDiscoveryCommand("com.example.app", ""))
    assertFalse(pb.environment().containsKey("ANDROID_SERIAL"))
    assertEquals(
      listOf("shell", "run-as", "com.example.app", "cat", "files/$HOTSWAN_PORT_FILE_NAME"),
      pb.command().drop(1),
    )
  }
}
