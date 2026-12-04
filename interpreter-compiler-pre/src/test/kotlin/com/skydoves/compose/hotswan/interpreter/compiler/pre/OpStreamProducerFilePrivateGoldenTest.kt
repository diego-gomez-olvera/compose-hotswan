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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * A file-private top-level declaration is read, never re-run. A private `val` folds to its constant or is read
 * through the registration its file carries (`[13, hash("<pkg>.<name>()@<file salt>"), 0]`), and a private factory is
 * a registered call under its contract plus the same suffix. Re-running the initializer would hand `Counter` a new
 * state every composition for `private val counter = mutableStateOf(0)`. The salt is recomputed here from its
 * definition (the first 8 bytes of SHA-256 of the file's path), not read off the output. Real Compose plugin.
 */
class OpStreamProducerFilePrivateGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Immutable
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.Stable
    import androidx.compose.runtime.mutableStateOf

    private val counter = mutableStateOf(0)
    private val label = "x" + "y"
    class Style(val v: Int)
    private val style = Style(1)
    @Immutable class Spec(val v: Int)
    @Stable private fun makeSpec(v: Int): Spec = Spec(v)
    val publicStyle = Style(3)
    private fun touch() { }
    private var counterVar = 0
    private val spec = Spec(1)
    @Stable fun wrap(s: Spec): Spec = s
    private fun beepPriv(vararg x: Int) { }
    private fun makeStyle(): Style = Style(2)

    @Composable fun Counter(state: MutableState<Int>) { }
    @Composable fun Label(text: String) { }
    @Composable fun StyleSink(style: Style) { }
    @Composable fun SpecSink(spec: Spec) { }

    @Composable fun StateHost() { Counter(counter) }
    @Composable fun LabelHost() { Label(label) }
    @Composable fun StyleHost() { StyleSink(style) }
    @Composable fun FactoryHost() { SpecSink(makeSpec(1)) }
    @Composable fun PublicHost() { StyleSink(publicStyle) }
    @Composable fun EffectHost() { Effect { touch() } }
    @Composable fun Effect(block: () -> Unit) { }
    @Composable fun IntSink(v: Int) { }
    @Composable fun VarHost() { IntSink(counterVar) }
    @Composable fun NestedHost() { SpecSink(wrap(spec)) }
    @Composable fun PrivVarargHost() { beepPriv() }
    @Composable fun StyleFactoryHost() { StyleSink(makeStyle()) }
  """

  private val other = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.mutableStateOf

    private val counter = mutableStateOf(1)

    @Composable fun OtherHost() { Counter(counter) }
  """

  private fun exclusionsOf(dir: File): String = File(dir, "build/generated/hotswan-v2/op-stream-producer-exclusions.json").readText()

  private fun compiled(): Pair<String, File> {
    val workDir = tmp.newFolder("file-private")
    val r = RealComposePreK2Compiler.compile(
      workDir = workDir,
      moduleName = "pre-file-private",
      sources = mapOf("Screen.kt" to screen, "Other.kt" to other),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r.opStreamManifest.readText() to workDir
  }

  private fun saltOf(file: File): String =
    MessageDigest.getInstance("SHA-256").digest(file.absolutePath.toByteArray(Charsets.UTF_8))
      .take(8).joinToString("") { "%02x".format(it) }

  private fun opsOf(text: String, host: String): String =
    Regex("\\{[^{]*\"funKey\": ${"demo.$host()".hashCode()}[^}]*?\"ops\": (\\[[^]]*])").find(text)?.groupValues?.get(1)
      ?: error("no stream for $host in $text")

  private val counterSink = "demo.Counter(androidx.compose.runtime.MutableState)".hashCode()
  private val styleSink = "demo.StyleSink(demo.Style)".hashCode()
  private val specSink = "demo.SpecSink(demo.Spec)".hashCode()
  private val label = "demo.Label(kotlin.String)".hashCode()

  @Test
  fun `a private val holding state is read, so every composition sees the one state`() {
    val (text, dir) = compiled()
    val id = "demo.counter()@${saltOf(File(dir, "src/Screen.kt"))}".hashCode()
    assertTrue(
      "`counter` is read through its file's registration, not re-created; stream: ${opsOf(text, "StateHost")}",
      opsOf(text, "StateHost") == "[13, $id, 0, 9, $counterSink, 1]",
    )
  }

  @Test
  fun `a constant private val folds to its value`() {
    val (text, _) = compiled()
    assertTrue("stream: ${opsOf(text, "LabelHost")}", opsOf(text, "LabelHost") == "[4, $label, 1, 0]")
    assertTrue("the folded constant is the value", text.contains("{\"type\": \"S\", \"value\": \"xy\"}"))
  }

  @Test
  fun `a private val of an unstable class is read, not refused`() {
    val (text, dir) = compiled()
    val id = "demo.style()@${saltOf(File(dir, "src/Screen.kt"))}".hashCode()
    assertTrue("stream: ${opsOf(text, "StyleHost")}", opsOf(text, "StyleHost") == "[13, $id, 0, 9, $styleSink, 1]")
  }

  @Test
  fun `a private factory is a registered call under its contract and its file`() {
    val (text, dir) = compiled()
    val id = "demo.makeSpec(kotlin.Int)@${saltOf(File(dir, "src/Screen.kt"))}".hashCode()
    assertTrue(
      "stream: ${opsOf(text, "FactoryHost")}",
      opsOf(text, "FactoryHost") == "[7, 0, 13, $id, 1, 9, $specSink, 1]",
    )
  }

  @Test
  fun `a private Unit function in a statement is a registered call too`() {
    val (text, dir) = compiled()
    val id = "demo.touch()@${saltOf(File(dir, "src/Screen.kt"))}".hashCode()
    assertTrue(
      "the data lambda calls it through its file's registration and drops the result; $text",
      text.contains("{\"ops\": [13, $id, 0, 44], "),
    )
  }

  @Test
  fun `a private var is refused for being a var, not for being private`() {
    val (_, dir) = compiled()
    val json = exclusionsOf(dir)
    val record = Regex("\\{[^{}]*\"fqName\": \"demo.VarHost\"[^{}]*").find(json)?.value ?: error("no VarHost record in $json")
    assertTrue("the gate that refuses it is the var; $record", record.contains("`var`"))
    assertTrue("a file-private property is readable, so its visibility is no gate; $record", !record.contains("not registrar-visible"))
  }

  @Test
  fun `a private val inside another value is read the same way`() {
    val (text, dir) = compiled()
    val id = "demo.spec()@${saltOf(File(dir, "src/Screen.kt"))}".hashCode()
    assertTrue(
      "stream: ${opsOf(text, "NestedHost")}",
      opsOf(text, "NestedHost") == "[13, $id, 0, 13, ${"demo.wrap(demo.Spec)".hashCode()}, 1, 9, $specSink, 1]",
    )
  }

  @Test
  fun `a private callee refused for another reason is named by that reason, not its visibility`() {
    val (_, dir) = compiled()
    val json = exclusionsOf(dir)
    for ((host, reason) in listOf("PrivVarargHost" to "VARARG", "StyleFactoryHost" to "carries no @Stable/@Immutable contract")) {
      val record = Regex("\\{[^{}]*\"fqName\": \"demo.$host\"[^{}]*").find(json)?.value ?: error("no $host record in $json")
      assertTrue("$host is refused by its real gate; $record", record.contains(reason))
      assertTrue("…and not by its visibility; $record", !record.contains("not registrar-visible"))
    }
  }

  @Test
  fun `a public val keeps its unsalted id, and two files' privates of one name are two ids`() {
    val (text, dir) = compiled()
    assertTrue(
      "stream: ${opsOf(text, "PublicHost")}",
      opsOf(text, "PublicHost") == "[13, ${"demo.publicStyle()".hashCode()}, 0, 9, $styleSink, 1]",
    )
    val other = "demo.counter()@${saltOf(File(dir, "src/Other.kt"))}".hashCode()
    assertTrue("stream: ${opsOf(text, "OtherHost")}", opsOf(text, "OtherHost") == "[13, $other, 0, 9, $counterSink, 1]")
    assertTrue(
      "the two files' `counter` differ",
      other != "demo.counter()@${saltOf(File(dir, "src/Screen.kt"))}".hashCode(),
    )
  }
}
