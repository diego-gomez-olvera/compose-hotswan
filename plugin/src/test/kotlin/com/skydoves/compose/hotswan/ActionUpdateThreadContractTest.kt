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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Every action in the plugin that overrides `update` must declare `getActionUpdateThread`.
 *
 * An action that leaves the default has its `update` run on the EDT, where the platform reports every data
 * key it reads through a data rule (`PSI_FILE`, `VIRTUAL_FILE` from a project view, ...) as "'psi.File' is
 * requested on EDT", as users of IntelliJ IDEA 2026.3 have seen from other plugins. Declaring the thread
 * makes the choice explicit: BGT for an `update` that reads PSI, VFS or project state, EDT only for one that
 * reads none.
 *
 * A source scan, so it covers anonymous `object : AnAction` instances inside tool windows as well as
 * registered classes. Its coverage is asserted against `plugin.xml`, an independent list of actions.
 */
class ActionUpdateThreadContractTest {

  @Test fun `every action that overrides update declares its update thread`() {
    val scan = scanPluginSources()
    println(
      "ActionUpdateThreadContractTest: examined ${scan.filesExamined} files, " +
        "${scan.actions.size} action declarations, ${scan.actions.count { it.overridesUpdate }} override update",
    )
    assertTrue("the scan examined no source files; it is looking at the wrong directory", scan.filesExamined > 0)
    assertTrue(
      "the scan found no action overriding update; a check over nothing passes by construction",
      scan.actions.any { it.overridesUpdate },
    )
    val violations = scan.actions.filter { it.overridesUpdate && !it.declaresUpdateThread }
    if (violations.isNotEmpty()) {
      fail(
        "these actions override update() without getActionUpdateThread(), so update() runs on the EDT:\n" +
          violations.joinToString("\n") { "  - ${it.where}" } +
          "\nDeclare ActionUpdateThread.BGT, or EDT only when update() reads no PSI, VFS or project data.",
      )
    }
  }

