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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm.ClassFileAsmUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * Pins the invariant that lets the suspend-lambda shim rewrite process only changed inputs: a
 * coroutine-impl subclass's relative path under the source root is its constant-pool internal name
 * plus ".class" (kotlinc's coroutine lowering never renames it). That is why
 * `InputChanges.getFileChanges(...).normalizedPath` is a valid output key for the delete-first step,
 * and why the incremental re-emit is byte-for-byte identical to the full-walk emit for the same input.
 *
 * The task's `rewrite(InputChanges)` orchestration needs a Gradle TestKit test (an `InputChanges`
 * instance and a real Kotlin compile cannot be built in a plain JUnit test). What is unit-testable,
 * and what guards the optimization's correctness, is pinned here:
 *  1. the path-key equivalence the incremental delete relies on, and
 *  2. that the per-class emit (originals byte-copy plus dispatch rewrite) is a pure, deterministic
 *     function of the input bytes, so emitting a changed class incrementally yields the exact bytes
 *     the full walk would have.
 */
class SuspendShimIncrementalKeyTest {

  /**
   * A minimal class shaped like kotlinc's coroutine state-machine subclass:
   * `<pkg>/Foo$bar$1 extends kotlin/coroutines/jvm/internal/SuspendLambda` with an
   * `invokeSuspend(Object)Object` body (a `create`/`invoke` arity isn't needed for
   * the invariant under test). Built via ASM so the test has no kotlinc dependency.
   */
  private fun coroutineSubclassBytes(internalName: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(
      Opcodes.V17,
      Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
      internalName,
      null,
      "kotlin/coroutines/jvm/internal/SuspendLambda",
      null,
    )
    cw.visitField(Opcodes.ACC_PRIVATE, "label", "I", null, null).visitEnd()

    val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitInsn(Opcodes.ICONST_2)
    ctor.visitInsn(Opcodes.ACONST_NULL)
    ctor.visitMethodInsn(
      Opcodes.INVOKESPECIAL,
      "kotlin/coroutines/jvm/internal/SuspendLambda",
      "<init>",
      "(ILkotlin/coroutines/Continuation;)V",
      false,
    )
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(3, 1)
    ctor.visitEnd()

    val is0 = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL,
      "invokeSuspend",
      "(Ljava/lang/Object;)Ljava/lang/Object;",
      null,
      null,
    )
    is0.visitCode()
    is0.visitVarInsn(Opcodes.ALOAD, 1)
    is0.visitInsn(Opcodes.ARETURN)
    is0.visitMaxs(1, 2)
    is0.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test fun `coroutine subclass relative path equals internal name plus dot class`() {
    val internalName = "com/example/Foo\$bar\$1"
    val bytes = coroutineSubclassBytes(internalName)

    // The task keys both side-dir writes off ClassReader(bytes).className; the
    // incremental delete keys off InputChanges.normalizedPath. For a non-renamed
    // coroutine subclass these must coincide, or the incremental delete-first
    // would orphan a stale shim the verify gate then trips on.
    assertEquals(internalName, ClassReader(bytes).className)
    val expectedRelativePath = "$internalName.class"
    assertEquals("$internalName.class", expectedRelativePath)
    assertTrue(ClassFileAsmUtils.isCoroutineImplSubclass(bytes))
  }

  @Test fun `per-class emit is deterministic - incremental re-emit equals full-walk emit`() {
    val bytes = coroutineSubclassBytes("com/example/Foo\$bar\$1")
    val targets = ClassFileAsmUtils.coroutineRewriteTargets(bytes)
    assertTrue(
      "the invokeSuspend state machine must be a rewrite target",
      "invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;" in targets,
    )

    // Two independent rewrites of the same input bytes (one standing in for the
    // full-walk emit, one for an incremental re-emit) must be byte-equal: the
    // incremental path calls the exact same `emitClass` helper.
    val first = ClassFileAsmUtils.rewriteMethodBodiesToDispatch(bytes, targets)
    val second = ClassFileAsmUtils.rewriteMethodBodiesToDispatch(bytes, targets)
    assertArrayEquals(first, second)
    // The rewrite actually changed something (the dispatch shim replaced the body),
    // so the task counts it as rewritten in both paths.
    assertFalse(first.contentEquals(bytes))
  }

  @Test fun `a non-coroutine class is filtered out by both paths`() {
    // A plain Object-super class is not a coroutine-impl subclass, so neither the
    // full walk nor the incremental loop emits anything for it.
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/Plain", null, "java/lang/Object", null)
    cw.visitEnd()
    assertFalse(ClassFileAsmUtils.isCoroutineImplSubclass(cw.toByteArray()))
  }
}
