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

import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.FileType
import org.gradle.api.provider.Provider
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.work.ChangeType
import org.gradle.work.FileChange
import org.gradle.work.InputChanges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InnerClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.util.jar.JarFile

/**
 * One name must never stand for two classes. A class keeps a member native (a private suspend overload, a generic or
 * inline overload, a default-argument lambda) while the `_INTERP` sibling copies another member with the same name.
 * Kotlin numbers local classes per function name, so both produce a class with the tail `m$1`: `Owner$m$1` on the
 * owning class, `Owner_INTERP$m$1` on the sibling. Renaming the sibling's class into the owning class's namespace would
 * give two different classes one name, and every consumer that resolves a class by name would pick one of the two: the
 * APK baseline (last write wins), the DEX (the sibling's real-object class is dropped), the interpreter's NEW (a name
 * ART can load takes the real-object route), and the delivery record (one hash per name).
 *
 * The fixture is that shape with one class per channel: a carrier-eligible sibling lambda colliding with the owning
 * class's continuation (`m`), a class nested one level deeper on both sides (`m$1`), a real-object sibling class
 * colliding with a same-super class of the owning class (`mk`), a sibling lambda with no counterpart as the control
 * (`solo`), and the same collision on a file facade (`OwnerKt`, `f`). Each class carries its origin in `SourceFile`, which every
 * task carries through untouched, so assertions read origin from the bytes and expected names are frozen here rather
 * than derived from the code under test. Every task is the real task, run over that one compile output.
 */
class SiblingNestedClassNamingTest {

  @get:Rule val tmp = TemporaryFolder()

  private companion object {
    const val PKG = "com/example"
    const val OWNER = "$PKG/Owner"
    const val SIBLING = "$PKG/Owner_INTERP"
    const val OWNER_KT = "$PKG/OwnerKt"
    const val SIBLING_KT = "$PKG/OwnerKt_INTERP"
    const val SUSPEND_LAMBDA = "kotlin/coroutines/jvm/internal/SuspendLambda"
    const val CONTINUATION_IMPL = "kotlin/coroutines/jvm/internal/ContinuationImpl"
    const val LAMBDA = "kotlin/jvm/internal/Lambda"
    const val CONTINUATION = "kotlin/coroutines/Continuation"
    const val THREAD = "java/lang/Thread"
    const val OBJECT = "java/lang/Object"

    /** The sibling's nested classes, by origin, and whether the interpreter must create each one as a carrier. */
    val SIBLING_NESTED = mapOf(
      "sibling:m" to true,
      "sibling:m$1" to true,
      "sibling:mk" to false,
      "sibling:solo" to true,
      "sibling:f" to true,
    )

    /** Everything the owners themselves compile. */
    val OWNER_COMPILED = setOf(OWNER, "$OWNER\$m\$1", "$OWNER\$m\$1\$1", "$OWNER\$mk\$1", OWNER_KT, "$OWNER_KT\$f\$1")

    /** Everything the split compiles for the siblings, under the raw names kotlinc gives them. */
    val RAW_SIBLING = setOf(
      SIBLING,
      "$SIBLING\$m\$1",
      "$SIBLING\$m\$1\$1",
      "$SIBLING\$mk\$1",
      "$SIBLING\$solo\$1",
      SIBLING_KT,
      "$SIBLING_KT\$f\$1",
    )

    /** A full (non-incremental) run, which is what every task sees on a clean build. */
    val FULL_RUN = inputChanges(incremental = false, changes = emptyList())

    fun inputChanges(incremental: Boolean, changes: List<FileChange>) = object : InputChanges {
      override fun isIncremental(): Boolean = incremental
      override fun getFileChanges(parameter: FileCollection): Iterable<FileChange> = changes
      override fun getFileChanges(parameter: Provider<out FileSystemLocation>): Iterable<FileChange> = changes
    }
  }

  // ─── fixture ──────────────────────────────────────────────────────────────────────────────

