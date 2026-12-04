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
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.work.FileChange
import org.gradle.work.InputChanges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.util.jar.JarFile

/**
 * Classes generated inside a rewritten method's compiled twin (#30) reach no push, baseline, digest or
 * coroutine shim, and stay in the DEX as compiled.
 *
 * The twin keeps the method working where no dispatcher exists (Compose Preview); on a device the method always
 * dispatches and these classes never load. Before they were told apart, an edit pushed them: a sample app's
 * `$$inlined$itemsIndexed$default$4` of the kept body was swapped in beside the sibling's live copy and reported a
 * structural change of its own, and a changed function-reference class is refused, which reports the save as partial.
 *
 * The names are the ones `CompiledBodyFallbackTest` (interpreter-compiler) observes kotlinc emit, frozen here. Each
 * filtered shape has a control that differs only in not being the twin's, so a filter that drops everything fails.
 */
class CompiledFallbackClassFilterTest {

  @get:Rule val tmp = TemporaryFolder()

  private companion object {
    const val PKG = "com/example"
    const val OWNER_KT = "$PKG/OwnerKt"
    const val SIBLING_KT = "$PKG/OwnerKt_INTERP"
    const val SUSPEND_LAMBDA = "kotlin/coroutines/jvm/internal/SuspendLambda"
    const val OBJECT = "java/lang/Object"

    /** Inside the twin: a suspend lambda, an anonymous object, and a `$$inlined$` copy inside one of its lambdas. */
    const val FALLBACK_COROUTINE = "$OWNER_KT\$f\$hotswanCompiled\$1"
    const val FALLBACK_OBJECT = "$OWNER_KT\$f\$hotswanCompiled\$2"
    const val FALLBACK_INLINED = "$OWNER_KT\$f_hotswanCompiled\$lambda\$0\$\$inlined\$items\$1"

    /** A value-class parameter mangles the twin: `CompiledBodyFallbackTest` observes these spellings. */
    const val FALLBACK_MANGLED_INLINED = "$OWNER_KT\$f\$hotswanCompiled-kYxFqcQ\$\$inlined\$viaRunner\$1"
    const val FALLBACK_MANGLED_LAMBDA_INLINED = "$OWNER_KT\$f_hotswanCompiled_kYxFqcQ\$lambda\$0\$\$inlined\$items\$1"

    /** A per-class synthetic of the kept body (a `when` over an enum), not named after the twin. */
    const val FALLBACK_WHEN = "$OWNER_KT\$WhenMappings"

    /** The same shapes in a method left native: live code, which must still ship. */
    const val LIVE_COROUTINE = "$OWNER_KT\$native\$1"
    const val LIVE_OBJECT = "$OWNER_KT\$native\$2"
    const val LIVE_WHEN = "$PKG/LiveKt\$WhenMappings"

    val FULL_RUN = object : InputChanges {
      override fun isIncremental(): Boolean = false
      override fun getFileChanges(parameter: FileCollection): Iterable<FileChange> = emptyList()
      override fun getFileChanges(parameter: Provider<out FileSystemLocation>): Iterable<FileChange> = emptyList()
    }
  }

