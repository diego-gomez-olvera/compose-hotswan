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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The standing pin against a dead persisted setting.**
 *
 * A setting declared in [HotSwanSettings], serialized into `workspace.xml`, and read by nothing that
 * changes behaviour is easy to ship: a scheduler using a `private val debounceDelayMs = 300L` of its own
 * satisfies every grep for the name, and a checkbox whose only references are the dialog writing the
 * value back to itself looks like a feature. A round-trip test through `getState`/`loadState` passes
 * whether or not anything ever reads a field: persistence is not consumption.
 *
 * So this file asks the only question that matters (**does some production code read this value?**) of
 * every persisted field, mechanically. Two exclusions:
 *
 * - `HotSwanConfigurable` does **not** count. A settings dialog reading a field to populate a control and
 *   writing it back is a closed loop.
 * - The test tree does **not** count, for the round-trip reason above.
 *
 * A field with no reader must be named in [KNOWN_DEAD] **with a reason**. That list is asserted to match
 * reality exactly in both directions: a new dead setting fails the build, and so does leaving a field on
 * the list after it is wired or deleted.
 *
 * ---
 *
 * **The other half: controls.** "Does code read this?" is the right question about a **field** and the
 * wrong one about a **control**: the harm a user feels is a checkbox that promises something no code
 * delivers. A control with no code shows up only as a dead field (and only until someone writes it an
 * excuse), and code gated behind a setting no control can reach passes the field check entirely.
 *
 * [KNOWN_DEAD]'s excuses also make claims about the dialog: `autoReloadOnSave` is excused because *"no
 * dialog control exists, so it makes no promise to a user"*. Add an "Auto reload on save" checkbox and
 * that excuse becomes false. So the second half below scans the dialog for the settings it binds and
 * requires each one to be backed by a setting production genuinely reads, which makes every "there is no
 * control for this" excuse an executable claim instead of a comment.
 */
class PersistedSettingsHaveReadersTest {

  companion object {
    /**
     * Fields with no production reader, each with the reason it is tolerated. **Adding to this list is a
     * decision, not a formality**: the whole point is that it cannot happen silently.
     */
    private val KNOWN_DEAD: Map<String, String> = mapOf(
      "autoReloadOnSave" to
        "DEAD, and the least harmful of the three: no dialog control exists, so it makes no promise to a " +
          "user — the only way to set it false is hand-editing workspace.xml, and nothing would change. " +
          "Left in place rather than deleted because auto-on-save is genuinely a switch this product " +
          "should have; wiring it means gating `FileChangeWatcher`'s dispatch, plus a control. Whoever " +
          "does that deletes this entry.",
      // `iosDiagnosticsLogging` is not on this list: `HotSwanService.start()` reads it
      // (`shouldArmIosDiagnosticsAtSessionStart`), so the stored value arms the tracer after an IDE restart
      // too. The second test below fails while a wired field is still excused here.
      "deviceSerial" to
        "DEAD BY DESIGN and documented as such at its declaration (\"Legacy, kept for XML compat\"). " +
          "`loadState` migrates it into `deviceSerials` and `setSelectedSerials` keeps writing it so an " +
          "older plugin build can still read the workspace file. Deleting it would silently drop the " +
          "device selection of anyone downgrading. NOTE for future greps: ~60 other `deviceSerial` hits " +
          "in this codebase are same-named parameters and locals — the `debounceDelayMs` shape at scale, " +
          "which is why the scan below requires a leading dot.",
    )

    /**
     * Fields consumed only through an accessor declared on [HotSwanSettings] itself. The indirection is
     * verified, not asserted: the helper must genuinely read the field, and production must genuinely
     * call the helper.
     */
    private val VIA_HELPER: Map<String, String> = mapOf(
      "customEnvVars" to "getCustomEnvMap(",
      "deviceSerials" to "getSelectedSerials(",
    )
  }

  // ═════════════ the pin ═════════════

  @Test fun `every persisted setting has a production reader, or a written reason why not`() {
    val fields = persistedFields()
    assertTrue("HotSwanSettings must still declare its settings as `var`s: found $fields", fields.size >= 20)

    val production = productionSources()
    val dead = fields.filter { field ->
      readerCount(field, production) == 0 && !isSatisfiedByHelper(field, production)
    }

    assertEquals(
      "a persisted setting with no production reader is a promise the product does not keep. Wire it, " +
        "delete it, or add it to KNOWN_DEAD with the reason — but not silently.",
      KNOWN_DEAD.keys.sorted(),
      dead.sorted(),
    )
  }

