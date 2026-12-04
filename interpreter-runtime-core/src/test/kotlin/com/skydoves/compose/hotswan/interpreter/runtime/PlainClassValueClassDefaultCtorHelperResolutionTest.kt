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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * A reload-added plain (non-data) class with an `@JvmInline value class` ctor param and a trailing
 * defaulted `Int` must construct through its `hotswanInit` helpers, e.g.
 *
 * ```
 * interface CelestialBody
 * @JvmInline value class CosmicColor(val argb: Long)            // erases to J
 * class Planet(name: String, hue: CosmicColor, size: Int = 1)   // plain class
 *   : CelestialBody
 * ```
 *
 * constructed polymorphically inside a hot-reloaded `@Composable`:
 *  - `Planet("x", CosmicColor(0xFF00E5FF))`  (size defaulted: synthetic no-mask value-class
 *    `$default` ctor `(String,J,I,Marker)V`)
 *  - `Planet("y", CosmicColor(0xFFFF1744), size = 7)`  (size explicit: primary ctor
 *    `(String,J,I)V`; the explicit `7` must not be dropped)
 *
 * The compiler's `isInstanceShadowEligibleForCtorCopy` gate admits a plain class whose primary ctor
 * has a `@JvmInline value class` param (the precondition under which `InlineClassLowering` emits
 * the no-mask synthetic `$default` ctor), so its sibling ships the same three
 * `hotswanInit-<hash>` helper shapes a data class gets. Without a helper the carrier-`<init>`
 * redirection in [StackInterpreter] throws `IllegalStateException: interp <init>: … not in
 * methodTable`, which Compose live edit catches, silently dropping the subtree. These tests pin
 * that each ctor call site resolves to its helper, constructs the carrier, and preserves the
 * explicit trailing `Int`.
 */
class PlainClassValueClassDefaultCtorHelperResolutionTest {

  private val owner = "com/example/Planet"
  private val marker = "Lkotlin/jvm/internal/DefaultConstructorMarker;"

