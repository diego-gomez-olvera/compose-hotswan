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
@file:Suppress("ktlint:standard:class-naming") // `_INTERP` fixtures intentionally mirror the generated sibling class names

package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.objectweb.asm.Type

/**
 * `InterpreterDispatcher` native-`_INTERP`-sibling fallback.
 *
 * Repro shape (Koin-Annotations KSP): the IR rewrite replaces the body of a generated/bootstrap top-level
 * function (`KoinAppGen...diKt.koinApplication`) with an `Interpreter.dispatch(...)` stub and emits a
 * `...diKt_INTERP` sibling holding the original body. BytecodeExtractor deliberately skips generated code, so the
 * sibling is never [register]ed in the ClassTable, but it is DEX-resident and ART-loadable. A `missingClassFallback`
 * that returned a type-default (`null`) would make the rewritten stub's non-null `check-cast` crash the app at
 * startup (`null cannot be cast to non-null type org.koin.core.KoinApplication`).
 *
 * So the dispatcher invokes the real method natively on the ART-loadable static `_INTERP` sibling and returns its
 * result; it only soft-degrades when no such sibling exists (the legitimate Composable "paint nothing" case).
 *
 * Class-loaded test doubles standing in for the DEX-resident sibling:
 *  - [NativeSibling_INTERP]: a static non-null `String`-returning method (the "this would crash if it returned
 *    null" case).
 *  - [NullableSibling_INTERP]: a static method that legitimately returns `null` (must be passed through verbatim,
 *    not confused with "unresolved").
 */
class MissingClassNativeSiblingDispatchTest {

  // ─── Test doubles for the DEX-resident `_INTERP` sibling ──────────────────

  @Suppress("unused")
  object NativeSibling_INTERP {
    @JvmStatic fun build(prefix: String): String = "$prefix:native"
  }

  @Suppress("unused")
  object NullableSibling_INTERP {
    @JvmStatic fun maybe(): String? = null
  }

  /**
   * Bridge that resolves test classes via the real classloader and dispatches INVOKESTATIC reflectively, modelling
   * `ReflectionArtBridge` for the sibling. Non-invoke ops keep [StubArtBridge]'s hard-fail.
   */
  private class ReflectiveSiblingBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      Class.forName(internalName.replace('/', '.'))

    override fun invoke(
      opcode: Int,
      ownerInternalName: String,
      name: String,
      descriptor: String,
      receiver: Any?,
      args: Array<Any?>,
    ): Any? {
      val cls = loadArtClass(ownerInternalName)
      val m = cls.declaredMethods.first {
        it.name == name && Type.getMethodDescriptor(it) == descriptor
      }
      m.isAccessible = true
      return m.invoke(null, *args)
    }
  }

  private fun dispatcher() = InterpreterDispatcher(ClassTable(), ReflectiveSiblingBridge())

  // The `_INTERP`-sibling JVM internal name of an (unregistered) dispatch class
  // is `<stub internal name> + "_INTERP"`. The dispatcher derives the stub side
  // by stripping that suffix.
  private val siblingInternal =
    NativeSibling_INTERP::class.java.name.replace('.', '/') // ...$NativeSibling_INTERP
  private val stubInternal = siblingInternal.removeSuffix("_INTERP")

  // ─── 1. unregistered class, ART-loadable sibling: native result ───────────

  @Test fun `unregistered class with ART-loadable static sibling returns native result, not null`() {
    val result = dispatcher().dispatch(
      stubInternal,
      "build(Ljava/lang/String;)Ljava/lang/String;",
      arrayOf<Any?>("hot"),
    )
    assertEquals(
      "must invoke the real body on the DEX-resident _INTERP sibling, not soft-degrade to null",
      "hot:native",
      result,
    )
  }

  // ─── 2. sibling legitimately returns null: passed through (not unresolved) ─

  @Test fun `sibling that legitimately returns null is passed through verbatim`() {
    val nullableSiblingInternal =
      NullableSibling_INTERP::class.java.name.replace('.', '/')
    val nullableStub = nullableSiblingInternal.removeSuffix("_INTERP")
    val result = dispatcher().dispatch(
      nullableStub,
      "maybe()Ljava/lang/String;",
      arrayOf<Any?>(),
    )
    assertNull("a real native null return must be returned as-is", result)
  }

  // ─── 3. no ART sibling at all: preserve Composable "paint nothing" ────────

  @Test fun `unregistered class with NO ART sibling soft-degrades to type-default`() {
    // `...ComposableSingletons$FooKt.lambda-1`: hoisted lambda, no static `_INTERP` twin on ART.
    // ReflectiveSiblingBridge.loadArtClass throws ClassNotFoundException, so it falls back to defaultForReturnType.
    val result = dispatcher().dispatch(
      "com/example/ComposableSingletons\$FooKt",
      "lambda-1()Lkotlin/Unit;",
      arrayOf<Any?>(),
    )
    assertSame(
      "no ART sibling → existing Unit soft-degrade preserved (Composable paint-nothing)",
      Unit,
      result,
    )
  }

  // ─── 4. an `_INTERP` name never re-suffixes (no second native hop) ────────

  @Test fun `already-INTERP class name does not chase a double-suffixed sibling`() {
    // Directly dispatching to an `_INTERP` internal name (unregistered) must not try `..._INTERP_INTERP`; it
    // soft-degrades like any other miss.
    val result = dispatcher().dispatch(
      siblingInternal, // already ends in _INTERP
      "build(Ljava/lang/String;)Ljava/lang/String;",
      arrayOf<Any?>("x"),
    )
    assertNull("an _INTERP name is the native side already — no re-suffix, soft-degrade", result)
  }
}
