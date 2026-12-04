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
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File

/**
 * Pins [RestoreNestedInterpClassesTask], the JVM/desktop mirror of the AGP `_INTERP`-nested
 * real-instance carve-out in `HotswanClassTransformTask`.
 *
 * The shape under test (Compose Desktop with Metro):
 * ```kotlin
 * @Provides fun provideMetroViewModelFactory(…): MetroViewModelFactory =
 *   object : MetroViewModelFactory() { … }      // abstract class, implements one interface
 * ```
 * The dispatch rewrite lowers that anonymous object out of the `_INTERP` sibling, so kotlinc emits
 * only `AppBindings_INTERP$provideMetroViewModelFactory$1`. Without this task the interpreter has no
 * real class for `NEW AppBindings$provideMetroViewModelFactory$1`, falls back to an
 * `InterpreterInstance` carrier, and hands native code a `java.lang.reflect.Proxy` over the
 * interfaces only, which cannot be cast to the abstract class:
 * `class jdk.proxy1.$Proxy7 cannot be cast to class …MetroViewModelFactory`.
 *
 * The descriptor assertions in [restores a captured-outer nested class with every descriptor
 * rewritten] are the reason this lives in the build and not in the runtime: a runtime name-alias can
 * map `Foo$bar$1` to `Foo_INTERP$bar$1`, but it cannot move the `(LFoo_INTERP;)V` constructor and the
 * `LFoo_INTERP;` capture field that the interpreted (already-renamed) body calls as `(LFoo;)V`.
 */
class RestoreNestedInterpClassesTaskTest {

  @get:Rule val tmp = TemporaryFolder()

  private companion object {
    const val PKG = "com/example"
    const val BASE = "$PKG/Base" // a concrete/abstract library base, not carrier-eligible
    const val OWNER = "$PKG/Owner"
    const val OWNER_INTERP = "$PKG/Owner_INTERP"
    const val LAMBDA_BASE = "kotlin/jvm/internal/Lambda"

    /** Where `Owner_INTERP$provide$1` lands: under `Owner`, and never under a name `Owner` itself compiles. */
    const val RESTORED_PROVIDE = "$OWNER\$_INTERP\$provide\$1"
  }

  private fun task(): RestoreNestedInterpClassesTask =
    ProjectBuilder.builder().build().tasks
      .register("restoreJvmMainNestedInterpClasses", RestoreNestedInterpClassesTask::class.java).get()

  // ─── bytecode fixtures ────────────────────────────────────────────────────────────────────

