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
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * `composeNoiseTolerantFingerprint` gates the `<clinit>`-changed and keyless-body whole-tree recomposes. It must:
 *
 *  - ignore Compose-generated noise: the source-location-derived group-key `LDC` feeding
 *    `composableLambdaInstance` plus the key embedded again in the `lambda$<key>` field name (otherwise one
 *    body-only color edit flags untouched first-push inner classes as "clinit-changed" and triggers a
 *    whole-tree invalidation), and `sourceInformation` offset strings that shift on any earlier edit in the
 *    file;
 *  - still detect a real change: a `val PrimaryColor = Color(0x...)` value tweak in `<clinit>` and a user
 *    literal edit inside a keyless lambda body. Under-detection means stale UI with a green log, the worst
 *    failure class for a hot-reload tool.
 */
class FingerprintDenoiseTest {

  private fun tolerant(m: MethodNode): Long = invokeFp("composeNoiseTolerantFingerprint", m)

  private fun exact(m: MethodNode): Long = invokeFp("methodBodyFingerprint", m)

  private fun invokeFp(name: String, m: MethodNode): Long {
    val companionField = Class.forName(
      "com.skydoves.compose.hotswan.interpreter.runtime.ClassTable",
    ).getDeclaredField("Companion").apply { isAccessible = true }
    val companion = companionField.get(null)
    val method = companion.javaClass.getDeclaredMethod(name, MethodNode::class.java)
      .apply { isAccessible = true }
    return method.invoke(companion, m) as Long
  }

  /** `ComposableSingletons$FileKt.<clinit>` shape: `ldc <key>; iconst_1; invokestatic composableLambdaInstance; putstatic lambda$<key>`. */
  private fun composableSingletonsClinit(key: Int): MethodNode =
    MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      instructions.add(LdcInsnNode(key))
      instructions.add(InsnNode(Opcodes.ICONST_1))
      instructions.add(
        MethodInsnNode(
          Opcodes.INVOKESTATIC,
          "androidx/compose/runtime/internal/ComposableLambdaKt",
          "composableLambdaInstance",
          "(IZ)Landroidx/compose/runtime/internal/ComposableLambda;",
        ),
      )
      instructions.add(
        FieldInsnNode(
          Opcodes.PUTSTATIC,
          "com/example/ComposableSingletons\$FileKt",
          "lambda$$key",
          "Lkotlin/jvm/functions/Function3;",
        ),
      )
      instructions.add(InsnNode(Opcodes.RETURN))
    }

  /** Top-level `val PrimaryColor = Color(<argb>)` clinit shape. */
  private fun colorValClinit(argb: Long): MethodNode =
    MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      instructions.add(LdcInsnNode(argb))
      instructions.add(
        MethodInsnNode(
          Opcodes.INVOKESTATIC,
          "androidx/compose/ui/graphics/ColorKt",
          "Color",
          "(J)J",
        ),
      )
      instructions.add(FieldInsnNode(Opcodes.PUTSTATIC, "com/example/ColorKt", "PrimaryColor", "J"))
      instructions.add(InsnNode(Opcodes.RETURN))
    }

  /** Keyless lambda body: `sourceInformation(composer, "<info>")` then a user color literal. */
  private fun keylessLambdaBody(sourceInfo: String, userColor: Long): MethodNode =
    MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "lambda\$4\$0", "()V", null, null).apply {
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(LdcInsnNode(sourceInfo))
      instructions.add(
        MethodInsnNode(
          Opcodes.INVOKESTATIC,
          "androidx/compose/runtime/ComposerKt",
          "sourceInformation",
          "(Landroidx/compose/runtime/Composer;Ljava/lang/String;)V",
        ),
      )
      instructions.add(LdcInsnNode(userColor))
      instructions.add(
        MethodInsnNode(Opcodes.INVOKESTATIC, "androidx/compose/ui/graphics/ColorKt", "Color", "(J)J"),
      )
      instructions.add(InsnNode(Opcodes.RETURN))
    }

  @Test
  fun lambdaKeyShift_isIgnored_byTolerantFingerprint() {
    val a = composableSingletonsClinit(key = 156606884)
    val b = composableSingletonsClinit(key = -812194128)
    assertEquals("pure group-key shift must NOT flag clinit-changed", tolerant(a), tolerant(b))
    assertNotEquals("the exact fingerprint must still see it (keyed-body diff stays exact)", exact(a), exact(b))
  }

  @Test
  fun realClinitValueChange_isStillDetected() {
    val a = colorValClinit(0xFFE91E63)
    val b = colorValClinit(0xFF00BCD4)
    assertNotEquals("a real top-level val change MUST flag clinit-changed", tolerant(a), tolerant(b))
  }

  @Test
  fun sourceInformationShift_isIgnored_butUserLiteralChange_isDetected() {
    val base = keylessLambdaBody("C158@7197L545:File.kt#abc", 0xFFE91E63)
    val infoShift = keylessLambdaBody("C158@7261L545:File.kt#abc", 0xFFE91E63)
    val userEdit = keylessLambdaBody("C158@7197L545:File.kt#abc", 0xFF00BCD4)
    assertEquals("sourceInformation offset shift must NOT flag keyless-body", tolerant(base), tolerant(infoShift))
    assertNotEquals("a user literal edit in a keyless body MUST be detected", tolerant(base), tolerant(userEdit))
  }

  /** Keyless consumer body reading two singleton lambda fields in a given order. */
  private fun consumerBody(firstKey: Int, secondKey: Int): MethodNode =
    MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "lambda\$7\$0", "()V", null, null).apply {
      for (k in intArrayOf(firstKey, secondKey)) {
        instructions.add(
          FieldInsnNode(
            Opcodes.GETSTATIC,
            "com/example/ComposableSingletons\$FileKt",
            "lambda$$k",
            "Lkotlin/jvm/functions/Function3;",
          ),
        )
        instructions.add(InsnNode(Opcodes.POP))
      }
      instructions.add(InsnNode(Opcodes.RETURN))
    }

  @Test
  fun consumerBodyReorder_isStillDetected() {
    // `lambda$<key>` name normalization is restricted to <clinit>: in ordinary bodies the GETSTATIC order is
    // semantic (two swapped item{} blocks), so a reorder must shift the tolerant fingerprint.
    val a = consumerBody(111111111, 222222222)
    val b = consumerBody(222222222, 111111111)
    assertNotEquals("a singleton-read reorder in a consumer body MUST be detected", tolerant(a), tolerant(b))
  }

  @Test
  fun addedStatementInClinit_isStillDetected() {
    val a = composableSingletonsClinit(key = 1)
    val b = composableSingletonsClinit(key = 1).apply {
      instructions.insertBefore(
        instructions.last,
        FieldInsnNode(Opcodes.PUTSTATIC, "com/example/ComposableSingletons\$FileKt", "extra", "I"),
      )
      instructions.insertBefore(instructions.last.previous, InsnNode(Opcodes.ICONST_0))
    }
    assertNotEquals("an added clinit statement MUST be detected", tolerant(a), tolerant(b))
  }
}