  @Test fun `the scan finds every action plugin xml registers`() {
    val registered = Regex("""<(?:action|group)\b[^>]*\bclass="([\w.$]+)"""")
      .findAll(pluginXml()).map { it.groupValues[1].substringAfterLast('.') }.toSet()
    assertTrue("plugin.xml registers no action; the oracle is empty", registered.isNotEmpty())
    val scanned = scanPluginSources().actions.mapNotNull { it.name }.toSet()
    assertEquals(
      "every action plugin.xml registers must be seen by the scan, or the contract silently skips it",
      emptySet<String>(),
      registered - scanned,
    )
  }

  @Test fun `the scan flags exactly the non-compliant actions in a known source`() {
    val q = "\"\"\""
    val source = "package p\n" + """
      import com.intellij.openapi.actionSystem.ActionUpdateThread
      import com.intellij.openapi.actionSystem.AnAction

      // A raw string that ends in a quote closes on the last quote of the run, not the first.
      val banner = ${q}say "hi"$q"
      val tricky = '"'

      class MissingThread : AnAction(), DumbAware {
        // override fun getActionUpdateThread() = ActionUpdateThread.BGT, in a comment, does not count.
        override fun update(e: AnActionEvent) {
          val label = "${'$'}{e.place.let { "{" }} override fun getActionUpdateThread()"
          e.presentation.text = label
        }
        override fun actionPerformed(e: AnActionEvent) = Unit
      }

      class Compliant(private val id: String) : DumbAwareAction("x") {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
        override fun update(e: AnActionEvent) = Unit
        override fun actionPerformed(e: AnActionEvent) = Unit
      }

      class NoUpdate : AnAction() {
        override fun actionPerformed(e: AnActionEvent) = Unit
      }

      class NotAnAction {
        val text = "override fun update("
        val type = MissingThread::class
        fun update(x: Int) = x
      }

      class Group : DefaultActionGroup() {
        override fun update(e: AnActionEvent) { /* } */ }
      }

      // A nested action that declares its thread must not vouch for its enclosing group.
      class ParentGroup : DefaultActionGroup() {
        override fun update(e: AnActionEvent) = Unit
        private val child = object : AnAction() {
          override fun getActionUpdateThread() = ActionUpdateThread.BGT
          override fun actionPerformed(e: AnActionEvent) = Unit
        }
      }

      class FinalUpdate : AnAction() {
        final override fun update(e: com.intellij.openapi.actionSystem.AnActionEvent) = Unit
        override fun actionPerformed(e: AnActionEvent) = Unit
      }

      class LambdaParam(private val onRun: () -> Unit, private val n: Int = if (1 < 2) 1 else 2) : AnAction() {
        override fun update(e: AnActionEvent) = Unit
        override fun actionPerformed(e: AnActionEvent) = onRun()
      }

      abstract class BgtBase : AnAction() {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
      }
      class InheritsThread : BgtBase() {
        override fun update(e: AnActionEvent) = Unit
        override fun actionPerformed(e: AnActionEvent) = Unit
      }

      abstract class PlainBase : AnAction()
      class ViaPlainBase : PlainBase() {
        override fun update(e: AnActionEvent) = Unit
        override fun actionPerformed(e: AnActionEvent) = Unit
      }

      typealias Act = AnAction
      class ViaAlias : Act() {
        override fun update(e: AnActionEvent) = Unit
        override fun actionPerformed(e: AnActionEvent) = Unit
      }

      fun toolbar() = listOf(
        object : ToggleAction("y") {
          override fun isSelected(e: AnActionEvent) = false
          override fun setSelected(e: AnActionEvent, state: Boolean) = Unit
          override fun update(e: AnActionEvent) = Unit
        },
        object : AnAction() {
          override fun getActionUpdateThread() = ActionUpdateThread.EDT
          override fun update(e: AnActionEvent) = Unit
          override fun actionPerformed(e: AnActionEvent) = Unit
        },
      )
    """.trimIndent()
    val actions = scanSources(listOf("Known.kt" to source)).actions
    assertEquals(
      setOf(
        "MissingThread", "Compliant", "NoUpdate", "Group", "ParentGroup", "<anonymous AnAction>", "FinalUpdate",
        "LambdaParam", "BgtBase", "InheritsThread", "PlainBase", "ViaPlainBase", "ViaAlias",
        "<anonymous ToggleAction>",
      ),
      actions.map { it.name ?: "<anonymous ${it.supertype}>" }.toSet(),
    )
    assertEquals(
      setOf(
        "MissingThread", "Group", "ParentGroup", "FinalUpdate", "LambdaParam", "ViaPlainBase", "ViaAlias",
        "<anonymous ToggleAction>",
      ),
      actions.filter { it.overridesUpdate && !it.declaresUpdateThread }
        .map { it.name ?: "<anonymous ${it.supertype}>" }.toSet(),
    )
  }

  @Test fun `removing the declaration from a real action is caught`() {
    val file = pluginMainSources().single { it.name == "HotReloadAction.kt" }
    val original = file.readText()
    val compliant = scanSources(listOf(file.name to original)).actions.single { it.name == "HotReloadAction" }
    assertTrue("the real HotReloadAction must pass before it is mutated", compliant.declaresUpdateThread)

    val mutated = original.lines().filterNot { it.contains("fun getActionUpdateThread") }.joinToString("\n")
    assertTrue("the mutation must remove something", mutated != original)
    val broken = scanSources(listOf(file.name to mutated)).actions.single { it.name == "HotReloadAction" }
    assertTrue("HotReloadAction still overrides update", broken.overridesUpdate)
    assertTrue("without getActionUpdateThread it must be flagged", !broken.declaresUpdateThread)
  }

  @Test fun `an action appended after the real raw strings is still scanned`() {
    // The plugin's services hold raw strings that end in a quote; a scanner that loses track there treats the
    // rest of the file as a string and never sees an action declared below them.
    for (hostName in listOf("HotSwanService.kt", "HotReloadService.kt")) {
      val host = pluginMainSources().single { it.name == hostName }
      val planted = host.readText() +
        "\nclass PlantedAction : AnAction() {\n  override fun update(e: AnActionEvent) = Unit\n}\n"
      val action = scanSources(listOf(host.name to planted)).actions.singleOrNull { it.name == "PlantedAction" }
      assertTrue("the planted action must be found at the end of $hostName", action != null)
      assertTrue("and flagged", action!!.overridesUpdate && !action.declaresUpdateThread)
    }
  }

  // ─── the scanner ───

  private class ActionDecl(
    val name: String?,
    val supertype: String,
    val where: String,
    val overridesUpdate: Boolean,
    val declaresUpdateThread: Boolean,
  )

  private class Scan(val filesExamined: Int, val actions: List<ActionDecl>)

  /** A class or object declaration with a body, before deciding whether it is an action. */
  private class Decl(
    val name: String?,
    val supertypes: List<String>,
    val where: String,
    val overridesUpdate: Boolean,
    val declaresUpdateThread: Boolean,
  )

  private fun scanPluginSources(): Scan = scanSources(pluginMainSources().map { it.name to it.readText() })

  /**
   * Action declarations across [sources]: a class or object, named or anonymous, whose supertypes reach a type
   * named `...Action` or `...ActionGroup`, directly or through a class or typealias declared in [sources]. An
   * action declares its update thread when it or a source ancestor declares `getActionUpdateThread`. Comments
   * and string literals are blanked first, and nested declarations are left out of their parent's body.
   */
  private fun scanSources(sources: List<Pair<String, String>>): Scan {
    val decls = mutableListOf<Decl>()
    val aliases = mutableMapOf<String, String>()
    for ((fileName, source) in sources) {
      val code = codeOnly(source)
      Regex("""\btypealias\s+(\w+)(?:<[^=]*>)?\s*=\s*([\w.]+)""").findAll(code).forEach {
        aliases[it.groupValues[1]] = it.groupValues[2].substringAfterLast('.')
      }
      decls += declarationsIn(fileName, code)
    }
    val byName = decls.filter { it.name != null }.associateBy { it.name!! }

    fun isActionType(type: String, seen: MutableSet<String> = mutableSetOf()): Boolean {
      if (!seen.add(type)) return false
      if (type.endsWith("Action") || type.endsWith("ActionGroup")) return true
      aliases[type]?.let { return isActionType(it, seen) }
      return byName[type]?.supertypes?.any { isActionType(it, seen) } == true
    }

    fun declaresThread(decl: Decl, seen: MutableSet<String> = mutableSetOf()): Boolean {
      if (decl.declaresUpdateThread) return true
      return decl.supertypes.any { type ->
        val target = aliases[type] ?: type
        seen.add(target) && byName[target]?.let { declaresThread(it, seen) } == true
      }
    }

    val actions = decls.mapNotNull { decl ->
      val actionType = decl.supertypes.firstOrNull { isActionType(it) } ?: return@mapNotNull null
      ActionDecl(decl.name, actionType, decl.where, decl.overridesUpdate, declaresThread(decl))
    }
    return Scan(sources.size, actions)
  }

  private fun declarationsIn(fileName: String, code: String): List<Decl> {
    class Raw(val name: String?, val supertypes: List<String>, val line: Int, val bodyStart: Int, val bodyEnd: Int)
    val raws = mutableListOf<Raw>()
    for (match in Regex("""\b(?:class|object)\b""").findAll(code)) {
      // `X::class` is a class literal, not a declaration.
      if (code.startsWith("::", match.range.first - 2)) continue
      val end = headerEnd(code, match.range.last + 1) ?: continue
      // A bodiless declaration (`abstract class Base : AnAction()`) still counts as a supertype for the others.
      val bodyEnd = if (end.hasBody) matchingBrace(code, end.index) ?: continue else end.index - 1
      val headerText = code.substring(match.range.last + 1, end.index)
      val name = Regex("""^\s*(\w+)""").find(headerText)?.groupValues?.get(1)
      val line = code.substring(0, match.range.first).count { it == '\n' } + 1
      raws += Raw(name, supertypeList(headerText).orEmpty(), line, end.index, bodyEnd)
    }
    val updateFun = Regex("""\bfun\s+update\s*\(\s*\w+\s*:\s*[\w.]*\bAnActionEvent\b""")
    val threadFun = Regex("""\bfun\s+getActionUpdateThread\s*\(""")
    return raws.map { raw ->
      // The body without its nested declarations: a nested action's members belong to it, not to its parent.
      val own = StringBuilder(if (raw.bodyEnd >= raw.bodyStart) code.substring(raw.bodyStart, raw.bodyEnd + 1) else "")
      raws.filter { it !== raw && it.bodyStart > raw.bodyStart && it.bodyEnd < raw.bodyEnd }.forEach { nested ->
        for (i in nested.bodyStart..nested.bodyEnd) own.setCharAt(i - raw.bodyStart, ' ')
      }
      val body = own.toString()
      Decl(
        name = raw.name,
        supertypes = raw.supertypes,
        where = "$fileName:${raw.line} ${raw.name ?: "object : ${raw.supertypes.firstOrNull()}"}",
        overridesUpdate = updateFun.containsMatchIn(body),
        declaresUpdateThread = threadFun.containsMatchIn(body),
      )
    }
  }

  private class HeaderEnd(val index: Int, val hasBody: Boolean)

  /**
   * Where the header after a class or object keyword ends: at the body's `{`, or, for a declaration without a
   * body, where the next statement starts. Null when there is no header to read. Only parentheses nest here;
   * angle brackets count only outside them, where they can only be type arguments, so a `() -> Unit`
   * parameter or an `a < b` default cannot unbalance the header.
   */
  private fun headerEnd(code: String, from: Int): HeaderEnd? {
    var parens = 0
    var angles = 0
    var i = from
    while (i < code.length) {
      val c = code[i]
      val top = parens == 0 && angles == 0
      when {
        c == '(' -> parens++
        c == ')' -> parens--
        parens == 0 && c == '<' -> angles++
        parens == 0 && c == '>' && code.getOrNull(i - 1) != '-' -> angles--
        top && c == '{' -> return HeaderEnd(i, hasBody = true)
        top && (c == '}' || c == ';' || c == '=') -> return HeaderEnd(i, hasBody = false)
        top && c == '\n' -> {
          // A header continues onto the next line only around a `:`, a `,` or an opening bracket.
          val before = code.substring(from, i).trimEnd().lastOrNull()
          val after = code.substring(i).trimStart().firstOrNull()
          if (before !in listOf(':', ',', '(', '<') && after !in listOf(':', ',', '{', '(', '<')) {
            return HeaderEnd(i, hasBody = false)
          }
        }
      }
      i++
    }
    return null
  }

  /** Simple names of the direct supertypes in a declaration header, or null when it declares none. */
  private fun supertypeList(header: String): List<String>? {
    val start = topLevelIndex(header, ':') ?: return null
    return splitTopLevel(header.substring(start + 1)).map { type ->
      type.trim().substringBefore('(').substringBefore('<').trim().substringAfterLast('.')
    }
  }

  /** The first [target] outside parentheses and type arguments, or null. */
  private fun topLevelIndex(text: String, target: Char): Int? {
    var parens = 0
    var angles = 0
    for ((i, c) in text.withIndex()) {
      when {
        c == '(' -> parens++
        c == ')' -> parens--
        parens == 0 && c == '<' -> angles++
        parens == 0 && c == '>' && text.getOrNull(i - 1) != '-' -> angles--
        parens == 0 && angles == 0 && c == target -> return i
      }
    }
    return null
  }

  private fun splitTopLevel(text: String): List<String> {
    val parts = mutableListOf<String>()
    var rest = text
    while (true) {
      val comma = topLevelIndex(rest, ',') ?: break
      parts += rest.substring(0, comma)
      rest = rest.substring(comma + 1)
    }
    parts += rest
    return parts
  }

  private fun matchingBrace(code: String, open: Int): Int? {
    var depth = 0
    for (i in open until code.length) {
      when (code[i]) {
        '{' -> depth++
        '}' -> if (--depth == 0) return i
      }
    }
    return null
  }

  /**
   * [source] with comments and string literal contents replaced by spaces, newlines kept. String templates
   * are code: their braces count, and a string nested inside a template is blanked in turn. A raw string
   * closes on the last quote of a run of three or more, as Kotlin reads `"""a""""`.
   */
  private fun codeOnly(source: String): String {
    val out = StringBuilder(source.length)
    // One frame per open string (`false`) or template expression (`true`); a string frame records rawness.
    val strings = ArrayDeque<Boolean>()
    val templateDepths = ArrayDeque<Int>()
    val inTemplate = ArrayDeque<Boolean>()
    fun blank(c: Char) = out.append(if (c == '\n') '\n' else ' ')
    fun quoteRun(at: Int): Int {
      var n = 0
      while (at + n < source.length && source[at + n] == '"') n++
      return n
    }
    var i = 0
    while (i < source.length) {
      val c = source[i]
      if (inTemplate.lastOrNull() == false) {
        val raw = strings.last()
        when {
          !raw && c == '\\' -> {
            blank(c)
            if (i + 1 < source.length) blank(source[i + 1])
            i += 2
          }
          c == '$' && source.startsWith("\${", i) -> {
            out.append("  ")
            inTemplate.addLast(true)
            templateDepths.addLast(0)
            i += 2
          }
          raw && quoteRun(i) >= 3 -> {
            val run = quoteRun(i)
            repeat(run) { out.append(' ') }
            strings.removeLast()
            inTemplate.removeLast()
            i += run
          }
          !raw && c == '"' -> {
            blank(c)
            strings.removeLast()
            inTemplate.removeLast()
            i++
          }
          else -> {
            blank(c)
            i++
          }
        }
        continue
      }
      when {
        source.startsWith("//", i) -> {
          while (i < source.length && source[i] != '\n') i++
        }
        source.startsWith("/*", i) -> {
          var depth = 0
          while (i < source.length) {
            if (source.startsWith("/*", i)) {
              depth++
              out.append("  ")
              i += 2
            } else if (source.startsWith("*/", i)) {
              depth--
              out.append("  ")
              i += 2
              if (depth == 0) break
            } else {
              blank(source[i])
              i++
            }
          }
        }
        source.startsWith("\"\"\"", i) -> {
          out.append("   ")
          strings.addLast(true)
          inTemplate.addLast(false)
          i += 3
        }
        c == '"' -> {
          blank(c)
          strings.addLast(false)
          inTemplate.addLast(false)
          i++
        }
        c == '\'' -> {
          // A char literal: '{', '"', '\'', 'A'.
          val end = if (source.getOrNull(i + 1) == '\\') source.indexOf('\'', i + 3) else i + 2
          val stop = if (end < 0 || end >= source.length) i else end
          for (k in i..stop) blank(source[k])
          i = stop + 1
        }
        c == '{' && inTemplate.lastOrNull() == true -> {
          templateDepths.addLast(templateDepths.removeLast() + 1)
          out.append(c)
          i++
        }
        c == '}' && inTemplate.lastOrNull() == true -> {
          val depth = templateDepths.removeLast()
          if (depth == 0) {
            inTemplate.removeLast()
            out.append(' ')
          } else {
            templateDepths.addLast(depth - 1)
            out.append(c)
          }
          i++
        }
        else -> {
          out.append(c)
          i++
        }
      }
    }
    return out.toString()
  }

  // ─── plumbing ───

  private fun pluginXml(): String =
    javaClass.getResource("/META-INF/plugin.xml")?.readText() ?: error("plugin.xml is not on the test classpath")

  /** Every `.kt` under the plugin's main source set. */
  private fun pluginMainSources(): List<File> {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        val root = File(dir, candidate)
        if (File(root, "com/skydoves/compose/hotswan/HotReloadAction.kt").isFile) {
          return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }
      }
      dir = dir.parentFile
    }
    fail("plugin main sources not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }
}