  @Test fun `the KNOWN_DEAD list cannot rot — every entry still names a real, still-dead field`() {
    val fields = persistedFields().toSet()
    val production = productionSources()
    for ((field, reason) in KNOWN_DEAD) {
      assertTrue("`$field` is on KNOWN_DEAD but is no longer declared — delete the entry", field in fields)
      assertEquals(
        "`$field` now HAS a production reader — delete its KNOWN_DEAD entry rather than leaving a stale " +
          "excuse next to working code",
        0,
        readerCount(field, production),
      )
      assertTrue("every KNOWN_DEAD entry must carry a real reason, not a placeholder", reason.length > 80)
    }
  }

  @Test fun `the helper indirection is real at both ends`() {
    val settingsSrc = stripComments(settingsFile().readText())
    val production = productionSources()
    for ((field, helper) in VIA_HELPER) {
      val helperName = helper.removeSuffix("(")
      val body = settingsSrc.substringAfter("fun $helperName", "")
      assertTrue("`$helperName` must be declared on HotSwanSettings", body.isNotEmpty())
      assertTrue(
        "`$helperName` must actually read `$field`, or the indirection is imaginary",
        body.take(400).contains(field),
      )
      assertTrue(
        "…and production must actually call `$helperName`",
        production.values.any { it.contains(helper) },
      )
    }
  }

  @Test fun `the deleted dead knob is gone from BOTH the model and the dialog`() {
    // The specific regression guard: re-adding the field without a reader would be caught by the pin
    // above, but re-adding the checkbox with no behaviour behind it is the actual user-facing harm.
    val settingsSrc = settingsFile().readText()
    // Comment-stripped on purpose: both files explain the deletion, and the explanation quotes the
    // label. What must not come back is the control, not the account of why it went.
    val dialog = stripComments(File(settingsFile().parentFile, "HotSwanConfigurable.kt").readText())
    assertFalse(
      "`enableDaemonWarmUp` must not come back without a reader",
      Regex("""var enableDaemonWarmUp""").containsMatchIn(stripComments(settingsSrc)),
    )
    assertFalse(
      "the checkbox promised a Gradle-daemon pre-warm that does not exist for Android at all",
      dialog.contains("Pre-warm Gradle daemon"),
    )
    assertFalse("…nor may the control field linger", dialog.contains("enableDaemonWarmUpCheckbox"))
    assertTrue(
      "…and the deletion must stay explained where the next person will look",
      settingsSrc.contains("enableDaemonWarmUp") && settingsSrc.contains("first-reload-latency"),
    )
  }

  // ═══ the other direction: a control that promises what no code delivers ═══

  @Test fun `every control the settings dialog binds is backed by a setting production reads`() {
    val persisted = persistedFields().toSet()
    val controlled = controlledFields(dialogFile().readText(), persisted)
    // Vacuity guard, and it is not a formality: `lyingControls` returns an empty list both when every
    // control is honest and when the scan found no controls at all. Without this, renaming the dialog's
    // `settings` accessor would turn this whole section green and silent.
    assertTrue("the scan must actually find the dialog's bindings: $controlled", controlled.size >= 15)
    assertTrue(
      "…including two known bindings, or the scan is not looking at the real dialog",
      controlled.containsAll(listOf("iosDiagnosticsLogging", "literalPatching")),
    )

    assertEquals(
      "a control bound to a setting no production code reads is a lying control: " +
        "the user ticks a box, presses OK, and nothing whatsoever changes. Wire it or delete the control " +
        "— adding the field to KNOWN_DEAD does NOT make a lying checkbox acceptable.",
      emptyList<String>(),
      lyingControls(dialogFile().readText(), persisted, productionSources()),
    )
  }

  @Test fun `no KNOWN_DEAD setting may carry a control — that is what its excuse claims`() {
    // The specific rot this closes. `autoReloadOnSave` is excused *because* "no dialog control exists";
    // `deviceSerial` because it is legacy XML-compat. Both sentences are about the dialog and neither was
    // ever checked. This turns them into assertions.
    val controlled = controlledFields(dialogFile().readText(), persistedFields().toSet()).toSet()
    assertEquals(
      "a field on KNOWN_DEAD has NO production reader by definition, so giving it a control ships a " +
        "checkbox that does nothing — and the excuse next to it would still read as if that were fine",
      emptySet<String>(),
      controlled intersect KNOWN_DEAD.keys,
    )
  }

