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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Handle
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * [ClassFileAsmUtils.hoistedLambdaBodyMethods] against real Compose output, on the catalog Kotlin and on the
 * newest Kotlin a consumer may use.
 *
 * The Android transform rewrites every hoisted `@Composable {}` lambda body on `ComposableSingletons$<File>Kt` into an
 * `Interpreter.dispatch` stub; a body it misses keeps running its DEX bytecode wherever ART built the lambda, so an
 * edit inside that lambda renders stale and nothing says so. The body names are the Compose plugin's, and Kotlin 2.5 changed them
 * (`lambda_<key>$lambda$0` became `_get_lambda_<key>_$lambda$0` when the instance moved into the getter): a matcher
 * keyed on the old prefix found none on 2.5.
 *
 * The oracle does not read names. A hoisted body is whatever a `LambdaMetafactory` call site on the holder binds to a
 * method of the holder itself, so the expected set is read off the `invokedynamic` instructions, and the matcher
 * must return exactly that set.
 */
class HoistedLambdaBodyShapeTest {

  @get:Rule val tmp = TemporaryFolder()

  private val source = """
    package t
    import androidx.compose.runtime.Composable
    @Composable fun Leaf(x: Int) { println(x) }
    @Composable fun Box(content: @Composable () -> Unit) { content() }
    @Composable fun Clickable(onClick: () -> Unit, content: @Composable () -> Unit) { onClick(); content() }
    @Composable fun App() {
      Box { Leaf(1) }
      Box { Box { Leaf(2) } }
      Box { Clickable(onClick = { println("tap") }) { Leaf(3) } }
    }
  """.trimIndent()

  @Test fun `the catalog Kotlin's hoisted bodies are exactly what the matcher rewrites`() {
    val holder = compileHolder("catalog")
    assertMatcherIsExact(holder)
    assertTrue("arrange: the catalog line builds the lambdas in <clinit>", "<clinit>" in buildersOf(holder))
  }

  @Test fun `the ceiling Kotlin's hoisted bodies are exactly what the matcher rewrites`() {
    val holder = compileHolder("ceiling")
    assertEquals(
      "arrange: the holder must be compiled by the ceiling Kotlin",
      property("ceilingVersion").split('.').take(2).joinToString("."),
      metadataVersionOf(holder),
    )
    assertMatcherIsExact(holder)
  }

  private fun assertMatcherIsExact(holder: ByteArray) {
    val expected = lambdaMetafactoryTargetsOf(holder)
    // Three hoisted contents, a hoisted lambda nested in one of them, and the `onClick` inside another.
    assertTrue("arrange: the oracle must see every body the fixture hoists, got $expected", expected.size >= 5)
    assertEquals(
      "every LambdaMetafactory target on the holder must be rewritten, and nothing else",
      expected,
      ClassFileAsmUtils.hoistedLambdaBodyMethods(holder),
    )
  }

  private fun lambdaMetafactoryTargetsOf(holder: ByteArray): Set<String> {
    val node = ClassNode().also { ClassReader(holder).accept(it, 0) }
    return node.methods.flatMap { it.instructions.toArray().filterIsInstance<InvokeDynamicInsnNode>() }
      .filter { it.bsm.owner == "java/lang/invoke/LambdaMetafactory" }
      .mapNotNull { indy -> indy.bsmArgs.filterIsInstance<Handle>().firstOrNull { it.owner == node.name } }
      .map { it.name + it.desc }
      .toSet()
  }

  private fun buildersOf(holder: ByteArray): List<String> {
    val node = ClassNode().also { ClassReader(holder).accept(it, 0) }
    return node.methods.filter { m ->
      m.instructions.toArray().any { it is MethodInsnNode && it.name == "composableLambdaInstance" }
    }.map { it.name }
  }

  private fun metadataVersionOf(holder: ByteArray): String? {
    val node = ClassNode().also { ClassReader(holder).accept(it, ClassReader.SKIP_CODE) }
    val values = node.visibleAnnotations?.firstOrNull { it.desc == "Lkotlin/Metadata;" }?.values ?: return null
    val mv = values.chunked(2).firstOrNull { it[0] == "mv" }?.get(1) as? List<*> ?: return null
    return mv.take(2).joinToString(".")
  }

  /** Compiles [source] with the [line] compiler and its own Compose plugin in a separate JVM. */
  private fun compileHolder(line: String): ByteArray {
    val dir = tmp.newFolder(line)
    val src = File(dir, "T.kt").apply { writeText(source) }
    val out = File(dir, "classes")
    val compiler = classpath("${line}Compiler")
    val stdlib = compiler.filter { it.name.startsWith("kotlin-stdlib-") && it.extension == "jar" }
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process = ProcessBuilder(
      java, "-Xmx1g", "-cp", compiler.joinToString(File.pathSeparator),
      "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", src.absolutePath,
      "-d", out.absolutePath, "-jdk-home", System.getProperty("java.home"), "-no-stdlib", "-no-reflect",
      "-cp", (stdlib + classpath("composeRuntime")).joinToString(File.pathSeparator),
      "-Xplugin=" + classpath("${line}Compose").joinToString(","),
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    assertTrue("the $line compile did not finish", process.waitFor(5, TimeUnit.MINUTES))
    assertEquals("the $line compile failed:\n$output", 0, process.exitValue())
    val holder = File(out, "t/ComposableSingletons\$TKt.class")
    assertTrue("no holder was emitted; output:\n$output", holder.isFile)
    return holder.readBytes()
  }

  private fun property(name: String): String = System.getProperty("hotswan.test.hoistedShape.$name").also {
    assertTrue("-Dhotswan.test.hoistedShape.$name was not set; see interpreter-compiler-gradle/build.gradle.kts", !it.isNullOrBlank())
  }

  private fun classpath(name: String): List<File> =
    property(name).split(File.pathSeparator).filter { it.isNotBlank() }.map(::File).onEach {
      assertTrue("missing classpath entry for $name: $it", it.exists())
    }
}
