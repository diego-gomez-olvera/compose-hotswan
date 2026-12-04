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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.util.jar.JarFile

/**
 * The Kotlin consumer floor and ceiling gate.
 *
 * ### Why this exists
 * HotSwan's compiler plugins are compiled against `kotlin-compiler-embeddable` at `libs.versions.kotlin`
 * but are loaded into whatever kotlinc the consumer runs, which may be as old as
 * `libs.versions.kotlin-consumer-floor` (2.3.21). Nothing else in the build checks that direction: the
 * compile resolves against the newer compiler, the unit suite runs on it, the jar publishes, and the first
 * symptom is a `NoSuchFieldError` / `NoSuchMethodError` / `ClassCastException` inside a consumer's build.
 * For example, Kotlin 2.4 rewrote `CompilerConfigurationKey` from Java to Kotlin, so
 * `CompilerConfigurationKey.create(…)` compiles to a `Companion` field access that does not exist on 2.3.x.
 *
 * ### What it does
 * Reads (never loads: loading would resolve against the newer compiler already on this test's classpath)
 * every class this module and `:interpreter-compiler-pre` emit, collects every `org.jetbrains.kotlin.*` /
 * `kotlin.*` symbol they reference, and resolves each one against the floor compiler's own class files.
 * A reference that cannot be resolved there is a guaranteed runtime failure on a 2.3.x consumer.
 *
 * The same scan runs against the newest supported compiler, `libs.versions.kotlin-consumer-ceiling`: Kotlin 2.5
 * removed `IrPluginContext.getMessageCollector()` and changed `hasDefaultValue`'s signature, so a plugin built
 * against 2.4 failed every 2.5 consumer's compile with an internal compiler error.
 *
 * ### Reading a failure
 * The fix is never "lower the floor". It is to reach the moved API in a version-agnostic way: a by-name
 * reflective lookup (`IrOrigins`, `registerExtensionCompat`, `IrAnnotationCompat`), or a different source
 * form whose descriptor is identical in both versions (the `CompilerConfigurationKey(String)` constructor).
 */
class ConsumerFloorLinkageTest {

  private data class ClassInfo(
    val name: String,
    val superName: String?,
    val interfaces: List<String>,
    val methods: Set<Pair<String, String>>,
    val fields: Set<Pair<String, String>>,
  )

  private data class Ref(
    val kind: String,
    val owner: String,
    val name: String,
    val desc: String,
    val from: String,
  )

  @Test
  fun `every kotlin compiler symbol resolves against the supported consumer floor`() {
    assertEveryRefResolves("hotswan.floorCompilerJars", "the supported Kotlin consumer floor")
  }

  @Test
  fun `every kotlin compiler symbol resolves against the newest supported kotlin`() {
    assertEveryRefResolves("hotswan.ceilingCompilerJars", "the newest supported Kotlin")
  }

  /** The oldest Kotlin the README promises (`ConsumerKotlinFloor.MIN_LINKABLE_KOTLIN_VERSION`), one patch below the floor. */
  @Test
  fun `every kotlin compiler symbol resolves against the oldest linkable kotlin`() {
    assertEveryRefResolves("hotswan.linkableFloorCompilerJars", "the oldest linkable Kotlin (2.3.20)")
  }

  /** The first 2.4 release: the README promises every 2.4.x, and the catalog compiles against a later patch. */
  @Test
  fun `every kotlin compiler symbol resolves against the first 2_4 release`() {
    assertEveryRefResolves("hotswan.first24CompilerJars", "Kotlin 2.4.0")
  }

