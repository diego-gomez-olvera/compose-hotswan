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

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The learned variant, remembered.**
 *
 * HotSwan guesses the `hotReload<Variant>` task by text-scanning `app/build.gradle.kts` for
 * `productFlavors {}`. A project that declares its flavors in a convention plugin defeats the scan: the
 * guess is `:app:hotReloadDebug`, and Gradle answers *"hotReloadDebug is ambiguous"* only after
 * configuring every project on a cold daemon, with zero tasks executed. The right suffix is then learned
 * by probing the running app, and this memo keeps it across IDE restarts.
 *
 * Persisting it is cheap. Persisting it *safely* is the part with content, because without process
 * death to clear it the memo needs its own invalidation. This file pins that.
 *
 * The load-bearing claim is the **narrowness** of the invalidation. `ok=false, reloadedCount=null` is
 * shared by three completely different events (a task that does not exist, an ambiguous task name, and
 * a plain Kotlin compile error), and only the first means "the remembered variant is wrong". Forgetting
 * on the second would fight the recovery path for its own input; forgetting on the third would make
 * every typo re-buy the slow round trip on the following save. Most of the tests below exist to hold
 * that line.
 */
class PersistedVariantMemoTest {

  // ═════════════ 1. the invalidation signal, and everything it must not fire on ═════════════

  @Test fun `both Gradle phrasings of a missing task are recognised`() {
    // Real Gradle output, both clauses of the same failure.
    val cannotLocate =
      "* What went wrong:\nCannot locate tasks that match ':app:hotReloadDemoDebug' as task " +
        "'hotReloadDemoDebug' not found in project ':app'."
    assertTrue(hotReloadTaskMissingInOutput(cannotLocate, ":app", "DemoDebug"))
    assertTrue(
      "the tail clause alone must also match — Gradle prints it without the head in some layouts",
      hotReloadTaskMissingInOutput("Task 'hotReloadDemoDebug' not found in project ':app'.", ":app", "DemoDebug"),
    )
  }

  @Test fun `an AMBIGUOUS task name must not forget anything`() {
    // This is recovery's own input. Forgetting here would delete the memo the very reload that is about
    // to re-learn it, and on a project that reaches ambiguity with a memo (a second flavored module) it
    // would thrash the entry on every save.
    val ambiguous =
      "Cannot locate tasks that match ':app:hotReloadDebug' as task 'hotReloadDebug' is ambiguous in " +
        "project ':app'. Candidates are: 'hotReloadDemoDebug', 'hotReloadProdDebug'."
    assertFalse(hotReloadTaskMissingInOutput(ambiguous, ":app", "Debug"))
    assertTrue(
      "…and it must still be the recovery path's input, unchanged",
      parseAmbiguousHotReloadCandidates(ambiguous).isNotEmpty(),
    )
  }

  @Test fun `a compile error must not forget the variant`() {
    // The failure that shares the arming condition and is a hundred times more common. A memo dropped on
    // every typo would re-buy a wasted configuration phase on the developer's next save: the exact cost
    // this memo exists to remove, handed back with interest.
    val compileError =
      "> Task :app:compileDemoDebugKotlin FAILED\n" +
        "e: file:///p/app/src/main/kotlin/Home.kt:42:11 Unresolved reference: foo\n" +
        "Execution failed for task ':app:compileDemoDebugKotlin'."
    assertFalse(hotReloadTaskMissingInOutput(compileError, ":app", "DemoDebug"))
  }

  @Test fun `the match is keyed on THIS module and THIS task, not on the phrase`() {
    val other = "Cannot locate tasks that match ':other:hotReloadDemoDebug' as task " +
      "'hotReloadDemoDebug' not found in project ':other'."
    assertFalse("another module's missing task must not forget ours", hotReloadTaskMissingInOutput(other, ":app", "DemoDebug"))
    assertTrue("…and must forget its own", hotReloadTaskMissingInOutput(other, ":other", "DemoDebug"))

    val wrongSuffix = "Cannot locate tasks that match ':app:hotReloadProdDebug' as task " +
      "'hotReloadProdDebug' not found in project ':app'."
    assertFalse(
      "a different variant of the same module is a different task",
      hotReloadTaskMissingInOutput(wrongSuffix, ":app", "DemoDebug"),
    )
  }

