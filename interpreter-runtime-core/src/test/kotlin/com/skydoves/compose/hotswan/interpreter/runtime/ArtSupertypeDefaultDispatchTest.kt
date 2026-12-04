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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/**
 * Generic ART-supertype default-method fallback in `dispatchOnInterpreterInstance`.
 *
 * Repro shape: an anonymous or inner class that `implements` a framework interface and `extends Object`
 * is AGP-stripped to an [InterpreterInstance] carrier; ART then invokes an interface method the user never
 * overrode (an API-level-gated default method such as
 * `Application.ActivityLifecycleCallbacks.onActivityPreCreated`, added with an empty body so older
 * callbacks still compile). It is absent from the interpreter's methodTable because the source never
 * declared it, and a hard `error(...)` there would crash the app.
 *
 * `java.util.Comparator` is the JVM-test stand-in: a platform (`java/`) interface with a non-abstract
 * `default Comparator reversed()` the carrier never declares.
 *
 * Coverage:
 *  1. platform-interface default not in methodTable: soft-degraded to the return-type default (no
 *     `error`, no recursive native invoke; invoking through the carrier proxy would re-enter the handler
 *     and overflow the stack).
 *  2. genuinely absent method (no platform supertype declares it): still fails loudly, preserving the
 *     real-missing-override contract.
 */
class ArtSupertypeDefaultDispatchTest {

  /**
   * A [StubArtBridge] that resolves real JDK classes (so the transitive ART-interface walk works) and
   * fails hard on [invoke]: the fallback must not call back into ArtBridge (that path recurses via the
   * proxy).
   */
  private class ResolvingBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      Class.forName(internalName.replace('/', '.'))
  }

  /** Carrier class: `extends Object implements <ifaceInternalName>`, no methods. */
  private fun carrier(internalName: String, ifaceInternalName: String): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      this.name = internalName
      this.superName = "java/lang/Object"
      this.interfaces = mutableListOf(ifaceInternalName)
    }
    return InterpretedClass(cn)
  }

  // ─── 1. platform-interface default method, resolved natively ─────────────

  @Test fun `unoverridden platform interface default soft-degrades, no error, no recursion`() {
    val ic = carrier("synth/MyComparatorCarrier", "java/util/Comparator")
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, ResolvingBridge())
    val inst = InterpreterInstance(ic)

    // `Comparator.reversed()` is a non-abstract default declared on the platform interface the carrier
    // never overrode. Resolves to the return-type default for `Ljava/util/Comparator;` (null). No
    // exception, no ArtBridge.invoke (ResolvingBridge.invoke would throw NotImplementedError), no
    // StackOverflow.
    val result = interpreter.dispatchOnInterpreterInstance(
      inst,
      "reversed()Ljava/util/Comparator;",
      arrayOf<Any?>(),
    )
    assertNull("object return type → type-default null", result)
  }

  @Test fun `void platform default soft-degrades to null`() {
    // `Iterator.remove()` is a JDK default (`default void remove()`).
    val ic = carrier("synth/MyIteratorCarrier", "java/util/Iterator")
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, ResolvingBridge())
    val inst = InterpreterInstance(ic)

    val result = interpreter.dispatchOnInterpreterInstance(
      inst,
      "remove()V",
      arrayOf<Any?>(),
    )
    // Void soft-degrades to the interpreter's void sentinel (Unit); the point is no `error(...)` and no
    // recursion, not the exact sentinel.
    assertEquals("void → Unit sentinel", Unit, result)
  }

  // ─── 2. genuinely absent method still fails loudly ────────────────────────

  @Test fun `method on no platform supertype still throws not-in-methodTable`() {
    val ic = carrier("synth/MyComparatorCarrier2", "java/util/Comparator")
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, ResolvingBridge())
    val inst = InterpreterInstance(ic)

    val ex = runCatching {
      interpreter.dispatchOnInterpreterInstance(
        inst,
        "thisMethodExistsNowhere()V",
        arrayOf<Any?>(),
      )
    }.exceptionOrNull()

    assertTrue(
      "expected loud-fail for a genuinely missing method, got: ${ex?.message}",
      ex != null && (ex.message?.contains("not in interp") == true),
    )
  }
}
