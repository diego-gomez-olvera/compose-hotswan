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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The literal pass's frozen set as a sidecar, and a resident unit reading it back. A unit compiles a few files of the
 * module against the rest as a library, so it cannot see a field initializer in another file; without the table it
 * would key a property the module compile froze, and its delta would wrap the read.
 */
class LiteralFrozenTableTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      fun literalInt(key: String, default: Int): Int = default
      fun literalLong(key: String, default: Long): Long = default
      fun literalString(key: String, default: String): String = default
      fun literalFloat(key: String, default: Float): Float = default
      fun literalDouble(key: String, default: Double): Double = default
      fun literalBoolean(key: String, default: Boolean): Boolean = default
      fun literalChar(key: String, default: Char): Char = default
    }
  """.trimIndent()

  /** `Poisoned` is frozen by `Consumer.kt`'s initializer; `Clean` is read only from functions. */
  private val declaring = """
    package probe
    val Poisoned: Int = 4283
    val Clean: Int = 4289
    fun sink(v: Any?) { }
    fun ReadsPoisoned() { sink(Poisoned) }
    fun ReadsClean() { sink(Clean) }
  """.trimIndent()

  private val consumer = """
    package probe
    val Derived: Int = Poisoned + 1
  """.trimIndent()

  private fun compile(name: String, sources: Map<String, String>, vararg options: String): Pair<RealComposeK2Compiler.Result, File> {
    val work = tmp.newFolder(name)
    val sidecars = File(work, "sidecars")
    val r = RealComposeK2Compiler.compile(
      workDir = work,
      moduleName = name,
      sources = mapOf("Interpreter.kt" to interpreterStub) + sources,
      hotswanPluginOptions = listOf("literalPatching=true", "sidecarBuildDir=${sidecars.absolutePath}") + options,
      jvmTarget = "11",
    )
    return r to File(sidecars, "generated/hotswan-v2/${LiteralFrozenTable.FILE_NAME}")
  }

  /** One method's disassembly, so a claim about one reader cannot be satisfied by another. */
  private fun method(r: RealComposeK2Compiler.Result, name: String): String {
    val cls = r.classesDir.walkTopDown().first { it.name == "DeclaringKt.class" }
    val p = ProcessBuilder("javap", "-p", "-c", cls.absolutePath).redirectErrorStream(true).start()
    val all = p.inputStream.bufferedReader().readText().also { p.waitFor() }
    assertTrue("$name is not in DeclaringKt", all.contains(" $name("))
    return all.substringAfter(" $name(").substringBefore("\n\n")
  }

  @Test fun `a compile writes what froze, with the file declaring it and the files reading it`() {
    val (r, table) = compile("whole", mapOf("Declaring.kt" to declaring, "Consumer.kt" to consumer))
    assertTrue("the corpus must compile: ${r.errors}", r.exitOk)
    val entries = LiteralFrozenTable.parse(table.readText())!!
    val poisoned = entries.single { it.fqName == "probe.Poisoned" }
    assertTrue(poisoned.declaringFile, poisoned.declaringFile.endsWith("/Declaring.kt"))
    assertEquals(1, poisoned.readers.size)
    assertTrue("${poisoned.readers}", poisoned.readers.single().endsWith("/Consumer.kt"))
    assertFalse("a val only functions read is not frozen", entries.any { it.fqName == "probe.Clean" })
  }

  @Test fun `a unit keeps frozen what the installed table says another file reads`() {
    val unitOnly = mapOf("Declaring.kt" to declaring)
    // The positive control: the unit alone cannot see Consumer.kt, so it wraps Poisoned (the defect the table fixes).
    val (blind, _) = compile("blind", unitOnly)
    assertTrue("the corpus must compile: ${blind.errors}", blind.exitOk)
    assertTrue("without the table the unit wraps it", method(blind, "ReadsPoisoned").contains("literalInt"))

    // The entry names the unit's own Declaring.kt (compile() puts sources under <name>/src): a property is its name and
    // its file.
    val declaring = File(tmp.root, "unit/src/Declaring.kt").absolutePath
    val installed = tmp.newFile("installed-frozen.txt").apply {
      writeText(LiteralFrozenTable.render(listOf(LiteralFrozenTable.Entry("probe.Poisoned", declaring, setOf("/app/Consumer.kt")))))
    }
    val (unit, _) = compile("unit", unitOnly, "literalFrozenFrom=${installed.absolutePath}")
    assertTrue("the corpus must compile: ${unit.errors}", unit.exitOk)
    assertFalse("a reader outside the unit keeps it frozen", method(unit, "ReadsPoisoned").contains("literalInt"))
    assertTrue("and nothing else moves", method(unit, "ReadsClean").contains("literalInt"))
  }

  @Test fun `an installed reader inside the unit is the unit's to decide`() {
    // The unit compiles the reader's file itself: if its edit removed the read, the module compile would stop
    // freezing the val, and so must the unit.
    val work = tmp.newFolder("inside")
    val declaringPath = File(work, "src/Declaring.kt").absolutePath
    val installed = tmp.newFile("inside-frozen.txt").apply {
      writeText(LiteralFrozenTable.render(listOf(LiteralFrozenTable.Entry("probe.Poisoned", declaringPath, setOf(declaringPath)))))
    }
    val r = RealComposeK2Compiler.compile(
      workDir = work,
      moduleName = "inside",
      sources = mapOf("Interpreter.kt" to interpreterStub, "Declaring.kt" to declaring),
      hotswanPluginOptions = listOf("literalPatching=true", "literalFrozenFrom=${installed.absolutePath}"),
      jvmTarget = "11",
    )
    assertTrue("the corpus must compile: ${r.errors}", r.exitOk)
    assertTrue(method(r, "ReadsPoisoned").contains("literalInt"))
  }

  @Test fun `a private val is its name and its file, and another file's frozen namesake leaves it alone`() {
    // Two files each declare a private `Charcoal` and only one file's initializers read theirs. Matched by name alone,
    // a unit compiling the other file would freeze its own.
    val b = "package probe\nprivate val Charcoal: Int = 4290\nfun sinkB(v: Any?) { }\nfun ReadsB() { sinkB(Charcoal) }\n"
    val installed = tmp.newFile("namesake-frozen.txt").apply {
      writeText(LiteralFrozenTable.render(listOf(LiteralFrozenTable.Entry("probe.Charcoal", "/app/A.kt", setOf("/app/A.kt")))))
    }
    val work = tmp.newFolder("namesake")
    val r = RealComposeK2Compiler.compile(
      workDir = work,
      moduleName = "namesake",
      sources = mapOf("Interpreter.kt" to interpreterStub, "B.kt" to b),
      hotswanPluginOptions = listOf("literalPatching=true", "literalFrozenFrom=${installed.absolutePath}"),
      jvmTarget = "11",
    )
    assertTrue("the corpus must compile: ${r.errors}", r.exitOk)
    val cls = r.classesDir.walkTopDown().first { it.name == "BKt.class" }
    val p = ProcessBuilder("javap", "-p", "-c", cls.absolutePath).redirectErrorStream(true).start()
    val body = p.inputStream.bufferedReader().readText().also { p.waitFor() }.substringAfter(" ReadsB(").substringBefore("\n\n")
    assertTrue("B's own Charcoal is still wrapped: $body", body.contains("literalInt"))
  }

  @Test fun `a table the unit cannot read fails its compile by name`() {
    val garbage = tmp.newFile("garbage.txt").apply { writeText("not a table\n") }
    val (r, _) = compile("garbage", mapOf("Declaring.kt" to declaring), "literalFrozenFrom=${garbage.absolutePath}")
    assertFalse(r.exitOk)
    assertTrue("${r.errors}", (r.errors + r.pluginLog).any { "literal frozen table" in it })
  }

  @Test fun `the table round-trips, an outside declaration and a private namesake included`() {
    val entries = listOf(
      LiteralFrozenTable.Entry("p.B", "", setOf("/x/Two.kt", "/x/One.kt")),
      LiteralFrozenTable.Entry("p.A", "/x/Z.kt", setOf("/x/Z.kt")),
      LiteralFrozenTable.Entry("p.A", "/x/A.kt", setOf("/x/One.kt")),
    )
    val text = LiteralFrozenTable.render(entries)
    assertTrue(
      "sorted by name, then file; an outside declaration is '-': $text",
      text.endsWith("count: 3\np.A\t/x/A.kt\t/x/One.kt\np.A\t/x/Z.kt\t/x/Z.kt\np.B\t-\t/x/One.kt\t/x/Two.kt\n"),
    )
    assertEquals(entries.sortedWith(compareBy({ it.fqName }, { it.declaringFile })), LiteralFrozenTable.parse(text))
    assertEquals(null, LiteralFrozenTable.parse(text.replace("count: 3", "count: 4")))
  }
}