  private fun assertEveryRefResolves(property: String, line: String) {
    val floorJars = jarsFrom(property)
    assertTrue(
      "compiler jars for $line not supplied — the gate would be vacuous. " +
        "Expected -D$property from interpreter-compiler/build.gradle.kts",
      floorJars.isNotEmpty(),
    )

    val floorIndex = HashMap<String, ClassInfo>()
    floorJars.forEach { jar -> indexJar(jar) { info -> floorIndex.putIfAbsent(info.name, info) } }
    assertTrue(
      "compiler index for $line is implausibly small (${floorIndex.size}) — probe is broken",
      floorIndex.size > 10_000,
    )

    // Scan only HotSwan's own classes. `consumerFloorScanTargets` resolves whole project dependencies, so
    // the raw file set also contains kotlin-stdlib and annotations jars; without this filter the
    // non-vacuity check below could be satisfied by the stdlib alone even if every HotSwan module silently
    // dropped out of the scan.
    val scanned = ArrayList<Pair<ClassInfo, List<Ref>>>()
    scanTargets().forEach { root ->
      collectRefs(root) { if (it.first.name.startsWith(OUR_PACKAGE)) scanned += it }
    }

    // Non-vacuity by name, not by count. A count is satisfiable by accident; these four classes are the
    // registration/annotation seams that differ between 2.3.x and 2.4.x, one per module the gate is
    // responsible for. If a module stops being scanned, this fails loudly instead of quietly shrinking the
    // covered surface.
    val scannedNames = scanned.mapTo(HashSet()) { it.first.name }
    // The class-reference half is not vacuous either: a type the compiler plugin only tests with `is` must be seen.
    val classRefs = scanned.flatMap { (_, refs) -> refs.filter { it.kind == "class" }.map { it.owner } }.toSet()
    assertTrue(
      "$MUST_SEE_CLASS_REF was not collected as a class reference; the type-reference scan lost coverage",
      MUST_SEE_CLASS_REF in classRefs,
    )
    MUST_SCAN.forEach { required ->
      assertTrue(
        "$required was not scanned — the gate silently lost coverage of its module. " +
          "Check `consumerFloorScanTargets` in interpreter-compiler/build.gradle.kts. " +
          "Scanned ${scanned.size} HotSwan classes.",
        required in scannedNames,
      )
    }

    val unresolved = ArrayList<Ref>()
    scanned.forEach { (_, refs) ->
      refs.forEach { ref ->
        if (WATCHED_PREFIXES.none { ref.owner.startsWith(it) }) return@forEach
        when (resolve(floorIndex, ref)) {
          Resolution.ABSENT, Resolution.NO_CLASS -> unresolved += ref
          // UNKNOWN = the hierarchy walk left the floor index into the JDK
          // (java.lang.Enum.ordinal, java.util.ArrayList.get, …). Absence cannot be
          // proven there, so treating it as a failure would report phantom breakages.
          Resolution.FOUND, Resolution.UNKNOWN -> Unit
        }
      }
    }

    if (unresolved.isNotEmpty()) {
      val detail = unresolved
        .distinctBy { "${it.kind}|${it.owner}|${it.name}|${it.desc}" }
        .joinToString("\n") { "  [${it.kind}] ${it.owner}.${it.name}${it.desc}\n      <- ${it.from}" }
      fail(
        "${unresolved.size} symbol(s) referenced by the HotSwan compiler plugins do NOT exist on " +
          "$line. Each is a runtime failure inside a consumer " +
          "build that this project's own compile, unit suite and publish all report green:\n" +
          detail,
      )
    }
  }

  // ── plumbing ────────────────────────────────────────────────────────────────────────────────

  private enum class Resolution { FOUND, ABSENT, UNKNOWN, NO_CLASS }

  private fun resolve(
    index: Map<String, ClassInfo>,
    ref: Ref,
    owner: String = ref.owner,
    seen: MutableSet<String> = HashSet(),
    top: Boolean = true,
  ): Resolution {
    if (ref.kind == "class") return if (owner in index) Resolution.FOUND else Resolution.NO_CLASS
    if (!seen.add(owner)) return Resolution.ABSENT
    val info = index[owner] ?: return if (top) Resolution.NO_CLASS else Resolution.UNKNOWN
    val bag = if (ref.kind == "method") info.methods else info.fields
    if (ref.name to ref.desc in bag) return Resolution.FOUND
    var sawUnknown = false
    (listOfNotNull(info.superName) + info.interfaces).forEach { parent ->
      if (parent == "java/lang/Object") return@forEach
      when (resolve(index, ref, parent, seen, top = false)) {
        Resolution.FOUND -> return Resolution.FOUND
        Resolution.UNKNOWN, Resolution.NO_CLASS -> sawUnknown = true
        Resolution.ABSENT -> Unit
      }
    }
    return if (sawUnknown) Resolution.UNKNOWN else Resolution.ABSENT
  }

  private fun jarsFrom(property: String): List<File> =
    System.getProperty(property).orEmpty()
      .split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map(::File)
      .filter { it.exists() }

  /** This module's own compiled output plus every jar handed over by `consumerFloorScanTargets`. */
  private fun scanTargets(): List<File> {
    val own = File(
      InterpreterCommandLineProcessor::class.java.protectionDomain.codeSource.location.toURI(),
    )
    return (listOf(own) + jarsFrom("hotswan.floorScanJars")).filter { it.exists() }
  }

  private fun indexJar(jar: File, sink: (ClassInfo) -> Unit) {
    JarFile(jar).use { jf ->
      jf.entries().asSequence()
        .filter { !it.isDirectory && it.name.endsWith(".class") }
        .forEach { entry ->
          runCatching { jf.getInputStream(entry).use { readClass(it.readBytes(), null) } }
            .getOrNull()?.let { sink(it.first) }
        }
    }
  }

