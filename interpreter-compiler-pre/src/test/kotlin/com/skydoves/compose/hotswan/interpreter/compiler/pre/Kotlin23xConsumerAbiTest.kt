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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import java.io.File
import java.io.InputStream
import java.util.jar.JarFile

/**
 * Checks that the compiler plugins, built against Kotlin 2.4.21, still link against a Kotlin 2.3.21
 * compiler, i.e. that 2.3.x consumers remain supported.
 *
 * `:interpreter-compiler` and `:interpreter-compiler-pre` take `kotlin-compiler-embeddable` as
 * `compileOnly`. A 2.3.x consumer therefore loads the artifact compiled here against 2.4.21 and links it
 * against their 2.3.21 compiler. Nothing in the ordinary build exercises that pairing, and the failure mode
 * is a `NoSuchMethodError` in the consumer's build, long after release.
 *
 * The API does move between the two compilers. Two examples:
 *  - `CompilerPluginRegistrar.ExtensionStorage.registerExtension` is
 *    `(ProjectExtensionDescriptor;Object)V` on 2.3.21 but `(ExtensionPointDescriptor;Object)V` on
 *    2.4.10: a hard break, neutralized by [registerExtensionCompat]'s by-name reflection.
 *  - `IrAnnotationContainer.annotations` was retyped `List<IrConstructorCall>` → `List<IrAnnotation>`,
 *    but both erase to `()Ljava/util/List;`, so it needs no shim at all (see [IrAnnotationCompat]).
 *
 * Telling those two apart by reading source is error-prone, so this test reads the real bytecode and
 * resolves every referenced member against a real 2.3.21 jar.
 *
 * Every `org.jetbrains.kotlin.*` method/field reference in the shipped plugin classes must resolve, with a
 * matching descriptor, somewhere in the 2.3.21 type hierarchy. Descriptor matching matters: reading
 * [IrAnnotationCompat] you would check `fromSymbolOwner`, but the compiler actually emits
 * `fromSymbolOwner$default`, a different symbol that has to exist in its own right.
 *
 * Reflective lookups (`Class.forName` + `getMethod` by name) leave no direct bytecode reference and are
 * invisible here by construction, which is what makes reflection the escape hatch for an API that moved,
 * and why this gate does not flag `registerExtensionCompat`.
 *
 * A failure names the exact owner/member/descriptor, so the fix is either "route it through a by-name
 * reflective shim" or "use a member both compilers share".
 */
class Kotlin23xConsumerAbiTest {

  private data class MemberRef(
    val owner: String,
    val name: String,
    val descriptor: String,
    val isMethod: Boolean,
    val referencedFrom: String,
  ) {
    fun render(): String =
      "${owner.replace('/', '.')}#$name$descriptor  (referenced from ${referencedFrom.replace('/', '.')})"
  }

  @Test
  fun `plugin bytecode links against a Kotlin 2_3_21 compiler`() {
    val kotlin23xJars = requiredPathProperty("hotswan.test.kotlin23xCompiler")
    val scanTargets = requiredPathProperty("hotswan.test.abiScanTargets")

    val refs = scanTargets.flatMap { collectKotlinCompilerRefs(it) }.toSortedSet(
      compareBy({ it.owner }, { it.name }, { it.descriptor }),
    )

    // Guard against a vacuous pass: if the scan silently found nothing (wrong path, empty output
    // dir), every assertion below would trivially hold and the gate would be worthless.
    assertTrue(
      "ABI scan found no org.jetbrains.kotlin references at all — the scan targets are wrong " +
        "(looked in: ${scanTargets.joinToString()}). A vacuous pass here would hide real breakage.",
      refs.size > 200,
    )

    val resolver = Kotlin23xResolver(kotlin23xJars)
    val unresolved = refs.filterNot { resolver.resolves(it) }

    if (unresolved.isNotEmpty()) {
      val detail = unresolved.joinToString("\n  ", prefix = "\n  ") { it.render() }
      fail(
        "${unresolved.size} compiler-API member(s) referenced by the shipped plugin bytecode do " +
          "NOT exist in kotlin-compiler-embeddable:2.3.21. A Kotlin 2.3.x consumer would hit " +
          "NoSuchMethodError/NoSuchFieldError at compile time.\n" +
          "Fix by routing the call through a by-name reflective shim (see registerExtensionCompat) " +
          "or by using a member both compilers share.$detail",
      )
    }
  }

  // ── scanning ───────────────────────────────────────────────────────────────────────────────────