  @Test fun `the 'Cannot locate tasks' head alone must not forget anything`() {
    // The head clause is identical across three different failures (task missing, task ambiguous, and
    // project missing), so keying on it would forget a perfectly good memo on two of the three. The iOS
    // sibling can key on the head only because its task names are never ambiguous.
    val projectMissing =
      "Cannot locate tasks that match ':app:hotReloadDemoDebug' as project 'app' not found in root project 'example'."
    assertFalse(
      "a missing PROJECT says nothing about which variant is right",
      hotReloadTaskMissingInOutput(projectMissing, ":app", "DemoDebug"),
    )
  }

  @Test fun `a blank module or suffix can never match`() {
    // A hand-edited workspace.xml is the only way to get here, and an empty suffix would otherwise build
    // `:app:hotReload` and then match a substring of every real task name.
    assertFalse(hotReloadTaskMissingInOutput("Cannot locate tasks that match ':app:hotReload'", ":app", ""))
    assertFalse(hotReloadTaskMissingInOutput("anything", "", "DemoDebug"))
  }

  @Test fun `regex metacharacters in a module path cannot break the match`() {
    val out = "Task 'hotReloadDemoDebug' not found in project ':app.core+x'."
    assertTrue(hotReloadTaskMissingInOutput(out, ":app.core+x", "DemoDebug"))
    assertFalse(
      "…and `.` must not behave as a wildcard",
      hotReloadTaskMissingInOutput(out, ":appXcore+x", "DemoDebug"),
    )
  }

  // ═════════════ 2. the store ═════════════

  @Test fun `loadState round-trips entries and drops the ones that would build a nonexistent task`() {
    val saved = VariantMemoStore().apply {
      learnedVariants[":app"] = "DemoDebug"
      learnedVariants[":other"] = "DevDebug"
      learnedVariants[":blank"] = "   "
      learnedVariants["   "] = "Debug"
    }
    val loaded = VariantMemoStore().apply { loadState(saved) }
    assertEquals("DemoDebug", loaded.learnedVariants[":app"])
    assertEquals("DevDebug", loaded.learnedVariants[":other"])
    assertFalse("a blank suffix would build `:blank:hotReload`", loaded.learnedVariants.containsKey(":blank"))
    assertFalse("a blank module is not a module path", loaded.learnedVariants.containsKey("   "))
  }

  @Test fun `loading must not surrender the thread-safe map`() {
    // The read site is reached from the reload coroutine, the manual action's background task and the
    // bridge's HTTP threads. `XmlSerializerUtil.copyBean` (the idiom the sibling settings component uses)
    // would take xmlb's own plain HashMap by reference and silently end that guarantee.
    val loaded = VariantMemoStore().apply { loadState(VariantMemoStore().apply { learnedVariants[":app"] = "DemoDebug" }) }
    assertTrue(
      "the live map must stay concurrent after a load, got ${loaded.learnedVariants.javaClass.name}",
      loaded.learnedVariants is java.util.concurrent.ConcurrentMap<*, *>,
    )
    assertTrue(
      "…and must not alias the deserialized bean's map",
      VariantMemoStore().let { fresh ->
        val src = VariantMemoStore().apply { learnedVariants[":app"] = "DemoDebug" }
        fresh.loadState(src)
        src.learnedVariants[":late"] = "Debug"
        !fresh.learnedVariants.containsKey(":late")
      },
    )
  }

  @Test fun `THE claim — the map actually survives a real xmlb serialize plus deserialize`() {
    // The single most important assertion in this file, and the one every other test here would pass
    // without. Everything above verifies the memo's logic; none of it verifies that IntelliJ's
    // `com.intellij.util.xmlb` (which actually writes `workspace.xml`) can serialize a bare
    // `var learnedVariants: MutableMap<String, String>` at all. If it silently skipped the field, the memo
    // would be discarded on every IDE restart and every other test here would still pass. So drive the
    // real serializer, not a model of it.
    val saved = VariantMemoStore().apply {
      learnedVariants[":app"] = "DemoDebug"
      learnedVariants[":app:androidApp"] = "DevDebug"
    }
    val element = com.intellij.util.xmlb.XmlSerializer.serialize(saved.getState())
    val xml = com.intellij.openapi.util.JDOMUtil.write(element)
    assertTrue("the field must reach the XML at all: $xml", xml.contains("learnedVariants"))
    assertTrue("…with the key", xml.contains(":app:androidApp"))
    assertTrue("…and the value", xml.contains("DevDebug"))

    val restored = VariantMemoStore().apply {
      loadState(com.intellij.util.xmlb.XmlSerializer.deserialize(element, VariantMemoStore::class.java))
    }
    assertEquals("DemoDebug", restored.learnedVariants[":app"])
    assertEquals("DevDebug", restored.learnedVariants[":app:androidApp"])
    assertEquals(2, restored.learnedVariants.size)
  }