  private fun collectRefs(root: File, sink: (Pair<ClassInfo, List<Ref>>) -> Unit) {
    val bytesSeq: Sequence<Pair<String, ByteArray>> = if (root.isDirectory) {
      root.walkTopDown().filter { it.isFile && it.extension == "class" }
        .map { it.path to it.readBytes() }
    } else {
      JarFile(root).use { jf ->
        jf.entries().asSequence()
          .filter { !it.isDirectory && it.name.endsWith(".class") }
          .map { e -> ("${root.name}!${e.name}") to jf.getInputStream(e).use { s -> s.readBytes() } }
          .toList()
      }.asSequence()
    }
    bytesSeq.forEach { (label, bytes) ->
      runCatching { readClass(bytes, label) }.getOrNull()?.let(sink)
    }
  }

  private fun readClass(bytes: ByteArray, label: String?): Pair<ClassInfo, List<Ref>> {
    var name = ""
    var superName: String? = null
    var interfaces: List<String> = emptyList()
    val methods = HashSet<Pair<String, String>>()
    val fields = HashSet<Pair<String, String>>()
    val refs = ArrayList<Ref>()

    // A class named by a type instruction, a class literal, a catch type or the class's own supertypes: absent
    // on a consumer's compiler, it fails as `NoClassDefFoundError` where only methods and fields were checked.
    fun classRef(typeOrDescriptor: String, from: String) {
      val type = if (typeOrDescriptor.startsWith("[") || typeOrDescriptor.endsWith(";")) {
        Type.getType(typeOrDescriptor).let { if (it.sort == Type.ARRAY) it.elementType else it }
          .takeIf { it.sort == Type.OBJECT }?.internalName ?: return
      } else {
        typeOrDescriptor
      }
      refs += Ref("class", type, "", "", from)
    }
    val visitor = object : ClassVisitor(Opcodes.ASM9) {
      override fun visit(
        version: Int,
        access: Int,
        n: String,
        signature: String?,
        sup: String?,
        ifaces: Array<out String>?,
      ) {
        name = n
        superName = sup
        interfaces = ifaces?.toList() ?: emptyList()
        if (label != null) (listOfNotNull(sup) + interfaces).forEach { classRef(it, label) }
      }

      override fun visitField(
        access: Int,
        n: String,
        desc: String,
        signature: String?,
        value: Any?,
      ) = null.also { fields += n to desc }

      override fun visitMethod(
        access: Int,
        n: String,
        desc: String,
        signature: String?,
        exceptions: Array<out String>?,
      ): MethodVisitor? {
        methods += n to desc
        if (label == null) return null
        return object : MethodVisitor(Opcodes.ASM9) {
          override fun visitMethodInsn(
            op: Int,
            owner: String,
            mn: String,
            md: String,
            itf: Boolean,
          ) {
            if (!owner.startsWith("[")) refs += Ref("method", owner, mn, md, label)
          }

          override fun visitFieldInsn(op: Int, owner: String, fn: String, fd: String) {
            if (!owner.startsWith("[")) refs += Ref("field", owner, fn, fd, label)
          }

          override fun visitTypeInsn(op: Int, type: String) = classRef(type, label)

          override fun visitLdcInsn(value: Any?) {
            if (value is Type && (value.sort == Type.OBJECT || value.sort == Type.ARRAY)) classRef(value.descriptor, label)
          }

          override fun visitTryCatchBlock(start: Label, end: Label, handler: Label, type: String?) {
            if (type != null) classRef(type, label)
          }
        }
      }
    }
    ClassReader(bytes).accept(visitor, ClassReader.SKIP_FRAMES)
    return ClassInfo(name, superName, interfaces, methods, fields) to refs
  }

  private companion object {
    val WATCHED_PREFIXES = listOf("org/jetbrains/kotlin/", "kotlin/")

    const val OUR_PACKAGE = "com/skydoves/compose/hotswan/"

    /** Referenced only by `is` (ClassSplitter's callable-reference guard), so only the class-reference scan sees it. */
    const val MUST_SEE_CLASS_REF = "org/jetbrains/kotlin/ir/expressions/IrRichFunctionReference"

    /** One registration seam per module the gate is responsible for. See the assertion above. */
    val MUST_SCAN = listOf(
      "com/skydoves/compose/hotswan/interpreter/compiler/InterpreterCompilerPluginRegistrar",
      "com/skydoves/compose/hotswan/interpreter/compiler/pre/InterpreterPreCompilerPluginRegistrar",
    )
  }
}