  private fun classNode(name: String, superName: String, origin: String, interfaces: List<String> = emptyList()) =
    ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER or Opcodes.ACC_FINAL
      this.name = name
      this.superName = superName
      this.interfaces = interfaces.toMutableList()
      sourceFile = origin
    }

  private fun ClassNode.bytes(): ByteArray = ClassWriter(ClassWriter.COMPUTE_MAXS).also { accept(it) }.toByteArray()

  private fun ClassNode.trivialInit() {
    methods.add(
      MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
        instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
        instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false))
        instructions.add(InsnNode(Opcodes.RETURN))
      },
    )
  }

  /** A method returning null; the owners' stub bodies only need to exist for the merge. */
  private fun ClassNode.nullMethod(name: String, desc: String, static: Boolean = false) {
    methods.add(
      MethodNode(Opcodes.ACC_PUBLIC or (if (static) Opcodes.ACC_STATIC else 0), name, desc, null, null).apply {
        instructions.add(InsnNode(Opcodes.ACONST_NULL))
        instructions.add(InsnNode(Opcodes.ARETURN))
      },
    )
  }

  /** `return new <nested>([this][, null])`, how a copied body creates its lambda or anonymous object. */
  private fun ClassNode.creates(method: String, desc: String, nested: String, ctorDesc: String, static: Boolean = false) {
    methods.add(
      MethodNode(Opcodes.ACC_PUBLIC or (if (static) Opcodes.ACC_STATIC else 0), method, desc, null, null).apply {
        instructions.add(TypeInsnNode(Opcodes.NEW, nested))
        instructions.add(InsnNode(Opcodes.DUP))
        if (!static) instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
        if (ctorDesc.contains(CONTINUATION)) instructions.add(InsnNode(Opcodes.ACONST_NULL))
        instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, nested, "<init>", ctorDesc, false))
        instructions.add(InsnNode(Opcodes.ARETURN))
      },
    )
  }

  /** The constructor kotlinc gives a local class: `(L<outer>;[Continuation])V`, or `([Continuation])V` with no capture. */
  private fun ctorDesc(outer: String?, superName: String): String {
    val captured = outer?.let { "L$it;" }.orEmpty()
    val continuation = if (superName == SUSPEND_LAMBDA || superName == CONTINUATION_IMPL) "L$CONTINUATION;" else ""
    return "($captured$continuation)V"
  }

  /**
   * A local class, typed the way kotlinc types it after the split: its capture of the class that lexically contains
   * it is `this$0 : L<outer>;`, and for a sibling-lowered class that outer is the sibling.
   */
  private fun nested(
    name: String,
    outer: String?,
    enclosing: Triple<String, String, String>,
    superName: String,
    origin: String,
    extra: ClassNode.() -> Unit = {},
  ): ByteArray {
    val ctor = ctorDesc(outer, superName)
    val cn = classNode(name, superName, origin, if (superName == SUSPEND_LAMBDA) listOf("kotlin/jvm/functions/Function2") else emptyList())
    cn.outerClass = enclosing.first
    cn.outerMethod = enclosing.second
    cn.outerMethodDesc = enclosing.third
    cn.innerClasses.add(InnerClassNode(name, null, null, Opcodes.ACC_FINAL or Opcodes.ACC_STATIC))
    if (outer != null) cn.fields.add(FieldNode(Opcodes.ACC_FINAL or Opcodes.ACC_SYNTHETIC, "this$0", "L$outer;", null, null))
    cn.methods.add(
      MethodNode(0, "<init>", ctor, null, null).apply {
        var slot = 1
        if (outer != null) {
          instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
          instructions.add(VarInsnNode(Opcodes.ALOAD, slot++))
          instructions.add(FieldInsnNode(Opcodes.PUTFIELD, name, "this$0", "L$outer;"))
        }
        instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
        when (superName) {
          SUSPEND_LAMBDA -> {
            instructions.add(InsnNode(Opcodes.ICONST_2))
            instructions.add(VarInsnNode(Opcodes.ALOAD, slot))
            instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "(IL$CONTINUATION;)V", false))
          }
          CONTINUATION_IMPL -> {
            instructions.add(VarInsnNode(Opcodes.ALOAD, slot))
            instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "(L$CONTINUATION;)V", false))
          }
          LAMBDA -> {
            instructions.add(InsnNode(Opcodes.ICONST_0))
            instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "(I)V", false))
          }
          else -> instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false))
        }
        instructions.add(InsnNode(Opcodes.RETURN))
      },
    )
    if (superName == SUSPEND_LAMBDA || superName == CONTINUATION_IMPL) {
      cn.methods.add(
        MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null).apply {
          instructions.add(InsnNode(Opcodes.ACONST_NULL))
          instructions.add(InsnNode(Opcodes.ARETURN))
        },
      )
    } else {
      cn.methods.add(MethodNode(Opcodes.ACC_PUBLIC, "run", "()V", null, null).apply { instructions.add(InsnNode(Opcodes.RETURN)) })
    }
    cn.extra()
    return cn.bytes()
  }

  /** The compile output the split leaves behind for the colliding shape, with one class per channel. */
  private fun compileOutput(root: File) {
    fun write(name: String, bytes: ByteArray) = root.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    val mDesc = "(Ljava/lang/String;)Ljava/lang/Object;"
    val nativeMDesc = "(Ljava/lang/String;ZL$CONTINUATION;)Ljava/lang/Object;"
    val fDesc = "()Ljava/lang/Object;"

    write(
      OWNER,
      classNode(OWNER, OBJECT, "Owner.kt").apply {
        trivialInit()
        nullMethod("m", mDesc)
        nullMethod("mk", "()Ljava/lang/Thread;")
        nullMethod("solo", "()Ljava/lang/Object;")
        listOf("m", "mk").forEach { innerClasses.add(InnerClassNode("$OWNER\$$it\$1", null, null, Opcodes.ACC_FINAL or Opcodes.ACC_STATIC)) }
      }.bytes(),
    )
    write(
      SIBLING,
      classNode(SIBLING, OBJECT, "Owner.kt").apply {
        trivialInit()
        creates("m", mDesc, "$SIBLING\$m\$1", ctorDesc(SIBLING, SUSPEND_LAMBDA))
        creates("mk", "()Ljava/lang/Thread;", "$SIBLING\$mk\$1", ctorDesc(SIBLING, THREAD))
        creates("solo", "()Ljava/lang/Object;", "$SIBLING\$solo\$1", ctorDesc(SIBLING, SUSPEND_LAMBDA))
        listOf("m", "mk", "solo").forEach {
          innerClasses.add(InnerClassNode("$SIBLING\$$it\$1", null, null, Opcodes.ACC_FINAL or Opcodes.ACC_STATIC))
        }
      }.bytes(),
    )
    // The sibling's copies: a lambda (carrier) that creates a lambda of its own, an anonymous Thread (real object),
    // and a control lambda.
    write(
      "$SIBLING\$m\$1",
      nested("$SIBLING\$m\$1", SIBLING, Triple(SIBLING, "m", mDesc), SUSPEND_LAMBDA, "sibling:m") {
        creates("make", "()Ljava/lang/Object;", "$SIBLING\$m\$1\$1", ctorDesc("$SIBLING\$m\$1", LAMBDA))
        innerClasses.add(InnerClassNode("$SIBLING\$m\$1\$1", null, null, Opcodes.ACC_FINAL or Opcodes.ACC_STATIC))
      },
    )
    write("$SIBLING\$m\$1\$1", nested("$SIBLING\$m\$1\$1", "$SIBLING\$m\$1", Triple("$SIBLING\$m\$1", "make", "()Ljava/lang/Object;"), LAMBDA, "sibling:m$1"))
    write("$SIBLING\$mk\$1", nested("$SIBLING\$mk\$1", SIBLING, Triple(SIBLING, "mk", "()Ljava/lang/Thread;"), THREAD, "sibling:mk"))
    write("$SIBLING\$solo\$1", nested("$SIBLING\$solo\$1", SIBLING, Triple(SIBLING, "solo", "()Ljava/lang/Object;"), SUSPEND_LAMBDA, "sibling:solo"))
    // The owner's native members of the same names: the private suspend overload's continuation (with a class nested in
    // it, numbered the same way), and an anonymous Thread.
    write("$OWNER\$m\$1", nested("$OWNER\$m\$1", OWNER, Triple(OWNER, "m", nativeMDesc), CONTINUATION_IMPL, "owner:m"))
    write("$OWNER\$m\$1\$1", nested("$OWNER\$m\$1\$1", "$OWNER\$m\$1", Triple(OWNER, "m", nativeMDesc), LAMBDA, "owner:m$1"))
    write("$OWNER\$mk\$1", nested("$OWNER\$mk\$1", OWNER, Triple(OWNER, "mk", "(Ljava/lang/Object;)Ljava/lang/Thread;"), THREAD, "owner:mk"))

    // The same collision on a file facade: static members, so no captured outer.
    write(OWNER_KT, classNode(OWNER_KT, OBJECT, "Owner.kt").apply { nullMethod("f", fDesc, static = true) }.bytes())
    write(
      SIBLING_KT,
      classNode(SIBLING_KT, OBJECT, "Owner.kt").apply {
        trivialInit()
        creates("f", fDesc, "$SIBLING_KT\$f\$1", ctorDesc(null, SUSPEND_LAMBDA), static = true)
        innerClasses.add(InnerClassNode("$SIBLING_KT\$f\$1", null, null, Opcodes.ACC_FINAL or Opcodes.ACC_STATIC))
      }.bytes(),
    )
    write("$SIBLING_KT\$f\$1", nested("$SIBLING_KT\$f\$1", null, Triple(SIBLING_KT, "f", fDesc), SUSPEND_LAMBDA, "sibling:f"))
    write("$OWNER_KT\$f\$1", nested("$OWNER_KT\$f\$1", null, Triple(OWNER_KT, "f", "(L$CONTINUATION;)Ljava/lang/Object;"), CONTINUATION_IMPL, "owner:f"))
  }

  // ─── the real pipeline ────────────────────────────────────────────────────────────────────

  private class Outputs(
    val compiled: Map<String, ByteArray>,
    val interp: Map<String, ByteArray>,
    val userClasses: Map<String, ByteArray>,
    val coroutineOriginals: Map<String, ByteArray>,
    val coroutineShims: Map<String, ByteArray>,
    val assets: Map<String, ByteArray>,
    val dex: Map<String, ByteArray>,
    val restored: Map<String, ByteArray>,
  )

  private fun classesIn(root: File): Map<String, ByteArray> =
    root.walkTopDown().filter { it.isFile && it.extension == "class" }
      .associate { it.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class") to it.readBytes() }

  private class Dirs(val projectDir: File, val compiled: File, val out: File) {
    val interp = out.resolve("interp")
    val userClasses = out.resolve("interp-userclasses")
    val originals = out.resolve("interp-coroutine")
    val shims = out.resolve("coroutine-shim")
    val assets = out.resolve("assets")
    val dexJar = out.resolve("dex/classes.jar")
    val restored = out.resolve("jvm-restored-classes")
  }

  private fun shimTask(d: Dirs): SuspendLambdaShimRewriteTask =
    ProjectBuilder.builder().withProjectDir(d.projectDir).build()
      .tasks.register("shimUnderTest", SuspendLambdaShimRewriteTask::class.java).get().apply {
        sourceClassDirs.from(d.compiled)
        shimRewriteEnabled.set(true)
        originalsOutputDir.set(d.originals)
        rewrittenOutputDir.set(d.shims)
      }

  private fun runPipeline(): Pair<Dirs, Outputs> {
    val projectDir = tmp.newFolder()
    val d = Dirs(projectDir, projectDir.resolve("classes").also { compileOutput(it) }, tmp.newFolder())
    val project = ProjectBuilder.builder().withProjectDir(projectDir).build()

    project.tasks.register("extractUnderTest", BytecodeExtractorTask::class.java).get().apply {
      sourceClassDirs.from(d.compiled)
      outputDir.set(d.interp)
      versionName.set("test")
      interpClassSuffix.set("_INTERP")
      extraUserClassesOutputDir.set(d.userClasses)
      crossModuleChangedOutputDir.set(d.out.resolve("interp-crossmodule"))
      shapeFingerprintFile.set(d.out.resolve("shape-fingerprint.txt"))
      emittedFingerprintFile.set(d.out.resolve("emitted-fingerprint.txt"))
      mergeCacheDir.set(d.out.resolve("merge-cache"))
    }.extract()
    shimTask(d).rewrite(FULL_RUN)
    project.tasks.register("packageUnderTest", PackageInterpAssetsTask::class.java).get().apply {
      interpClassDir.set(d.interp)
      interpCoroutineDir.set(d.originals)
      userClassesDir.set(d.userClasses)
      digestIndexName.set("app-debug")
      outputDir.set(d.assets)
    }.pack()
    project.tasks.register("transformUnderTest", HotswanClassTransformTask::class.java).get().apply {
      inputJars.set(emptyList())
      inputDirs.add(project.layout.projectDirectory.dir("classes"))
      coroutineShimDir.set(d.shims)
      dispatchRewriteEnabled.set(true)
      outputJar.set(d.dexJar)
    }.transform()
    project.tasks.register("restoreUnderTest", RestoreNestedInterpClassesTask::class.java).get().apply {
      compiledClassDirs.from(d.compiled)
      outputDir.set(d.restored)
    }.restore()

    val assetBytes = d.assets.resolve(PackageInterpAssetsTask.ASSET_CLASSES_DIR).listFiles().orEmpty()
      .filter { it.name.endsWith(PackageInterpAssetsTask.BYTES_SUFFIX) }
      .associate { it.name.removeSuffix(PackageInterpAssetsTask.BYTES_SUFFIX).replace('.', '/') to it.readBytes() }
    val dexBytes = JarFile(d.dexJar).use { jar ->
      jar.entries().toList().filter { it.name.endsWith(".class") }
        .associate { it.name.removeSuffix(".class") to jar.getInputStream(it).readBytes() }
    }
    return d to Outputs(
      classesIn(d.compiled),
      classesIn(d.interp),
      classesIn(d.userClasses),
      classesIn(d.originals),
      classesIn(d.shims),
      assetBytes,
      dexBytes,
      classesIn(d.restored),
    )
  }

  private fun pipeline(): Outputs = runPipeline().second

  // ─── readers ──────────────────────────────────────────────────────────────────────────────

  private fun originOf(bytes: ByteArray): String? = ClassNode().also { ClassReader(bytes).accept(it, 0) }.sourceFile

  /** Every class name the bytes refer to: header, supertypes, members, descriptors, instructions, inner classes. */
  private fun referencedNames(bytes: ByteArray): Set<String> {
    val seen = LinkedHashSet<String>()
    ClassReader(bytes).accept(
      ClassRemapper(
        ClassWriter(0),
        object : Remapper() {
          override fun map(internalName: String): String = internalName.also { seen += it }
        },
      ),
      0,
    )
    return seen
  }

  /** Origin to name, for the classes in [classes] whose origin is one of the sibling's nested classes. */
  private fun siblingNestedByOrigin(classes: Map<String, ByteArray>): Map<String, String> =
    classes.mapNotNull { (name, bytes) -> originOf(bytes)?.takeIf { it in SIBLING_NESTED }?.let { it to name } }.toMap()

  /** The nested sibling classes the shipped bodies create, as those bodies name them, split by carrier eligibility. */
  private fun createdByShippedBodies(o: Outputs): Map<Boolean, Set<String>> {
    val originByName = siblingNestedByOrigin(o.interp).entries.associate { (origin, name) -> name to origin }
    val created = o.interp.flatMap { (self, bytes) -> referencedNames(bytes).filter { it != self && it in originByName } }.toSet()
    return created.groupBy { SIBLING_NESTED.getValue(originByName.getValue(it)) }.mapValues { it.value.toSet() }
  }

  // ─── 1. the name itself ───────────────────────────────────────────────────────────────────

  @Test fun `THE_POINT every nested sibling class ships under a name the owner did not compile`() {
    val o = pipeline()
    assertEquals("the fixture's own name census", OWNER_COMPILED + RAW_SIBLING, o.compiled.keys)
    val shipped = siblingNestedByOrigin(o.interp)
    assertEquals("the extractor must ship every nested sibling class", SIBLING_NESTED.keys, shipped.keys)
    assertEquals(
      "a nested sibling class shipped under an owner's class name gives two classes one name",
      emptySet<String>(),
      shipped.values.toSet() intersect OWNER_COMPILED,
    )
  }

  @Test fun `no nested sibling class ships under a name the raw compile output already holds`() {
    // The desktop leg runs on the raw compile output (no `_INTERP` strip), so a shipped name that is also a raw name
    // there is a class the interpreter's NEW finds on the classpath: raw `Owner_INTERP$m$1` takes `Owner_INTERP`.
    val shipped = siblingNestedByOrigin(pipeline().interp).values.toSet()
    assertEquals(SIBLING_NESTED.size, shipped.size)
    assertEquals(emptySet<String>(), shipped intersect (OWNER_COMPILED + RAW_SIBLING))
  }

  @Test fun `every shipped body names each nested sibling class as it ships`() {
    val o = pipeline()
    val shipped = siblingNestedByOrigin(o.interp).values.toSet()
    val created = createdByShippedBodies(o).values.flatten().toSet()
    assertEquals("each nested sibling class is created by a shipped body, under the name it ships under", shipped, created)
    // Any other nested name a shipped class mentions must be a class the owning class compiled itself.
    o.interp.forEach { (name, bytes) ->
      val nestedRefs = referencedNames(bytes).filter { ref -> listOf(OWNER, OWNER_KT).any { ref.startsWith("$it\$") } }
      assertEquals("$name names a nested class that exists nowhere", emptySet<String>(), nestedRefs.toSet() - shipped - OWNER_COMPILED)
    }
  }

  @Test fun `nothing shipped still names the raw sibling`() {
    val o = pipeline()
    o.interp.forEach { (name, bytes) ->
      assertEquals("$name names a class that does not exist at runtime", emptySet<String>(), referencedNames(bytes) intersect RAW_SIBLING)
    }
  }

  // ─── 2. the baseline the APK ships ────────────────────────────────────────────────────────

  @Test fun `the coroutine originals carry only the owners' own coroutine classes`() {
    // A sibling-derived coroutine class never reaches the DEX (the transform strips it before the shim substitution),
    // and its raw bytes name `Owner_INTERP`, so its original serves nothing on the device.
    assertEquals(setOf("$OWNER\$m\$1", "$OWNER_KT\$f\$1"), pipeline().coroutineOriginals.keys)
  }

  @Test fun `the shim rewrite still covers every coroutine class, the sibling-derived ones included`() {
    // VerifySuspendShimRewriteTask counts these shims, so the sibling-derived ones must be among them.
    assertEquals(
      setOf("$OWNER\$m\$1", "$SIBLING\$m\$1", "$SIBLING\$solo\$1", "$OWNER_KT\$f\$1", "$SIBLING_KT\$f\$1"),
      pipeline().coroutineShims.keys,
    )
  }

  @Test fun `an incremental shim run drops a sibling-derived original and keeps its shim`() {
    val (d, _) = runPipeline()
    // A raw original an earlier build left behind, as an incremental run finds it.
    val stale = d.originals.resolve("$SIBLING\$m\$1.class").apply { writeBytes(d.compiled.resolve("$SIBLING\$m\$1.class").readBytes()) }
    val changes = listOf("$SIBLING\$m\$1", "$OWNER\$m\$1").map { name ->
      object : FileChange {
        override fun getFile(): File = d.compiled.resolve("$name.class")
        override fun getChangeType(): ChangeType = ChangeType.MODIFIED
        override fun getFileType(): FileType = FileType.FILE
        override fun getNormalizedPath(): String = "$name.class"
      }
    }
    shimTask(d).rewrite(inputChanges(incremental = true, changes = changes))
    assertTrue("the stale raw original must be gone", !stale.exists())
    assertEquals(setOf("$OWNER\$m\$1", "$OWNER_KT\$f\$1"), classesIn(d.originals).keys)
    assertTrue(classesIn(d.shims).keys.containsAll(setOf("$SIBLING\$m\$1", "$OWNER\$m\$1")))
  }

  @Test fun `the APK baseline holds one entry per source class`() {
    val o = pipeline()
    val sources = HashMap<String, MutableSet<String>>()
    (o.interp.entries + o.coroutineOriginals.entries).forEach { (name, bytes) ->
      sources.getOrPut(name) { HashSet() } += EmittedClassFingerprint.hash(bytes)
    }
    assertEquals(
      "a name with two different classes behind it: the package step keeps the last one written",
      emptyMap<String, Set<String>>(),
      sources.filterValues { it.size > 1 },
    )
    assertEquals(sources.keys, o.assets.keys)
    o.assets.forEach { (name, bytes) -> assertTrue(name, EmittedClassFingerprint.hash(bytes) in sources.getValue(name)) }
  }

  @Test fun `the owners' own nested classes ride as verbatim extras instead of being shadowed`() {
    // The extra-classes pass skips a compiled class whose name the extractor already shipped; under a shared name that
    // would silently drop the owning class's own class, and with it the delivery record's row for the bytes the app holds.
    val keys = pipeline().userClasses.keys
    assertTrue(keys.toString(), keys.containsAll(OWNER_COMPILED - OWNER - OWNER_KT))
  }

  // ─── 3. the DEX (Android) ─────────────────────────────────────────────────────────────────

  @Test fun `the DEX holds each real-object class a shipped body creates, under that exact name`() {
    val o = pipeline()
    val realObjects = createdByShippedBodies(o)[false].orEmpty()
    assertEquals("the fixture creates exactly one real-object class", 1, realObjects.size)
    realObjects.forEach { name ->
      val bytes = o.dex[name]
      assertTrue("$name must be in the DEX under the name the interpreted body creates; DEX = ${o.dex.keys}", bytes != null)
      assertEquals("sibling:mk", originOf(bytes!!))
      assertEquals("$name still names the raw sibling", emptySet<String>(), referencedNames(bytes) intersect RAW_SIBLING)
    }
    assertEquals("the owner's own class stays", "owner:mk", o.dex["$OWNER\$mk\$1"]?.let { originOf(it) })
    val siblingOrigins = o.dex.values.mapNotNull { originOf(it) }.filter { it.startsWith("sibling:") }
    assertEquals("no carrier-eligible sibling class in the DEX", listOf("sibling:mk"), siblingOrigins)
  }

  @Test fun `on Android every carrier-eligible sibling class a shipped body creates is absent from the DEX`() {
    // StackInterpreter's NEW takes the real-object route for any name ART can load. A carrier-eligible sibling class
    // works only as a carrier, so its name must be one the DEX does not hold.
    val o = pipeline()
    val carriers = createdByShippedBodies(o)[true].orEmpty()
    assertEquals(4, carriers.size)
    assertEquals(emptySet<String>(), carriers intersect o.dex.keys)
  }

  // ─── 4. the classpath (desktop) ───────────────────────────────────────────────────────────

  @Test fun `on the desktop the restore step holds each real-object class a shipped body creates, under that exact name`() {
    val o = pipeline()
    val realObjects = createdByShippedBodies(o)[false].orEmpty()
    assertEquals(realObjects, o.restored.keys)
    o.restored.forEach { (name, bytes) ->
      assertEquals("sibling:mk", originOf(bytes))
      assertEquals("$name still names the raw sibling", emptySet<String>(), referencedNames(bytes) intersect RAW_SIBLING)
    }
  }

  @Test fun `on the desktop every carrier-eligible sibling class a shipped body creates is absent from the classpath`() {
    // The desktop runtime classpath is the raw compile output plus the restore step's output.
    val o = pipeline()
    val carriers = createdByShippedBodies(o)[true].orEmpty()
    assertEquals(4, carriers.size)
    assertEquals(emptySet<String>(), carriers intersect (o.compiled.keys + o.restored.keys))
  }
}