  private fun collectKotlinCompilerRefs(target: File): List<MemberRef> {
    val out = mutableListOf<MemberRef>()
    forEachClassFile(target) { name, stream ->
      // HotSwan's own classes only; skip anything vendored in.
      if (!name.startsWith("com/skydoves/")) return@forEachClassFile
      val node = ClassNode().also { ClassReader(stream.readBytes()).accept(it, ClassReader.SKIP_FRAMES) }
      for (method in node.methods) {
        for (insn in method.instructions) {
          when (insn) {
            is MethodInsnNode -> if (isKotlinCompilerOwner(insn.owner)) {
              out += MemberRef(insn.owner, insn.name, insn.desc, isMethod = true, referencedFrom = node.name)
            }
            is FieldInsnNode -> if (isKotlinCompilerOwner(insn.owner)) {
              out += MemberRef(insn.owner, insn.name, insn.desc, isMethod = false, referencedFrom = node.name)
            }
          }
        }
      }
    }
    return out
  }

  /**
   * Only the Kotlin compiler API. `kotlin/...` (stdlib) is excluded: it is a real runtime dependency
   * resolved by the consumer's own toolchain, not a `compileOnly` surface, and the plugin's stdlib usage is
   * not what 2.4 moved. Array pseudo-owners (`[L…;`) are skipped: their members belong to
   * `java/lang/Object`.
   */
  private fun isKotlinCompilerOwner(owner: String): Boolean =
    owner.startsWith("org/jetbrains/kotlin/") && !owner.startsWith("[")

  private fun forEachClassFile(target: File, action: (String, InputStream) -> Unit) {
    when {
      target.isDirectory -> target.walkTopDown()
        .filter { it.isFile && it.extension == "class" }
        .forEach { f ->
          val rel = f.relativeTo(target).path.replace(File.separatorChar, '/').removeSuffix(".class")
          f.inputStream().use { action(rel, it) }
        }

      target.isFile && target.extension == "jar" -> JarFile(target).use { jar ->
        jar.entries().asSequence()
          .filter { !it.isDirectory && it.name.endsWith(".class") }
          .forEach { e ->
            jar.getInputStream(e).use { action(e.name.removeSuffix(".class"), it) }
          }
      }
    }
  }

  private fun requiredPathProperty(key: String): List<File> {
    val raw = System.getProperty(key)
    assertTrue(
      "System property '$key' is not set — the Gradle wiring for this ABI gate is missing.",
      !raw.isNullOrBlank(),
    )
    return raw!!.split(File.pathSeparator).filter { it.isNotBlank() }.map(::File).filter { it.exists() }
  }

  // ── resolution against the real 2.3.21 jar ─────────────────────────────────────────────────────

  /**
   * Resolves members against 2.3.21 by reading class files with ASM rather than reflection, so no
   * 2.3.21 code is ever loaded or initialized into this JVM (which already has 2.4.21 on its
   * classpath; loading both would be ambiguous at best).
   */
  private class Kotlin23xResolver(jars: List<File>) {
    private val openJars = jars.filter { it.isFile }.map { JarFile(it) }
    private val cache = mutableMapOf<String, ClassNode?>()

    private fun classNode(internalName: String): ClassNode? = cache.getOrPut(internalName) {
      val entryName = "$internalName.class"
      openJars.firstNotNullOfOrNull { jar ->
        jar.getJarEntry(entryName)?.let { entry ->
          jar.getInputStream(entry).use { input ->
            ClassNode().also { ClassReader(input.readBytes()).accept(it, ClassReader.SKIP_CODE) }
          }
        }
      }
    }

    fun resolves(ref: MemberRef): Boolean {
      // A class absent from 2.3.21 entirely is a definite break.
      classNode(ref.owner) ?: return false
      return declaresTransitively(ref.owner, ref, mutableSetOf())
    }

    private fun declaresTransitively(
      internalName: String,
      ref: MemberRef,
      seen: MutableSet<String>,
    ): Boolean {
      if (!seen.add(internalName)) return false
      // java.* / kotlin.* supertypes are outside the compiler jar; treat as resolved so that an
      // inherited Object/Any member (toString, equals, …) is not reported as missing.
      if (!internalName.startsWith("org/jetbrains/kotlin/")) return true
      val node = classNode(internalName) ?: return true

      val declared = if (ref.isMethod) {
        node.methods.any { it.name == ref.name && it.desc == ref.descriptor }
      } else {
        node.fields.any { it.name == ref.name && it.desc == ref.descriptor }
      }
      if (declared) return true

      val supers = buildList {
        node.superName?.let { add(it) }
        addAll(node.interfaces.orEmpty())
      }
      return supers.any { declaresTransitively(it, ref, seen) }
    }
  }
}