  @Test fun `the enableDaemonWarmUp shape is caught from the CONTROL side`() {
    // The dead-control shape, transcribed: the dialog binds it in all three of the Configurable's
    // methods, and production reads it nowhere. A field-only pin could catch this only as a dead field,
    // i.e. only until someone wrote it an excuse.
    val dialog = """
      enableDaemonWarmUpCheckbox = JCheckBox("Pre-warm Gradle daemon after IDE Run", settings.enableDaemonWarmUp)
      override fun isModified() = checkbox.isSelected != settings.enableDaemonWarmUp
      override fun apply() { settings.enableDaemonWarmUp = checkbox.isSelected }
    """.trimIndent()
    val persisted = setOf("enableDaemonWarmUp", "literalPatching")
    assertEquals(listOf("enableDaemonWarmUp"), controlledFields(dialog, persisted))
    assertEquals(
      "a control whose field nothing reads must be flagged",
      listOf("enableDaemonWarmUp"),
      lyingControls(dialog, persisted, mapOf("HotSwanService.kt" to "fun onAppRunCompleted() { }")),
    )
    // …and the same dialog must go green the moment production genuinely reads it, or the gate is a
    // blanket ban on controls rather than a check.
    assertEquals(
      emptyList<String>(),
      lyingControls(dialog, persisted, mapOf("X.kt" to "if (settings.enableDaemonWarmUp) prewarm()")),
    )
  }

  @Test fun `prose and a commented-out control do not count as controls`() {
    // `HotSwanConfigurable` explains the deleted checkbox in its place, quoting the label and
    // the field. If that account registered as a binding, the file would fail for describing its own fix.
    val explained = """
      // The "Pre-warm Gradle daemon after IDE Run" checkbox that sat here is GONE,
      // along with settings.enableDaemonWarmUp. It was shipping a promise nothing kept.
      /* val old = settings.enableDaemonWarmUp */
      literalPatchingCheckbox = JCheckBox("Enable literal hot patching", settings.literalPatching)
    """.trimIndent()
    assertEquals(
      listOf("literalPatching"),
      controlledFields(explained, setOf("enableDaemonWarmUp", "literalPatching")),
    )
  }

  @Test fun `a longer bound field is not mistaken for a shorter one`() {
    // The dialog binds `deviceSerials`; `deviceSerial` is KNOWN_DEAD and must not read as controlled, or
    // the test above would fail forever on a field whose whole point is that it has no control.
    val dialog = "deviceSerialsField = JTextField(settings.deviceSerials, 30)"
    assertEquals(
      listOf("deviceSerials"),
      controlledFields(dialog, setOf("deviceSerial", "deviceSerials")),
    )
  }

  // ═════════════ the detector is not vacuous: it separates a reader from the shapes that fooled us ═══════

  @Test fun `a debounceDelayMs shadow reads as DEAD`() {
    // A shadowing constant, transcribed: four schedulers passing a private constant of the same name.
    // Every grep for `debounceDelayMs` hits; not one hit is a read of the setting. If the detector below
    // counted bare identifiers, it would call this live, and this whole file would be theatre.
    val shadowed = mapOf(
      "FileChangeWatcher.kt" to
        """
        private val debounceDelayMs = 300L
        fun schedule() = timer.schedule(debounceDelayMs) { flush(debounceDelayMs) }
        """.trimIndent(),
    )
    assertEquals("the shadow shape must read as DEAD", 0, readerCount("debounceDelayMs", shadowed))

    val fixed = mapOf(
      "FileChangeWatcher.kt" to "val d = HotSwanSettings.getInstance(project).debounceDelayMs",
    )
    assertEquals("…and the fix must read as LIVE", 1, readerCount("debounceDelayMs", fixed))
  }

  @Test fun `prose, KDoc and a commented-out reader do not count as readers`() {
    // The dead-hook shape: documentation mentions and a no-op hook.
    val proseOnly = mapOf(
      "HotSwanService.kt" to
        """
        /** Reads [HotSwanSettings.enableDaemonWarmUp] one day. */
        // if (settings.enableDaemonWarmUp) prewarm()
        fun onAppRunCompleted() { /* no-op */ }
        """.trimIndent(),
    )
    assertEquals(0, readerCount("enableDaemonWarmUp", proseOnly))
    assertEquals(1, readerCount("enableDaemonWarmUp", mapOf("X.kt" to "if (settings.enableDaemonWarmUp) prewarm()")))
  }

  @Test fun `a longer field name is not mistaken for a shorter one`() {
    // `deviceSerial` vs `deviceSerials`: without the word boundary, the legacy dead field would look live
    // on every one of the multi-device field's ~30 readers.
    val src = mapOf("HotReloadService.kt" to "settings.deviceSerials.split(\",\")")
    assertEquals("`deviceSerial` must NOT be satisfied by `deviceSerials`", 0, readerCount("deviceSerial", src))
    assertEquals(1, readerCount("deviceSerials", src))
  }

