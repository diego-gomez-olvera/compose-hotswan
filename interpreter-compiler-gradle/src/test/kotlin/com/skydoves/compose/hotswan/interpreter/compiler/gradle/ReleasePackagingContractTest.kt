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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Properties

/**
 * Contracts on what the published artifacts contain. Both defects guarded here are only observable in
 * an artifact that has already been uploaded, and Maven Central artifacts are immutable.
 *
 * (1) Gradle loads `gradle.properties` through [java.util.Properties], whose stream form decodes
 * ISO-8859-1, so a raw multi-byte UTF-8 character is corrupted into the generated POM. The invariant is
 * the mechanism rather than any wording: an ISO-8859-1 load and a UTF-8 load of the same file must
 * agree. Plain ASCII and `\uXXXX` escapes both pass.
 *
 * (2) `SwingMainThreadExecutor`, in the `:interpreter-runtime-core` jar, is statically reachable from
 * the Android dispatch path, so D8/R8 resolves `java.awt.*` while dexing a consumer app. The
 * `-dontwarn` rules therefore ship from both the AAR and the core jar (a graph can reach the core jar
 * without the AAR). These tests keep the two lists identical and keep them from widening into a
 * `java.awt.**` blanket that would hide a genuinely unintended desktop reference.
 */
class ReleasePackagingContractTest {

  // ── (1) gradle.properties encoding ────────────────────────────────────────────────────────

  /**
   * An ISO-8859-1 load (what Gradle does) and a UTF-8 load of the same `gradle.properties` must produce
   * identical values. A raw U+2014 (`e2 80 94`) makes the two loads disagree, while an ASCII hyphen, or
   * the same character written as a `\uXXXX` escape, makes them agree.
   */
  @Test fun `every publishable gradle-properties value decodes the same as ISO-8859-1 and as UTF-8`() {
    for (file in publishableGradleProperties()) {
      val asGradleReads = Properties().apply { file.inputStream().use { load(it) } }
      val asAuthorWrote = Properties().apply { file.reader(Charsets.UTF_8).use { load(it) } }
      assertEquals(
        "key set must not depend on the charset: ${file.path}",
        asAuthorWrote.stringPropertyNames(),
        asGradleReads.stringPropertyNames(),
      )
      for (key in asAuthorWrote.stringPropertyNames()) {
        assertEquals(
          "MOJIBAKE in ${file.path}, key `$key`. Gradle reads gradle.properties as ISO-8859-1, so a " +
            "raw UTF-8 character here is corrupted into the published POM — and Central POMs are " +
            "IMMUTABLE. Use plain ASCII (preferred) or a `\\uXXXX` escape, which Properties expands " +
            "identically under both charsets.",
          asAuthorWrote.getProperty(key),
          asGradleReads.getProperty(key),
        )
      }
    }
  }

  /**
   * The same defect seen from the other side, and the reason the check above is not merely stylistic: an
   * ISO-8859-1-decoded UTF-8 continuation byte lands in the C1 control range (U+0080…U+009F). No POM
   * metadata value has any business containing a control character, so finding one is proof of a
   * charset accident, including a value someone pasted back in already corrupted.
   */
  @Test fun `no publishable POM value contains a C1 control character`() {
    for (file in publishableGradleProperties()) {
      val loaded = Properties().apply { file.inputStream().use { load(it) } }
      for (key in loaded.stringPropertyNames()) {
        val value = loaded.getProperty(key)
        val offender = value.firstOrNull { it.code in 0x80..0x9F || it.code < 0x20 }
        assertTrue(
          "${file.path} key `$key` decodes to the control character " +
            "U+${offender?.code?.toString(16)?.uppercase()?.padStart(4, '0')} — the signature of a " +
            "UTF-8 byte read as ISO-8859-1. Value: $value",
          offender == null,
        )
      }
    }
  }

  // ── (2) consumer ProGuard/R8 rules ────────────────────────────────────────────────────────

  /**
   * The AAR (`consumerProguardFiles`) and the core JAR (`META-INF/proguard/`, auto-applied by AGP/R8
   * from any jar on the runtime classpath) must suppress the same set, so whichever artifact a
   * consumer's graph reaches, it gets the full suppression.
   */
  @Test fun `the AWT suppression set is identical in the AAR and in the core jar`() {
    val aar = dontwarnRulesOf(repoFile(AAR_CONSUMER_RULES))
    val jar = dontwarnRulesOf(repoFile(CORE_CONSUMER_RULES))
    assertEquals(
      "`$AAR_CONSUMER_RULES` and `$CORE_CONSUMER_RULES` must stay in lockstep: the class that needs " +
        "the suppression (SwingMainThreadExecutor) lives in the CORE jar, but the ordinary Android " +
        "consumer only sees the AAR's rules — a rule present in one artifact and missing from the " +
        "other is a hard R8 failure for whichever consumer reaches the wrong one.",
      aar,
      jar,
    )
    assertTrue(
      "the four AWT/Swing types javap reports on SwingMainThreadExecutor must all be suppressed",
      jar.containsAll(
        listOf(
          "-dontwarn java.awt.EventQueue",
          "-dontwarn java.awt.event.ActionEvent",
          "-dontwarn java.awt.event.ActionListener",
          "-dontwarn javax.swing.Timer",
        ),
      ),
    )
  }