  /**
   * The `_INTERP` sibling shape the compiler emits for the plain
   * `class Planet(name: String, hue: CosmicColor, size: Int = 1) : CelestialBody`, after the
   * `InlineClassLowering` name and param mangle (`CosmicColor` erased to `J`). Helper bodies
   * mirror what `CtorHelperTransformer` synthesises:
   *  - primary       `hotswanInit-Pp(self, String name, long hue, int size)`:
   *        self.name = name; self.size = size       ← passes the arg through
   *  - masked $def    `hotswanInit-Pm(self, name, hue, size, int $mask, Marker)`:
   *        self.name = name; self.size = 1           (defaults inlined: the
   *        documented MASK_AND_MARKER all-defaults trade-off)
   *  - MARKER_ONLY    `hotswanInit-Pz(self, name, hue, size, Marker)`:
   *        self.name = name; self.size = size        ← the value-class no-mask
   *        synthetic `$default` ctor is kotlinc's lowering for an explicitly
   *        supplied trailing arg after a value-class member, so it must pass the
   *        arg through rather than inline the default (otherwise `size = 7`
   *        silently renders as `1`).
   */
  private fun fixedPlainSibling(): InterpretedClass {
    fun body(
      mangled: String,
      desc: String,
      maxLocals: Int,
      sizeFromParam: Boolean,
    ): MethodNode {
      val m = MethodNode(
        Opcodes.ASM9,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
        mangled,
        desc,
        null,
        null,
      )
      // self.name = name
      m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0)) // self
      m.instructions.add(VarInsnNode(Opcodes.ALOAD, 1)) // name
      m.instructions.add(
        FieldInsnNode(Opcodes.PUTFIELD, owner, "name", "Ljava/lang/String;"),
      )
      // self.size = (primary) param size  |  (default-tail) literal 1
      m.instructions.add(VarInsnNode(Opcodes.ALOAD, 0)) // self
      if (sizeFromParam) {
        // slots: 0=self 1=name 2,3=hue(J=2 slots) 4=size
        m.instructions.add(VarInsnNode(Opcodes.ILOAD, 4))
      } else {
        m.instructions.add(InsnNode(Opcodes.ICONST_1)) // inlined default `= 1`
      }
      m.instructions.add(FieldInsnNode(Opcodes.PUTFIELD, owner, "size", "I"))
      m.instructions.add(InsnNode(Opcodes.RETURN))
      m.maxStack = 2
      m.maxLocals = maxLocals
      return m
    }
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = owner
      superName = "java/lang/Object"
      interfaces = mutableListOf("com/example/CelestialBody")
      methods.add(
        body("hotswanInit-Pp", "(L$owner;Ljava/lang/String;JI)V", 5, true),
      )
      methods.add(
        body(
          "hotswanInit-Pm",
          "(L$owner;Ljava/lang/String;JII$marker)V",
          7,
          false,
        ),
      )
      methods.add(
        body(
          "hotswanInit-Pz",
          "(L$owner;Ljava/lang/String;JI$marker)V",
          6,
          true, // MARKER_ONLY passes the explicit arg through
        ),
      )
    }
    return InterpretedClass(cn).also { it.absentFromArt = true }
  }

  private fun runtimeKey(ctorDesc: String) =
    "hotswanInit(L$owner;" + ctorDesc.removePrefix("(")

  // ─── Pure lookup-contract: every ctor call-site shape resolves ────────────

  @Test fun `plain-class primary ctor resolves to the mangled primary helper`() {
    val ic = fixedPlainSibling()
    val n = ic.findDeclaredMethod(runtimeKey("(Ljava/lang/String;JI)V"))
    assertNotNull("primary ctor must resolve to hotswanInit-Pp", n)
    assertSame(ic.methodTable["hotswanInit-Pp(L$owner;Ljava/lang/String;JI)V"], n)
  }

  @Test fun `plain-class value-class no-mask default ctor resolves to MARKER_ONLY helper`() {
    val ic = fixedPlainSibling()
    // The call-site descriptor that throws "not in methodTable" when a plain class gets no
    // helper.
    val n = ic.findDeclaredMethod(
      runtimeKey("(Ljava/lang/String;JI$marker)V"),
    )
    assertNotNull(
      "PLAIN-class value-class no-mask \$default ctor MUST resolve to the " +
        "MARKER_ONLY hotswanInit helper (was: not in methodTable → silent drop)",
      n,
    )
    assertSame(
      ic.methodTable["hotswanInit-Pz(L$owner;Ljava/lang/String;JI$marker)V"],
      n,
    )
  }

  // ─── End-to-end: brand-new plain-class carrier, both call sites ───────────

  /** Which ctor call-site shape the driver emits for `Planet`. */
  private enum class CtorShape {
    /** primary `<init>(String,J,I)V`: all args explicit, no value-class. */
    PRIMARY,

    /**
     * Value-class no-mask synthetic `$default` `<init>(String,J,I,Marker)V`: what kotlinc lowers
     * `Planet("J", CosmicColor(…), size = 7)` to, with the trailing arg supplied explicitly and
     * pushed verbatim (`bipush 7`).
     */
    MARKER_ONLY,
  }

  /**
   * static `build()` → `size:I`: `NEW; DUP; name; hue(J); size; [marker];
   * INVOKESPECIAL <init>...; GETFIELD size; IRETURN`. [size] is always pushed
   * explicitly (the value the user wrote) so the test asserts it survives.
   */
  private fun driver(shape: CtorShape, size: Int): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "build",
      "()I",
      null,
      null,
    )
    m.instructions.add(TypeInsnNode(Opcodes.NEW, owner))
    m.instructions.add(InsnNode(Opcodes.DUP))
    m.instructions.add(LdcInsnNode("planet"))
    m.instructions.add(InsnNode(Opcodes.LCONST_0)) // hue: CosmicColor erased→J
    m.instructions.add(LdcInsnNode(size)) // size: explicit (the user's value)
    val desc = when (shape) {
      CtorShape.PRIMARY -> "(Ljava/lang/String;JI)V"
      CtorShape.MARKER_ONLY -> {
        m.instructions.add(InsnNode(Opcodes.ACONST_NULL)) // $marker (null sentinel)
        "(Ljava/lang/String;JI$marker)V"
      }
    }
    m.instructions.add(
      MethodInsnNode(Opcodes.INVOKESPECIAL, owner, "<init>", desc, false),
    )
    m.instructions.add(FieldInsnNode(Opcodes.GETFIELD, owner, "size", "I"))
    m.instructions.add(InsnNode(Opcodes.IRETURN))
    m.maxStack = 9
    m.maxLocals = 0
    val driver = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "synth/PlanetDriver"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(driver) to m
  }

  @Test fun `new PLAIN-class carrier (primary ctor) constructs via hotswanInit — no 'not in methodTable'`() {
    val sibling = fixedPlainSibling()
    val (driverIc, build) = driver(CtorShape.PRIMARY, size = 5)
    val ct = ClassTable().also {
      it.installNew(sibling)
      it.installNew(driverIc)
    }
    val interpreter = StackInterpreter(ct, StubArtBridge())

    // Resolves to hotswanInit-Pp and runs it against the carrier; the explicit arg flows through.
    val result = interpreter.interpret(driverIc, build, emptyArray())
    assertEquals("primary ctor → hotswanInit-Pp → size passed through", 5, result)
  }

  @Test fun `new PLAIN-class carrier (value-class no-mask default ctor, EXPLICIT trailing Int) preserves the explicit value`() {
    val sibling = fixedPlainSibling()
    // `Planet("J", CosmicColor(…), size = 7)` lowers to the value-class no-mask synthetic
    // `$default` ctor, with the explicit `7` pushed verbatim before the null marker. MARKER_ONLY
    // must pass the arg through rather than inline the default (`1`). A value-class member precedes
    // `size` and hue:J occupies slots 2-3, so the helper body must read slot 4: this checks the
    // default-versus-passed-argument decision, not slot or erasure handling.
    val (driverIc, build) = driver(CtorShape.MARKER_ONLY, size = 7)
    val ct = ClassTable().also {
      it.installNew(sibling)
      it.installNew(driverIc)
    }
    val interpreter = StackInterpreter(ct, StubArtBridge())

    val result = interpreter.interpret(driverIc, build, emptyArray())
    assertEquals(
      "explicit trailing Int after a value-class member, via the no-mask " +
        "\$default ctor, MUST NOT be dropped to its default — expected 7",
      7,
      result,
    )
  }
}
