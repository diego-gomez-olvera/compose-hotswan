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

import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes

/**
 * A class the app already holds byte for byte is not a refusal.
 *
 * The app cannot swap a class the install-time DEX already defines unless it can shadow it, and an enum
 * cannot be shadowed, so an edited enum is refused and the pusher keeps it out of its delivered record. The
 * pusher then re-sends it on every reload, and once those bytes match the APK's own again, answering each
 * byte-identical copy as a refusal would report `partial ... rebuild + reinstall to apply` for edits that all
 * applied.
 *
 * A byte-identical ride-along comes back as [ClassTable.ComposableKeyDelta.heldAlready], which the server keeps
 * out of `refusedClasses`, so the pusher records it as delivered and stops sending it.
 *
 * A copy whose only difference is line numbers is held too: with the install's code digest ([ClassCodeDigest],
 * debug information left out) the app can tell that only debug information differs. A change to the enum's code
 * is still refused.
 */
class HeldRideAlongNotRefusedTest {

  private companion object {
    const val ENUM = "com/example/app/TopTab"
  }

  /**
   * An enum like a tab enum in a real app; [line] is the line number its constructor carries, and [edited] adds
   * an instruction to it.
   */
  private fun enumBytes(line: Int, edited: Boolean = false): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_ENUM, ENUM, null, "java/lang/Enum", null)
    cw.visitSource("App.kt", null)
    cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "(Ljava/lang/String;I)V", null, null).apply {
      visitCode()
      val start = Label()
      visitLabel(start)
      visitLineNumber(line, start)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitVarInsn(Opcodes.ALOAD, 1)
      visitVarInsn(Opcodes.ILOAD, 2)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Enum", "<init>", "(Ljava/lang/String;I)V", false)
      if (edited) {
        visitLdcInsn("edited")
        visitInsn(Opcodes.POP)
      }
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * The app has no baseline bytes for the enum (a user class), only the install-time digest, and with
   * [codeDigests] the install-time code digest as well (an APK built by a plugin that writes it).
   */
  private fun table(installed: ByteArray, codeDigests: Boolean = true) = ClassTable().apply {
    setArtClassProbe { it == ENUM }
    setInstallDigestProbe { if (it == ENUM) ClassTable.sha256Hex(installed) else null }
    if (codeDigests) setInstalledCodeDigestProbe { if (it == ENUM) ClassCodeDigest.of(installed) else null }
  }

  @Test fun `the APK's own bytes come back as held, not refused`() {
    val installed = enumBytes(line = 152)
    val delta = table(installed).swapAndCollectComposableKeyDelta(installed)
    assertFalse("nothing is taken in: the app already runs these bytes", delta.installed)
    assertTrue("and it is not a refusal, so the pusher may record it as delivered", delta.heldAlready)
  }

  @Test fun `an enum whose line numbers alone moved is held, not refused`() {
    // Its code is what the app runs; only where its lines sit changed.
    val delta = table(enumBytes(line = 152)).swapAndCollectComposableKeyDelta(enumBytes(line = 456))
    assertFalse("nothing is taken in: the app already runs this code", delta.installed)
    assertTrue("and it is not a refusal", delta.heldAlready)
  }

  @Test fun `without the install's code digest the same copy is still refused`() {
    // An APK built by a plugin that wrote no code digests: a digest of the whole class cannot tell line numbers from
    // code, so nothing changes for it.
    val delta = table(enumBytes(line = 152), codeDigests = false).swapAndCollectComposableKeyDelta(enumBytes(line = 456))
    assertFalse(delta.installed)
    assertFalse("still a refusal", delta.heldAlready)
  }

  @Test fun `an enum whose code changed is still refused`() {
    // The app cannot shadow an enum, so an edit to one needs a rebuild: holding it would leave the old code running
    // under a reply that says nothing is missing.
    val delta = table(enumBytes(line = 152)).swapAndCollectComposableKeyDelta(enumBytes(line = 152, edited = true))
    assertFalse(delta.installed)
    assertFalse("a refusal, not a ride-along", delta.heldAlready)
  }
}
