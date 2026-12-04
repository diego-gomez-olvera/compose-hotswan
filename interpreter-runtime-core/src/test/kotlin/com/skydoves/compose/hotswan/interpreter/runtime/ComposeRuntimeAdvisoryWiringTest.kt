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

import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Pins the advisory to the reload path, in the module the runtime actually loads.
 *
 * An advisory that is fully unit-tested but lives in a module nothing on the runtime path depends on reaches nobody,
 * while every behavioural test stays green. So the call site needs its own assertion.
 *
 * Reading the compiled bytecode rather than the source keeps this honest: a commented-out call, a call behind a
 * `false` constant that the compiler folds away, or a moved-out helper would all be caught.
 */
class ComposeRuntimeAdvisoryWiringTest {

  @Test
  fun `the reload path invokes the advisory`() {
    assertTrue(
      "RecomposerInvalidator must call ComposeRuntimeAdvisory.noteComposer — without it the " +
        "advisory is unreachable no matter how well it is unit-tested",
      invokesNoteComposer(RecomposerInvalidator::class.java),
    )
  }

  /** Scans every method of [owner]'s compiled form for an invocation of `noteComposer`. */
  private fun invokesNoteComposer(owner: Class<*>): Boolean {
    val resource = "${owner.simpleName}.class"
    val bytes = owner.getResourceAsStream(resource)?.use { it.readBytes() }
      ?: error("could not read $resource off the test classpath")
    var found = false
    ClassReader(bytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(
          access: Int,
          name: String?,
          descriptor: String?,
          signature: String?,
          exceptions: Array<out String>?,
        ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
          override fun visitMethodInsn(
            opcode: Int,
            calledOwner: String?,
            calledName: String?,
            calledDescriptor: String?,
            isInterface: Boolean,
          ) {
            if (calledName == "noteComposer" &&
              calledOwner?.endsWith("ComposeRuntimeAdvisory") == true
            ) {
              found = true
            }
          }
        }
      },
      ClassReader.SKIP_FRAMES,
    )
    return found
  }
}