  @Test fun `getState hands the serializer a SNAPSHOT, never the live map`() {
    // The sibling `HotSwanSettings` returns `this`, and that is safe there because every one of its
    // fields is an immutable scalar. It is not safe for a map. xmlb's `MapBinding` serializes in two
    // passes (snapshot the keys, then `get(key)` for each), and this map is mutated from the reload
    // coroutine while the platform saves `workspace.xml` on its own schedule. A `remove` between the two
    // passes makes `get` return null, `serializeKeyOrValue` then silently omits the attribute, and the
    // resulting `<entry key=":app" />` comes back on the next project open as `put(key, null)`, which a
    // ConcurrentHashMap answers with a NullPointerException, at project open, for the user.
    val store = VariantMemoStore()
    store.learnedVariants[":app"] = "DemoDebug"
    val state = store.getState()

    assertFalse("returning `this` re-opens the two-pass window", state === store)
    assertFalse("…and the map itself must not be shared either", state.learnedVariants === store.learnedVariants)
    assertEquals("the snapshot must carry the data", "DemoDebug", state.learnedVariants[":app"])

    // The property that actually closes the hazard: once handed out, nothing can mutate it.
    store.learnedVariants.remove(":app")
    store.learnedVariants[":other"] = "ProdDebug"
    assertEquals("a concurrent remove must not empty a snapshot mid-serialize", "DemoDebug", state.learnedVariants[":app"])
    assertEquals("…and a concurrent put must not appear in it", 1, state.learnedVariants.size)
  }

  @Test fun `a snapshot still round-trips through the real serializer`() {
    // getState() is what the platform serializes, so the xmlb pin above must hold for the snapshot too,
    // not merely for a hand-built store.
    val store = VariantMemoStore().apply { learnedVariants[":app"] = "DemoDebug" }
    val element = com.intellij.util.xmlb.XmlSerializer.serialize(store.getState())
    val restored = VariantMemoStore().apply {
      loadState(com.intellij.util.xmlb.XmlSerializer.deserialize(element, VariantMemoStore::class.java))
    }
    assertEquals("DemoDebug", restored.learnedVariants[":app"])
  }

  // ═════════════ 3. the two things the user actually sees ═════════════

  @Test fun `the remembered-variant notice names the module, the task and the way out`() {
    val line = rememberedVariantNotice(":app", "DemoDebug")
    assertTrue(line.contains(":app"))
    assertTrue("the user must be able to see WHICH task is being built", line.contains("hotReloadDemoDebug"))
    assertTrue("…and how to override it without knowing the internals", line.contains("Build Variant"))
    assertEquals("a routine progress note must not paint the log red", LogColor.NEUTRAL, classifyLogColor(line))
  }

  @Test fun `the forgotten-variant notice says what happened and what to do`() {
    val line = forgottenVariantNotice(":app", "DemoDebug")
    assertTrue(line.contains(":app:hotReloadDemoDebug"))
    assertTrue("the recovery must be stated, because it is not obvious", line.contains("Save again"))
    assertEquals(LogColor.NEUTRAL, classifyLogColor(line))
  }

  // ═════════════ 4. the wiring ═════════════

  @Test fun `the suffix cache IS the persisted store, not a field beside it`() {
    val src = pluginSource("HotReloadService.kt")
    assertTrue(
      "the memo must read through to the persisted component, or persistence is a second copy nothing " +
        "consults — the `debounceDelayMs` shape",
      normalize(src).contains(
        "private val resolvedSuffixCache: MutableMap<String, String> " +
          "get() = VariantMemoStore.getInstance(project).learnedVariants",
      ),
    )
    assertFalse(
      "the session-lifetime map must be gone, not shadowed",
      normalize(src).contains(
        "private val resolvedSuffixCache: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()",
      ),
    )
  }

  @Test fun `an explicit Build Variant still bypasses the memo entirely`() {
    // The pre-existing escape hatch, and the reason this change needs no new knob. It must keep winning:
    // a persisted memo that overrode the user's own setting would be unanswerable.
    assertTrue(
      normalize(pluginSource("HotReloadService.kt")).contains(
        "val cached = if (settings.buildVariant.isBlank()) resolvedSuffixCache[modulePath] else null",
      ),
    )
  }