  private fun classBytes(
    internalName: String,
    superName: String,
    interfaces: List<String> = emptyList(),
    ctorDesc: String = "()V",
    captureFieldType: String? = null,
  ): ByteArray {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER
      name = internalName
      this.superName = superName
      this.interfaces = interfaces.toMutableList()
    }
    if (captureFieldType != null) {
      cn.fields.add(FieldNode(Opcodes.ACC_FINAL or Opcodes.ACC_SYNTHETIC, "this$0", captureFieldType, null, null))
    }
    cn.methods.add(
      MethodNode(Opcodes.ACC_PUBLIC, "<init>", ctorDesc, null, null).apply {
        instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
        instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false))
        instructions.add(InsnNode(Opcodes.RETURN))
        maxStack = 2
        maxLocals = 2
      },
    )
    return ClassWriter(ClassWriter.COMPUTE_MAXS).also { cn.accept(it) }.toByteArray()
  }

  private fun write(root: File, internalName: String, bytes: ByteArray) {
    root.resolve("$internalName.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
  }

  private fun read(root: File, internalName: String): ClassNode? {
    val f = root.resolve("$internalName.class")
    if (!f.isFile) return null
    return ClassNode().also { org.objectweb.asm.ClassReader(f.readBytes()).accept(it, 0) }
  }

  private fun names(root: File): Set<String> =
    root.walkTopDown().filter { it.isFile && it.extension == "class" }
      .map { it.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class") }.toSet()

  /** The compile output the dispatch rewrite actually leaves behind, plus [extra]. */
  private fun compileOutput(extra: File.() -> Unit = {}): File = tmp.newFolder(
    "classes-" + (tmp.root.listFiles()?.size ?: 0),
  ).apply {
    write(this, BASE, classBytes(BASE, "java/lang/Object", listOf("java/lang/Runnable")))
    write(this, OWNER, classBytes(OWNER, "java/lang/Object")) // the dispatch-stub class, survives
    write(this, OWNER_INTERP, classBytes(OWNER_INTERP, "java/lang/Object")) // sibling shell
    extra()
  }

  private fun run(classes: File): File {
    val out = tmp.newFolder("out-" + (tmp.root.listFiles()?.size ?: 0))
    val t = task()
    t.compiledClassDirs.from(classes)
    t.outputDir.set(out)
    t.restore()
    return out
  }

  // ─── 1. the reported shape ────────────────────────────────────────────────────────────────

  @Test fun `restores a nested class whose super is a real class, under the name the interpreted body uses`() {
    val classes = compileOutput {
      write(this, "$OWNER_INTERP\$provide$1", classBytes("$OWNER_INTERP\$provide$1", BASE))
    }

    val out = run(classes)

    assertEquals(
      "exactly the nested sibling is restored, named as the interpreted bytecode references it",
      setOf(RESTORED_PROVIDE),
      names(out),
    )
    val restored = read(out, RESTORED_PROVIDE)!!
    assertEquals("the concrete supertype must survive the rename", BASE, restored.superName)
  }

  // ─── 2. descriptor consistency: what a runtime name-alias could never do ──────────────────

  @Test fun `restores a captured-outer nested class with every descriptor rewritten`() {
    // kotlinc types an anonymous object's captured outer as the class that lexically contains it,
    // and after the split that is the sibling: `this$0 : LOwner_INTERP;`, `<init>(LOwner_INTERP;)V`.
    // The interpreted body (whose constant pool BytecodeExtractorTask already renamed) calls
    // `Owner$_INTERP$provide$1.<init>(LOwner;)V` with a real `Owner`. Both sides must agree.
    val classes = compileOutput {
      write(
        this,
        "$OWNER_INTERP\$provide$1",
        classBytes(
          internalName = "$OWNER_INTERP\$provide$1",
          superName = BASE,
          ctorDesc = "(L$OWNER_INTERP;)V",
          captureFieldType = "L$OWNER_INTERP;",
        ),
      )
    }

    val restored = read(run(classes), RESTORED_PROVIDE)!!

    assertEquals("constructor parameter must be the USER class", "(L$OWNER;)V", restored.methods.single().desc)
    assertEquals("capture field must be the USER class", "L$OWNER;", restored.fields.single().desc)
    assertFalse(
      "no reference to the raw sibling may survive anywhere in the restored class",
      restored.name.contains(OWNER_INTERP) ||
        restored.superName.orEmpty().contains(OWNER_INTERP) ||
        restored.methods.any { it.desc.contains(OWNER_INTERP) } ||
        restored.fields.any { it.desc.contains(OWNER_INTERP) },
    )
  }

  // ─── 3. the carrier path must not be stolen ───────────────────────────────────────────────

  @Test fun `a kotlinc-synthetic lambda base is never restored`() {
    // `Owner_INTERP$lam$1 extends kotlin.jvm.internal.Lambda` is a compiler-synthesised carrier: its
    // only correct representation is the InterpreterInstance, whose getReceiver/getArity/
    // invokeSuspend emulation is what drives a DEX/classpath-stripped Compose lambda. Restoring it
    // would silently select the real-instance path and break that; the AGP leg refuses it for the
    // same reason, via the same shared set.
    val classes = compileOutput {
      write(this, "$OWNER_INTERP\$lam$1", classBytes("$OWNER_INTERP\$lam$1", LAMBDA_BASE))
    }

    assertEquals("nothing may be restored for a carrier-eligible super", emptySet<String>(), names(run(classes)))
  }

  @Test fun `every carrier-eligible super is refused, and the set is shared with the AGP leg`() {
    val classes = compileOutput {
      ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS.forEachIndexed { i, superName ->
        write(this, "$OWNER_INTERP\$c$i", classBytes("$OWNER_INTERP\$c$i", superName))
      }
    }

    assertEquals(emptySet<String>(), names(run(classes)))
    assertTrue(
      "the JVM leg must read the same set the AGP transform reads",
      "java/lang/Object" in ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS &&
        LAMBDA_BASE in ClassFileAsmUtils.CARRIER_ELIGIBLE_ART_SUPERS,
    )
  }

  // ─── 4. the top-level sibling must never reach the classpath ──────────────────────────────

  @Test fun `the top-level sibling itself is never restored, even with a non-carrier super`() {
    // `Foo_INTERP` is an interface-stripped, Object-supered shell. Emitting a second `Foo.class`
    // would shadow the real dispatch-stub class and break the app outright, so the nested-only guard
    // must hold independently of the superclass gate.
    val classes = compileOutput {
      write(this, "$PKG/Solo_INTERP", classBytes("$PKG/Solo_INTERP", BASE))
      write(this, "$PKG/Solo", classBytes("$PKG/Solo", "java/lang/Object"))
    }

    val out = run(classes)
    assertFalse("the renamed top-level sibling must not be emitted", "$PKG/Solo" in names(out))
    assertEquals(emptySet<String>(), names(out))
  }

  // ─── 5. the build-side guards, mirrored ───────────────────────────────────────────────────

  @Test fun `a hand-written _INTERP class with no owner is left alone`() {
    // Same genuine-sibling guard as BytecodeExtractorTask and the AGP transform: no `Zed` class in
    // the compile output means `Zed_INTERP` is the user's own declaration, not our sibling.
    val classes = compileOutput {
      write(this, "$PKG/Zed_INTERP\$inner$1", classBytes("$PKG/Zed_INTERP\$inner$1", BASE))
    }

    assertEquals(emptySet<String>(), names(run(classes)))
  }

  @Test fun `an owner class with the same tail is a different class, and both survive`() {
    // `Owner` keeps a member native that shares the copied member's name, so it compiles its own `Owner$keep$1`.
    // That is not the sibling's class "already emitted"; it is another class, and it stays where it is.
    val classes = compileOutput {
      write(this, "$OWNER_INTERP\$keep$1", classBytes("$OWNER_INTERP\$keep$1", BASE))
      write(this, "$OWNER\$keep$1", classBytes("$OWNER\$keep$1", BASE))
    }

    assertEquals(setOf("$OWNER\$_INTERP\$keep$1"), names(run(classes)))
  }

  @Test fun `a compile-output class already holding the restored name is never overwritten`() {
    val classes = compileOutput {
      write(this, "$OWNER_INTERP\$keep$1", classBytes("$OWNER_INTERP\$keep$1", BASE))
      write(this, "$OWNER\$_INTERP\$keep$1", classBytes("$OWNER\$_INTERP\$keep$1", BASE))
    }

    assertEquals("the restore output must not shadow a class of the same name", emptySet<String>(), names(run(classes)))
  }

  @Test fun `stale output from a prior run is cleared`() {
    val classes = compileOutput {
      write(this, "$OWNER_INTERP\$provide$1", classBytes("$OWNER_INTERP\$provide$1", BASE))
    }
    val out = tmp.newFolder("out-stale")
    write(out, "$PKG/Gone\$x$1", byteArrayOf(1, 2, 3))

    val t = task()
    t.compiledClassDirs.from(classes)
    t.outputDir.set(out)
    t.restore()

    assertEquals(
      "a class that stopped qualifying must not linger on the runtime classpath",
      setOf(RESTORED_PROVIDE),
      names(out),
    )
  }

  @Test fun `an empty compile output is a no-op, never a failure`() {
    val out = run(tmp.newFolder("empty-classes"))
    assertEquals(emptySet<String>(), names(out))
  }
}
