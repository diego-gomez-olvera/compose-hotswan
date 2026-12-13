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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode

/**
 * Issue #71 as a build: the key wrap, Compose's lowering of it to a movable group, and JVM codegen.
 *
 * Compose types that group with the `key(...)` call's own type. A wrap typed as `key`'s bare `T` reached
 * the backend's array intrinsics without an array type, and both a read (`ArrayGet`) and a write
 * (`ArraySet`) failed with an `AssertionError` in `correctElementType`. `CallSiteKeyOffsetStabilityTest`
 * pins the IR invariant against stubs; this pins the build against the real Compose plugin.
 */
class RealComposeKeyWrapResultTypeTest {

  @get:Rule val tmp = TemporaryFolder()

  @Test fun `indexing a wrapped composable call's result compiles`() {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("key-wrap-result-type"),
      moduleName = "key-wrap-result-type",
      sources = mapOf(
        "Probe.kt" to """
          package probe

          import androidx.compose.runtime.Composable

          @Composable fun Child(text: String) { println(text) }
          @Composable fun labels(): Array<String> = arrayOf("first", "second")
          @Composable fun ints(): IntArray = intArrayOf(1, 2)

          @Composable fun Read(index: Int) { Child(labels()[index]) }
          @Composable fun ReadInt(index: Int) { Child(ints()[index].toString()) }
          @Composable fun Write(index: Int) { labels()[index] = "x" }
        """,
      ),
      jvmTargetOverride = "11",
    )
    val failures = r.messages.filter { it.startsWith("ERROR") || it.startsWith("EXCEPTION") }
    assertTrue("compile must succeed: $failures", r.exitOk)

    // The array-returning call must really be wrapped, or the build passes because the pass did nothing.
    // `Read` and `ReadInt` wrap the array call and `Child`; `Write` has only the array call.
    val bytes = requireNotNull(r.bytesOf("probe/ProbeKt")) { "probe/ProbeKt not emitted" }
    assertEquals(
      mapOf("Read" to 2, "ReadInt" to 2, "Write" to 1),
      listOf("Read", "ReadInt", "Write").associateWith { movableGroups(bytes, it) },
    )
  }

  private fun movableGroups(classBytes: ByteArray, method: String): Int {
    val node = ClassNode().also { ClassReader(classBytes).accept(it, 0) }
    return node.methods.single { it.name == method }.instructions
      .count { it is MethodInsnNode && it.name == "startMovableGroup" }
  }
}