  @Test fun `the forget runs before recovery, and only on the task-not-found signal`() {
    val src = normalize(pluginSource("HotReloadService.kt"))
    val forget = src.indexOf("forgetUnbuildableRememberedVariants(memoisedModules, firstResult.message, log)")
    val recover = src.indexOf("recoverFromAmbiguousVariant( firstResult,")
    assertTrue("the forget must be wired at all", forget > 0)
    assertTrue("…and must precede recovery, so a re-learn writes into a cleared slot", recover > forget)

    val body = memberBody(
      pluginSource("HotReloadService.kt"),
      "private fun forgetUnbuildableRememberedVariants(",
    )
    assertTrue(
      "the drop must be gated on the narrow signal — a bare `!ok` here forgets the variant on every " +
        "compile error and hands back the 17-30 s round trip",
      normalize(body).contains("if (!hotReloadTaskMissingInOutput(output, modulePath, suffix)) continue"),
    )
    assertTrue("…and it must actually remove the entry", normalize(body).contains("resolvedSuffixCache.remove(modulePath)"))
    assertTrue("…and say so", normalize(body).contains("log(forgottenVariantNotice(modulePath, suffix))"))
  }

  @Test fun `using a remembered variant is announced, once per session per module`() {
    val src = normalize(pluginSource("HotReloadService.kt"))
    assertTrue(
      "an invisible memo that outlives the session is a memo the user cannot disbelieve",
      src.contains("if (announcedVariantMemos.add(modulePath)) log(rememberedVariantNotice(modulePath, cached))"),
    )
    assertTrue(
      "…and the modules that rode on the memo must be recorded for the forget to target",
      src.contains("memoisedModules += modulePath"),
    )
  }

  @Test fun `the persistence is shaped so the pre-Gradle probe stays possible`() {
    // Probing the running app before ever invoking Gradle is a separate writer of this memo and must not
    // be blocked: the memo has to stay a plain module→suffix map with no assumption about how the suffix
    // was learned, so a probe simply becomes another writer.
    val store = VariantMemoStore()
    store.learnedVariants[":app"] = "DemoDebug"
    assertEquals(
      "the state must carry nothing but the mapping — a provenance field would have to be invented by " +
        "any future writer",
      setOf("learnedVariants"),
      VariantMemoStore::class.java.declaredFields
        .filterNot { it.isSynthetic || it.name == "Companion" }
        .map { it.name }
        .toSet(),
    )
  }

  // ─── source-scan plumbing ───

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
          ?.let { return stripComments(it.readText()) }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun stripComments(src: String): String =
    src.lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }

  private fun normalize(src: String): String = src.replace(Regex("""\s+"""), " ")

  private fun memberBody(src: String, signature: String): String {
    val from = src.indexOf(signature)
    assertTrue("`$signature` must still exist", from >= 0)
    var depth = 0
    var seen = false
    for (i in from until src.length) {
      when (src[i]) {
        '{' -> { depth++; seen = true }
        '}' -> { depth--; if (seen && depth == 0) return src.substring(from, i + 1) }
      }
    }
    fail("unbalanced braces after `$signature`")
    error("unreachable")
  }
}

/**
 * The memo is only persisted if the platform actually knows about the component. A `@State` annotation on
 * a class nobody registers, or that `getService` cannot instantiate, persists nothing, and would fail
 * invisibly, with every unit test above still green.
 */
class VariantMemoStoreServiceTest : BasePlatformTestCase() {

  fun testStoreIsARegisteredProjectService() {
    assertNotNull(
      "VariantMemoStore must resolve as a project service, or nothing is persisted",
      project.getService(VariantMemoStore::class.java),
    )
    assertTrue(
      "…and getInstance must hand back that same instance, so the reload path and the platform share one map",
      VariantMemoStore.getInstance(project) === project.getService(VariantMemoStore::class.java),
    )
  }

  fun testTheReloadServiceReadsAndWritesThatSameInstance() {
    // The end-to-end shape of the memo, without Gradle: what the store holds is what the reload path's
    // cache reads. Verified through the store because `resolvedSuffixCache` is private, but it is a
    // `get()` onto exactly this map, which `PersistedVariantMemoTest` pins textually.
    val store = VariantMemoStore.getInstance(project)
    try {
      store.learnedVariants[":app"] = "DemoDebug"
      assertEquals("DemoDebug", VariantMemoStore.getInstance(project).learnedVariants[":app"])
      assertNotNull(HotReloadService.getInstance(project))
    } finally {
      // Light tests share one project across the class: a leaked memo would leak into every other test.
      store.learnedVariants.clear()
    }
  }
}
