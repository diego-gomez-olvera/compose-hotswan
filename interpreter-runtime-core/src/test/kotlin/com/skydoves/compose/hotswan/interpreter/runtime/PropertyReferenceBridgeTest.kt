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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode

/**
 * The `PropertyReferenceN.invoke(args) → get(args)` bridge, so the common pattern
 *   `LazyListItemInfo::index` typed as `(LazyListItemInfo) -> Int`
 * needs no per-consumer `hotSwanCompiler { exclude(...) }`.
 *
 * `Foo::prop` compiles to a synthetic subclass of
 * `kotlin.jvm.internal.PropertyReference1Impl` that overrides `get(Object)Object`
 * but not `invoke(Object)Object`. Standard JVM Kotlin's runtime provides the
 * `invoke → get` bridging on the ART-side base class; the interpreter only walks
 * interpreter-resident supertypes, so by the time `dispatchOnInterpreterInstance`
 * gets here the ART-side bridge has been missed. The interpreter routes `invoke(...)`
 * to the synthetic `get(...)` on the same instance when the immediate superName is
 * one of the property-reference bases.
 *
 * Coverage:
 *   1. `PropertyReference1Impl` subclass: `invoke(O)O` → `get(O)O`.
 *   2. `MutablePropertyReference1Impl` subclass: same dispatch (writable refs).
 *   3. Bridge is silent for non-PropertyReference classes (no false positives).
 */
class PropertyReferenceBridgeTest {

  /**
   * Build a synthetic class that extends `superInternalName` and contains a
   * single `get(Ljava/lang/Object;)Ljava/lang/Object;` method whose body is
   * `ACONST_NULL; ARETURN`.
   *
   * The test asserts that the *dispatch* succeeds (control reaches the `get` body);
   * a missing bridge fails with an `error("interpreter-instance dispatch: ... not in
   * interp methodTable ...")` exception before the body runs, which the test would
   * observe.
   */
  private fun buildPropertyRefClass(
    internalName: String,
    superInternalName: String,
  ): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      this.name = internalName
      this.superName = superInternalName
    }
    val mn = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC,
      "get",
      "(Ljava/lang/Object;)Ljava/lang/Object;",
      null,
      null,
    ).apply {
      maxStack = 1
      maxLocals = 2
      instructions = InsnList().apply {
        add(InsnNode(Opcodes.ACONST_NULL))
        add(InsnNode(Opcodes.ARETURN))
      }
      tryCatchBlocks = mutableListOf()
    }
    cn.methods.add(mn)
    return InterpretedClass(cn)
  }

  // ─── 1. immutable property ref: invoke → get ──────────────────────────────

  @Test fun `PropertyReference1Impl subclass routes invoke to get`() {
    val ic = buildPropertyRefClass(
      "synth/MyPropRef",
      superInternalName = "kotlin/jvm/internal/PropertyReference1Impl",
    )
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, StubArtBridge())
    val inst = InterpreterInstance(ic)
    // Dispatch `invoke(Object)Object`: the bridge should route to `get(Object)Object`,
    // which returns null (per the synthetic body). Test confirms control reached
    // the body (no "not in interp methodTable" error thrown).
    val result = interpreter.dispatchOnInterpreterInstance(
      inst,
      "invoke(Ljava/lang/Object;)Ljava/lang/Object;",
      arrayOf<Any?>(Any()),
    )
    assertEquals(null, result)
  }

  // ─── 2. mutable property ref ─────────────────────────────────────────────

  @Test fun `MutablePropertyReference1Impl subclass routes invoke to get`() {
    val ic = buildPropertyRefClass(
      "synth/MyMutPropRef",
      superInternalName = "kotlin/jvm/internal/MutablePropertyReference1Impl",
    )
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, StubArtBridge())
    val inst = InterpreterInstance(ic)
    val result = interpreter.dispatchOnInterpreterInstance(
      inst,
      "invoke(Ljava/lang/Object;)Ljava/lang/Object;",
      arrayOf<Any?>(Any()),
    )
    assertEquals(null, result)
  }

  // ─── 3. negative: non-property-ref class doesn't get bridged ─────────────

  @Test fun `invoke on non-property-ref class still falls through to error`() {
    // A class with superName = java/lang/Object (plain). `invoke(Object)Object`
    // is not defined on it, and the bridge should not fire. Expected: error.
    val ic = buildPropertyRefClass(
      "synth/NotAPropRef",
      superInternalName = "java/lang/Object",
    )
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, StubArtBridge())
    val inst = InterpreterInstance(ic)
    val ex = runCatching {
      interpreter.dispatchOnInterpreterInstance(
        inst,
        "invoke(Ljava/lang/Object;)Ljava/lang/Object;",
        arrayOf<Any?>(Any()),
      )
    }.exceptionOrNull()
    assertTrue(
      "expected error() with 'not in interp methodTable', got: ${ex?.message}",
      ex != null && (ex.message?.contains("not in interp methodTable") == true),
    )
  }

  // ─── 4. positive: get itself still works without bridge interference ─────

  @Test fun `direct get call still works (not double-dispatched)`() {
    val ic = buildPropertyRefClass(
      "synth/DirectGetRef",
      superInternalName = "kotlin/jvm/internal/PropertyReference1Impl",
    )
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, StubArtBridge())
    val inst = InterpreterInstance(ic)
    val result = interpreter.dispatchOnInterpreterInstance(
      inst,
      "get(Ljava/lang/Object;)Ljava/lang/Object;",
      arrayOf<Any?>(Any()),
    )
    assertEquals(null, result)
  }
}