  private fun cls(name: String, superName: String = OBJECT, build: ClassNode.() -> Unit = {}): ByteArray =
    ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER or Opcodes.ACC_FINAL
      this.name = name
      this.superName = superName
      sourceFile = "Owner.kt"
      build()
    }.let { cn -> ClassWriter(ClassWriter.COMPUTE_MAXS).also { cn.accept(it) }.toByteArray() }

  private fun ClassNode.staticNull(name: String) {
    methods.add(
      MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "()Ljava/lang/Object;", null, null).apply {
        instructions.add(InsnNode(Opcodes.ACONST_NULL))
        instructions.add(InsnNode(Opcodes.ARETURN))
      },
    )
  }

  /** A local class of [OWNER_KT]; a coroutine gets the `invokeSuspend` the shim rewrites. */
  private fun local(name: String, superName: String, enclosingMethod: String): ByteArray = cls(name, superName) {
    outerClass = OWNER_KT
    outerMethod = enclosingMethod
    outerMethodDesc = "()Ljava/lang/Object;"
    val coroutine = superName == SUSPEND_LAMBDA
    methods.add(
      MethodNode(0, "<init>", if (coroutine) "(Lkotlin/coroutines/Continuation;)V" else "()V", null, null).apply {
        instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
        if (coroutine) {
          instructions.add(InsnNode(Opcodes.ICONST_1))
          instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
          instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "(ILkotlin/coroutines/Continuation;)V", false))
        } else {
          instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false))
        }
        instructions.add(InsnNode(Opcodes.RETURN))
      },
    )
    if (coroutine) {
      methods.add(
        MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null).apply {
          instructions.add(InsnNode(Opcodes.ACONST_NULL))
          instructions.add(InsnNode(Opcodes.ARETURN))
        },
      )
    }
  }

  /** `GETSTATIC <owner>.mapping:[I; POP; ACONST_NULL; ARETURN`, how a lowered `when` reads its mapping. */
  private fun ClassNode.readsMapping(name: String, owner: String) {
    methods.add(
      MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "()Ljava/lang/Object;", null, null).apply {
        instructions.add(org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC, owner, "mapping", "[I"))
        instructions.add(InsnNode(Opcodes.POP))
        instructions.add(InsnNode(Opcodes.ACONST_NULL))
        instructions.add(InsnNode(Opcodes.ARETURN))
      },
    )
  }

  private fun mappings(name: String): ByteArray = cls(name) {
    fields.add(org.objectweb.asm.tree.FieldNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "mapping", "[I", null, null))
  }

  private fun compileOutput(root: File) {
    fun write(name: String, bytes: ByteArray) = root.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    write(
      OWNER_KT,
      cls(OWNER_KT) {
        listOf("f", "native", "access\$live", "access\$f_hotswanCompiled\$lambda\$0", "access\$f_hotswanCompiled_kYxFqcQ\$lambda\$0")
          .forEach { staticNull(it) }
        readsMapping("f\$hotswanCompiled-kYxFqcQ", FALLBACK_WHEN)
      },
    )
    write(SIBLING_KT, cls(SIBLING_KT) { staticNull("f") })
    write(FALLBACK_WHEN, mappings(FALLBACK_WHEN))
    write("$PKG/LiveKt", cls("$PKG/LiveKt") { readsMapping("live", LIVE_WHEN) })
    write(LIVE_WHEN, mappings(LIVE_WHEN))
    write(FALLBACK_COROUTINE, local(FALLBACK_COROUTINE, SUSPEND_LAMBDA, "f\$hotswanCompiled"))
    write(FALLBACK_OBJECT, local(FALLBACK_OBJECT, OBJECT, "f\$hotswanCompiled"))
    write(FALLBACK_INLINED, local(FALLBACK_INLINED, OBJECT, "f\$hotswanCompiled"))
    write(FALLBACK_MANGLED_INLINED, local(FALLBACK_MANGLED_INLINED, OBJECT, "f\$hotswanCompiled-kYxFqcQ"))
    write(FALLBACK_MANGLED_LAMBDA_INLINED, local(FALLBACK_MANGLED_LAMBDA_INLINED, SUSPEND_LAMBDA, "f\$hotswanCompiled-kYxFqcQ"))
    write(LIVE_COROUTINE, local(LIVE_COROUTINE, SUSPEND_LAMBDA, "native"))
    write(LIVE_OBJECT, local(LIVE_OBJECT, OBJECT, "native"))
  }

  private fun classesIn(root: File): Set<String> =
    root.walkTopDown().filter { it.isFile && it.extension == "class" }
      .map { it.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class") }.toSet()

  private class Shipped(
    val userClasses: Set<String>,
    val coroutineOriginals: Set<String>,
    val coroutineShims: Set<String>,
    val assetsAndDigests: String,
    val dex: Set<String>,
  )

  private fun pipeline(): Shipped {
    val projectDir = tmp.newFolder()
    val compiled = projectDir.resolve("classes").also { compileOutput(it) }
    val out = tmp.newFolder()
    val project = ProjectBuilder.builder().withProjectDir(projectDir).build()
    project.tasks.register("extractUnderTest", BytecodeExtractorTask::class.java).get().apply {
      sourceClassDirs.from(compiled)
      outputDir.set(out.resolve("interp"))
      versionName.set("test")
      interpClassSuffix.set("_INTERP")
      extraUserClassesOutputDir.set(out.resolve("interp-userclasses"))
      crossModuleChangedOutputDir.set(out.resolve("interp-crossmodule"))
      shapeFingerprintFile.set(out.resolve("shape-fingerprint.txt"))
      emittedFingerprintFile.set(out.resolve("emitted-fingerprint.txt"))
      mergeCacheDir.set(out.resolve("merge-cache"))
    }.extract()
    project.tasks.register("shimUnderTest", SuspendLambdaShimRewriteTask::class.java).get().apply {
      sourceClassDirs.from(compiled)
      shimRewriteEnabled.set(true)
      originalsOutputDir.set(out.resolve("interp-coroutine"))
      rewrittenOutputDir.set(out.resolve("coroutine-shim"))
    }.rewrite(FULL_RUN)
    project.tasks.register("packageUnderTest", PackageInterpAssetsTask::class.java).get().apply {
      interpClassDir.set(out.resolve("interp"))
      interpCoroutineDir.set(out.resolve("interp-coroutine"))
      userClassesDir.set(out.resolve("interp-userclasses"))
      digestIndexName.set("app-debug")
      outputDir.set(out.resolve("assets"))
    }.pack()
    project.tasks.register("transformUnderTest", HotswanClassTransformTask::class.java).get().apply {
      inputJars.set(emptyList())
      inputDirs.add(project.layout.projectDirectory.dir("classes"))
      coroutineShimDir.set(out.resolve("coroutine-shim"))
      dispatchRewriteEnabled.set(true)
      outputJar.set(out.resolve("dex/classes.jar"))
    }.transform()
    val assets = out.resolve("assets").walkTopDown().filter { it.isFile }
      .joinToString("\n") { it.relativeTo(out).invariantSeparatorsPath + "\n" + it.readBytes().toString(Charsets.ISO_8859_1) }
    val dex = JarFile(out.resolve("dex/classes.jar")).use { jar ->
      jar.entries().toList().filter { it.name.endsWith(".class") }.map { it.name.removeSuffix(".class") }.toSet()
    }
    return Shipped(
      classesIn(out.resolve("interp-userclasses")),
      classesIn(out.resolve("interp-coroutine")),
      classesIn(out.resolve("coroutine-shim")),
      assets,
      dex,
    )
  }

  @Test fun `the name test matches what kotlinc emits inside the twin, and nothing live`() {
    for (n in listOf(FALLBACK_COROUTINE, FALLBACK_OBJECT, FALLBACK_INLINED, FALLBACK_MANGLED_INLINED, FALLBACK_MANGLED_LAMBDA_INLINED, "$PKG/Owner\$bar\$hotswanCompiled\$1\$1")) {
      assertTrue(n, ClassFileAsmUtils.isCompiledFallbackClass(n))
    }
    for (n in listOf(LIVE_COROUTINE, LIVE_OBJECT, "$SIBLING_KT\$f\$1", "$PKG/OwnerKt\$f\$1", "$PKG/hotswanCompiled\$x/Owner", "$PKG/Owner\$hotswanCompiledX\$1", "$PKG/OwnerKt_INTERP\$f-kYxFqcQ\$\$inlined\$viaRunner\$1")) {
      assertFalse(n, ClassFileAsmUtils.isCompiledFallbackClass(n))
    }
    assertTrue(ClassFileAsmUtils.isCompiledFallbackMethod("f\$hotswanCompiled"))
    assertTrue(ClassFileAsmUtils.isCompiledFallbackMethod("f_hotswanCompiled\$lambda\$0"))
    assertTrue(ClassFileAsmUtils.isCompiledFallbackMethod("f\$hotswanCompiled-kYxFqcQ"))
    assertTrue(ClassFileAsmUtils.isCompiledFallbackMethod("f_hotswanCompiled_kYxFqcQ\$lambda\$0"))
    assertTrue(ClassFileAsmUtils.isCompiledFallbackMethod("access\$f_hotswanCompiled_kYxFqcQ\$lambda\$0"))
    assertFalse(ClassFileAsmUtils.isCompiledFallbackMethod("f-kYxFqcQ"))
    assertFalse(ClassFileAsmUtils.isCompiledFallbackMethod("f\$lambda\$0"))
  }

  @Test fun `a class of the twin reaches no push, baseline, digest or shim, and stays in the DEX as compiled`() {
    val s = pipeline()
    val fallback = setOf(FALLBACK_COROUTINE, FALLBACK_OBJECT, FALLBACK_INLINED, FALLBACK_MANGLED_INLINED, FALLBACK_MANGLED_LAMBDA_INLINED, FALLBACK_WHEN)
    assertEquals("verbatim push and digest set", setOf(LIVE_COROUTINE, LIVE_OBJECT, LIVE_WHEN, "$PKG/LiveKt"), s.userClasses)
    assertEquals("coroutine originals shipped to the runtime", setOf(LIVE_COROUTINE), s.coroutineOriginals)
    assertEquals("coroutine shims substituted into the DEX", setOf(LIVE_COROUTINE), s.coroutineShims)
    for (n in fallback) {
      assertFalse("$n must not reach the assets or digests", n.substringAfterLast('/') in s.assetsAndDigests)
      assertTrue("$n stays in the DEX as compiled", n in s.dex)
    }
    assertTrue("control: the live object is digested", LIVE_OBJECT.substringAfterLast('/') in s.assetsAndDigests)
    assertFalse("the twin lambdas' accessors are not merged into the baseline", "access\$f_hotswanCompiled" in s.assetsAndDigests)
    assertTrue("control: a live accessor is", "access\$live" in s.assetsAndDigests)
  }
}