  /**
   * Scope guard. A `java.awt.**` blanket would silence the four known types and any genuinely new,
   * unintended desktop-only reference that later leaks into the Android path, turning a loud,
   * actionable build error into silence. Every `-dontwarn` must name one exact type.
   */
  @Test fun `no consumer rule uses a wildcard blanket`() {
    for (rel in listOf(AAR_CONSUMER_RULES, CORE_CONSUMER_RULES)) {
      for (rule in dontwarnRulesOf(repoFile(rel))) {
        assertFalse(
          "$rel: `$rule` is a blanket. It would also hide an unintended new desktop-only reference " +
            "leaking into the Android dispatch path; name each type exactly instead.",
          rule.contains('*'),
        )
      }
    }
  }

  /**
   * The core jar ships suppression only. A `-keep` here would pin a symbol this artifact does not
   * contain: the single `Class.forName` HotSwan owns (`Interpreter.kt` to `...runtime.HotSwanSelfBootstrap`)
   * resolves an AAR class, so that keep rule belongs to the AAR.
   */
  @Test fun `the core jar rules contain no keep directive`() {
    for (rule in effectiveRulesOf(repoFile(CORE_CONSUMER_RULES))) {
      assertTrue(
        "$CORE_CONSUMER_RULES may only suppress diagnostics, but found: $rule",
        rule.startsWith("-dontwarn "),
      )
    }
  }

  /**
   * Resource-path collision guard. Consumer rules shipped from a jar all land at the single flat path
   * `META-INF/proguard/`, so two HotSwan modules using the same basename would collide the moment a
   * consumer (or a shadow/relocate step) merges them, with one artifact's rules silently winning. Every
   * module's file must be uniquely named.
   */
  @Test fun `every jar-shipped proguard resource has a module-unique basename`() {
    val byName = HashMap<String, MutableList<String>>()
    for (module in (repoRoot().listFiles() ?: emptyArray()).filter { it.isDirectory }) {
      val dir = File(module, "src/main/resources/META-INF/proguard")
      for (rules in (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.extension == "pro" }) {
        byName.getOrPut(rules.name) { ArrayList() } += "${module.name}/${rules.name}"
      }
    }
    assertFalse("no jar-shipped consumer rules found — did the resource path change?", byName.isEmpty())
    for ((name, owners) in byName) {
      assertEquals("`META-INF/proguard/$name` is shipped by more than one module: $owners", 1, owners.size)
    }
  }

  // ── helpers ──────────────────────────────────────────────────────────────────────────────

  private companion object {
    const val AAR_CONSUMER_RULES = "interpreter-runtime/consumer-rules.pro"
    const val CORE_CONSUMER_RULES =
      "interpreter-runtime-core/src/main/resources/META-INF/proguard/hotswan-interpreter-runtime-core.pro"

    /**
     * The repo root. Gradle runs tests with `workingDir` = the project dir, but an IDE runner may use the
     * repo root, so walk up until a directory holds both marker paths. Fails when not found, because a
     * skipped packaging check is indistinguishable from a passing one.
     */
    fun repoRoot(): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        if (File(dir, "settings.gradle.kts").isFile && File(dir, "interpreter-runtime-core").isDirectory) {
          return dir
        }
        dir = dir.parentFile
      }
      fail("repo root not found from user.dir=${System.getProperty("user.dir")}")
      error("unreachable")
    }

    fun repoFile(relative: String): File = File(repoRoot(), relative).also {
      assertTrue("expected release artifact input at $relative", it.isFile)
    }

    /**
     * The `gradle.properties` of the root build and of every module directly under it. Deliberately not
     * recursive: nested directories may hold separate, unpublished builds whose files are none of this
     * contract's business.
     */
    fun publishableGradleProperties(): List<File> {
      val root = repoRoot()
      val files = ArrayList<File>()
      File(root, "gradle.properties").takeIf { it.isFile }?.let { files += it }
      for (module in (root.listFiles() ?: emptyArray()).sortedBy { it.name }) {
        if (module.isDirectory) File(module, "gradle.properties").takeIf { it.isFile }?.let { files += it }
      }
      // Guards the guard: an empty scan would pass every assertion above.
      assertTrue("expected the module gradle.properties files, found ${files.size}", files.size >= 9)
      return files
    }

    /** Non-blank, non-comment lines, i.e. the rules R8 actually reads. */
    fun effectiveRulesOf(file: File): List<String> =
      file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    fun dontwarnRulesOf(file: File): List<String> =
      effectiveRulesOf(file).filter { it.startsWith("-dontwarn ") }.sorted()
  }
}
