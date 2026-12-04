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

import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * The install-time digest index of the verbatim user classes. Those classes run from the DEX and ship
 * no baseline bytes, so without this record the app could not answer the held-class query for them and
 * the first push after every app start would re-send each one.
 */
class PackageInterpAssetsTaskDigestTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun task(): PackageInterpAssetsTask =
    ProjectBuilder.builder().build().tasks
      .register("packageDebugInterpAssets", PackageInterpAssetsTask::class.java).get()

  private fun writeClass(root: File, internalName: String, bytes: ByteArray) {
    root.resolve("$internalName.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
  }

  @Test fun `verbatim user classes are recorded by digest, sorted, under the module's own index name`() {
    val userClasses = tmp.newFolder("userclasses")
    val out = tmp.newFolder("out")
    val graph = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 1)
    val strings = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 2)
    writeClass(userClasses, "org/app/AppGraph", graph)
    writeClass(userClasses, "org/app/generated/Res\$string", strings)

    val t = task()
    t.userClassesDir.set(userClasses)
    t.digestIndexName.set("app_shared-main")
    t.outputDir.set(out)
    t.pack()

    val index = out.resolve("${PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR}/app_shared-main.sha256")
    assertTrue("the index file is written", index.isFile)
    // `EmittedClassFingerprint.hash` is what the pusher offers the held-class query, so an unedited class matches.
    assertEquals(
      listOf(
        "org/app/AppGraph ${EmittedClassFingerprint.hash(graph)}",
        "org/app/generated/Res\$string ${EmittedClassFingerprint.hash(strings)}",
      ),
      index.readText().lines(),
    )
    // Digests only: registering a DEX-resident class's bytes at install breaks its identity.
    val packaged = out.resolve(PackageInterpAssetsTask.ASSET_CLASSES_DIR).listFiles().orEmpty().map { it.name }
    assertTrue("no verbatim class bytes are packaged, found $packaged", packaged.isEmpty())
    // Neither stand-in is a class ASM can read, so there is no code digest to write.
    assertFalse(out.resolve("${PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR}/app_shared-main.code").exists())
  }

  /** A class whose one method carries [line] as its line number. */
  private fun classBytes(internalName: String, line: Int): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null)
    cw.visitSource("App.kt", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "label", "()Ljava/lang/String;", null, null).apply {
      visitCode()
      val start = Label()
      visitLabel(start)
      visitLineNumber(line, start)
      visitLdcInsn("v1")
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test fun `beside the index, the code digest of every class ASM can read`() {
    // The runtime holds a pushed class whose code digest is the installed one, so a class that only moved down
    // its file is not refused. The digest is the protocol module's, the one the runtime computes.
    val userClasses = tmp.newFolder("userclasses")
    val out = tmp.newFolder("out")
    val tab = classBytes("org/app/TopTab", line = 152)
    val route = classBytes("org/app/Route", line = 20)
    writeClass(userClasses, "org/app/TopTab", tab)
    writeClass(userClasses, "org/app/Route", route)
    writeClass(userClasses, "org/app/Unreadable", byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 3))

    task().apply {
      userClassesDir.set(userClasses)
      digestIndexName.set("app-debug")
      outputDir.set(out)
    }.pack()

    val dir = out.resolve(PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR)
    assertEquals(
      "every class is in the whole-bytes index, the unreadable one too",
      listOf("org/app/Route", "org/app/TopTab", "org/app/Unreadable"),
      dir.resolve("app-debug.sha256").readText().lines().map { it.substringBefore(' ') },
    )
    assertEquals(
      listOf("org/app/Route ${ClassCodeDigest.of(route)}", "org/app/TopTab ${ClassCodeDigest.of(tab)}"),
      dir.resolve("app-debug${PackageInterpAssetsTask.INSTALLED_CODE_DIGESTS_SUFFIX}").readText().lines(),
    )
    assertEquals(
      "the moved copy matches what was written",
      "org/app/TopTab ${ClassCodeDigest.of(classBytes("org/app/TopTab", line = 456))}",
      dir.resolve("app-debug${PackageInterpAssetsTask.INSTALLED_CODE_DIGESTS_SUFFIX}").readText().lines()[1],
    )
  }

  @Test fun `no verbatim class dir or no index name writes no index`() {
    val userClasses = tmp.newFolder("userclasses")
    writeClass(userClasses, "org/app/AppGraph", byteArrayOf(1))

    val noDir = tmp.newFolder("out1")
    task().apply {
      digestIndexName.set("m-main")
      outputDir.set(noDir)
    }.pack()
    assertFalse(noDir.resolve(PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR).exists())

    val noName = tmp.newFolder("out2")
    task().apply {
      userClassesDir.set(userClasses)
      outputDir.set(noName)
    }.pack()
    assertFalse(noName.resolve(PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR).exists())
  }

  @Test fun `index names are unique per module and variant, and asset-safe`() {
    assertEquals("app_shared-main", PackageInterpAssetsTask.digestIndexNameFor(":app:shared", "main"))
    assertEquals("app_androidApp-debug", PackageInterpAssetsTask.digestIndexNameFor(":app:androidApp", "debug"))
    assertEquals("root-debug", PackageInterpAssetsTask.digestIndexNameFor(":", "debug"))
    assertEquals("feature_a_b-demoDebug", PackageInterpAssetsTask.digestIndexNameFor(":feature:a b", "demoDebug"))
  }

  /** The reader lives in `:interpreter-runtime`, which this module cannot depend on: pin both sides. */
  @Test fun `the device reads the directory and suffix this task writes`() {
    var root = File(System.getProperty("user.dir"))
    while (root.parentFile != null && !File(root, "settings.gradle.kts").isFile) root = root.parentFile
    val reader = File(
      root,
      "interpreter-runtime/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/runtime/InstalledDigestIndex.kt",
    ).readText()
    fun constant(name: String) = Regex("""const val $name: String = "([^"]*)"""").find(reader)?.groupValues?.get(1)
    assertEquals(PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR, constant("DIGESTS_DIR"))
    assertEquals(PackageInterpAssetsTask.INSTALLED_DIGESTS_SUFFIX, constant("SUFFIX"))
    assertEquals(PackageInterpAssetsTask.INSTALLED_CODE_DIGESTS_SUFFIX, constant("CODE_SUFFIX"))
  }
}