  @Test fun `the settings dialog and the test tree are excluded from the scan`() {
    val scanned = productionSources().keys
    assertTrue("the scan must actually see the production tree", scanned.size > 20)
    assertFalse("the dialog is a closed loop, not a reader", scanned.any { it.endsWith("HotSwanConfigurable.kt") })
    assertFalse("the model itself is not its own reader", scanned.any { it.endsWith("HotSwanSettings.kt") })
    assertTrue("…but the rest of the plugin is in scope", scanned.any { it.endsWith("HotReloadService.kt") })
    assertFalse("round-trip tests must never satisfy this pin", scanned.any { it.contains("/src/test/") })
  }

  // ─── the detector ───

  /**
   * Reads of `field` as a member (`something.field`), which is the only shape a settings read can take,
   * and, critically, not the shape a same-named local, parameter or private constant takes. Comments are
   * stripped first: a KDoc naming the field is documentation, not consumption.
   */
  private fun readerCount(field: String, sources: Map<String, String>): Int =
    sources.values.sumOf { src ->
      Regex("""\.$field\b""").findAll(stripComments(src)).count()
    }

  /**
   * The persisted settings the dialog binds a control to: every promise the UI makes.
   *
   * `\bsettings\.(\w+)\b` and not a bare name: `HotSwanConfigurable` reads its model through exactly one
   * accessor (`private val settings: HotSwanSettings get() = …`), so a member access off it is what a
   * binding looks like, and a same-named local cannot fake one. `\w+` is greedy, which is what stops
   * `settings.deviceSerials` from registering the legacy `deviceSerial` as controlled.
   *
   * Filtered against [persisted] rather than trusted: `settings.getSelectedSerials()` and any future
   * helper call are method calls, not settings.
   */
  private fun controlledFields(dialogSrc: String, persisted: Set<String>): List<String> =
    Regex("""\bsettings\.(\w+)\b""")
      .findAll(stripComments(dialogSrc))
      .map { it.groupValues[1] }
      .filter { it in persisted }
      .distinct()
      .sorted()
      .toList()

  /** Controls whose backing setting no production code reads (i.e. checkboxes that do nothing). */
  private fun lyingControls(
    dialogSrc: String,
    persisted: Set<String>,
    production: Map<String, String>,
  ): List<String> =
    controlledFields(dialogSrc, persisted)
      .filter { readerCount(it, production) == 0 && !isSatisfiedByHelper(it, production) }

  private fun dialogFile(): File = File(settingsFile().parentFile, "HotSwanConfigurable.kt")
    .also { assertTrue("the settings dialog must exist for the control audit to mean anything", it.isFile) }

  private fun isSatisfiedByHelper(field: String, sources: Map<String, String>): Boolean =
    VIA_HELPER[field]?.let { helper -> sources.values.any { helper in stripComments(it) } } ?: false

  /**
   * Every `var` persisted by either of the plugin's project-level [PersistentStateComponent]s.
   *
   * Scanning only `HotSwanSettings.kt` would leave the guard blind to `VariantMemoStore` and to the next
   * component written. The rule is about persisted state with no reader, not about one class.
   */
  private fun persistedFields(): List<String> =
    persistedStateFiles().flatMap { file ->
      Regex("""^\s*var\s+(\w+)\s*:""", RegexOption.MULTILINE)
        .findAll(stripComments(file.readText()))
        .map { it.groupValues[1] }
    }

  private fun productionSources(): Map<String, String> {
    val dir = settingsFile().parentFile
    val excluded = persistedStateFiles().map { it.name }.toSet() + "HotSwanConfigurable.kt"
    return dir.walkTopDown()
      .filter { it.isFile && it.extension == "kt" }
      .filter { it.name !in excluded }
      .associate { it.path to it.readText() }
  }

  /** The declaring files of the plugin's persisted state. Neither counts as a reader of its own field. */
  private fun persistedStateFiles(): List<File> =
    listOf(settingsFile(), File(settingsFile().parentFile, "VariantMemo.kt"))
      .onEach { assertTrue("${it.name} must exist for the audit to be exhaustive", it.isFile) }

  private fun settingsFile(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/HotSwanSettings.kt").takeIf { it.isFile }
          ?.let { return it }
      }
      dir = dir.parentFile
    }
    fail("HotSwanSettings.kt not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun stripComments(src: String): String =
    src.lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }
}
