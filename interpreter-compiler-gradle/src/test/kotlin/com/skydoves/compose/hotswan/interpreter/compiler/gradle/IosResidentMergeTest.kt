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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The module's sidecars after a resident save. Two layers: the renderers against real writer output (each
 * fixture under `resident-merge/` was written by the compiler plugins and only its paths were rewritten), and the
 * merge rules against small fixtures that pin each branch.
 */
class IosResidentMergeTest {

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private fun fixture(name: String): String =
    IosResidentMergeTest::class.java.classLoader.getResource("resident-merge/$name")?.readText()
      ?: error("missing fixture resident-merge/$name")

  private fun <T> ok(result: IosResidentMerge.Result<T>): T {
    assertTrue("expected a merge: $result", result is IosResidentMerge.Result.Ok)
    return (result as IosResidentMerge.Result.Ok).value
  }

  private fun refusal(result: IosResidentMerge.Result<*>): String {
    assertTrue("expected a refusal: $result", result is IosResidentMerge.Result.Refused)
    return (result as IosResidentMerge.Result.Refused).reason
  }

  // ── the renderers reproduce the writers ────────────────────────────────────────────────────────────────

  @Test fun `a real manifest renders back to its own bytes`() {
    val text = fixture("manifest.json")
    val parsed = ManifestText.parse(text)!!
    assertEquals(7, parsed.composables.size)
    assertEquals(13, parsed.rows.size)
    assertEquals(text, ManifestText.render(parsed.schemaVersion, parsed.stamp!!, parsed.composables, parsed.rows))
  }

  @Test fun `real exclusion censuses render back to their own bytes, counts and histograms recomputed`() {
    val producer = fixture("producer-exclusions.json")
    val p = ExclusionText.parse(producer)!!
    assertEquals(producer, ExclusionText.renderProducer(p.schemaVersion()!!, (p.root["subjects"] as Number).toInt(), (p.root["covered"] as Number).toInt(), p.records))
    val adapter = fixture("adapter-exclusions.json")
    val a = ExclusionText.parse(adapter)!!
    val mode = a.adapterMode()!!
    assertEquals(
      adapter,
      ExclusionText.renderAdapter(mode.schemaVersion, mode.runtimeAvailable, mode.mode, (a.root["candidates"] as Number).toInt(), (a.root["adapted"] as Number).toInt(), a.records),
    )
  }

  @Test fun `a real literal-key manifest renders back to its own bytes`() {
    val text = fixture("ScheduleScreen.kt.keys")
    val k = LiteralKeysText.parse(text)!!
    assertEquals(33, k.keys.size)
    assertEquals(text, LiteralKeysText.render(k.source, k.sourceHash, k.keys))
  }

  @Test fun `subjects and the attributed promotion set render as their writers do`() {
    assertEquals("[\n  \"a\",\n  \"b\"\n]\n", IosResidentMerge.renderSubjects(listOf("b", "a")))
    assertEquals("[]\n", IosResidentMerge.renderSubjects(emptyList()))
    assertEquals(
      "{\n  \"schemaVersion\": 1,\n  \"refused\": false,\n  \"collision\": null,\n  \"count\": 2,\n" +
        "  \"promoted\": [\n    \"Charcoal\",\n    \"Charcoal\"\n  ],\n" +
        "  \"bySource\": {\n    \"/w/A.kt\": [\"Charcoal\"],\n    \"/w/B.kt\": [\"Charcoal\"]\n  }\n}\n",
      PromotionText.render(listOf("Charcoal", "Charcoal"), mapOf("/w/B.kt" to listOf("Charcoal"), "/w/A.kt" to listOf("Charcoal"))),
    )
  }

  @Test fun `an element split survives braces and quotes inside strings`() {
    val text = """{"xs": [{"s": "a } { \" ] b"}, {"s": "[{"}]}"""
    assertEquals(listOf("""{"s": "a } { \" ] b"}""", """{"s": "[{"}"""), JsonArrayText.elements(text, "\"xs\": ["))
  }

  // ── the manifest ───────────────────────────────────────────────────────────────────────────────────────

  private val a = "/m/src/A.kt"
  private val b = "/m/src/B.kt"
  private val c = "/m/src/C.kt"

  private fun row(key: String, source: String, fp: String = "fp-$key") =
    ManifestText.Row(key, source, "{\"key\": \"$key\", \"fp\": \"$fp\", \"covered\": true, \"source\": \"$source\"}")

  private fun comp(key: String, ops: String = "[1]"): ManifestText.Composable {
    val funKey = declKeyToFunKey(key)
    return ManifestText.Composable(funKey, "{\n      \"funKey\": $funKey,\n      \"valueParamCount\": 0,\n      \"ops\": $ops,\n      \"consts\": []\n    }")
  }

  private fun manifest(module: String, sources: List<Pair<String, String>>, comps: List<ManifestText.Composable>, rows: List<ManifestText.Row>): String {
    val stamped = sources.map { ManifestStampSource(it.first, it.second) }
    return ManifestText.render(4, ManifestStamp(manifestStampToken(module, "ok", stamped), module, "ok", stamped), comps.sortedBy { it.funKey }, rows)
  }

  private val snapshot = manifest(
    "<app>",
    listOf(a to "fa", b to "fb", c to "fc"),
    listOf(comp("p.A1()"), comp("p.B1()")),
    listOf(row("p.A1()", a), row("p.a2", a), row("p.B1()", b), row("p.C1()", c)),
  )

  @Test fun `a unit file's rows and composables replace its own, in the module's order, under a fresh stamp`() {
    val unit = manifest(
      "<app\$hsunit>",
      listOf(b to "fb2"),
      listOf(comp("p.B1()", ops = "[9]"), comp("p.B2()")),
      listOf(row("p.B1()", b, fp = "new"), row("p.B2()", b)),
    )
    val merged = ManifestText.parse(ok(IosResidentMerge.manifest(snapshot, unit, setOf(b))))!!
    assertEquals(listOf("p.A1()", "p.a2", "p.B1()", "p.B2()", "p.C1()"), merged.rows.map { it.key })
    assertTrue(merged.rows.single { it.key == "p.B1()" }.text.contains("\"fp\": \"new\""))
    assertEquals(
      listOf("p.A1()", "p.B1()", "p.B2()").map(::declKeyToFunKey).sorted(),
      merged.composables.map { it.funKey },
    )
    assertTrue(merged.composables.single { it.funKey == declKeyToFunKey("p.B1()") }.text.contains("[9]"))
    val stamp = merged.stamp!!
    assertEquals("the module's name, never the unit's", "<app>", stamp.module)
    assertEquals(listOf(a to "fa", b to "fb2", c to "fc"), stamp.sources.map { it.path to it.fp })
    assertEquals(manifestStampToken("<app>", "ok", stamp.sources), stamp.token)
  }

  @Test fun `a key two files declare keeps both rows, and only an ambiguous composable is refused`() {
    // A real app declares `private val Charcoal` in two screens and `MD` in six generated files: one key, several rows.
    val shared = manifest(
      "<app>",
      listOf(a to "fa", b to "fb", c to "fc"),
      listOf(comp("p.B1()")),
      listOf(row("p.Charcoal", a), row("p.Charcoal", c), row("p.B1()", b)),
    )
    val unit = manifest("<u>", listOf(b to "fb2"), listOf(comp("p.B1()")), listOf(row("p.B1()", b, fp = "new")))
    val merged = ManifestText.parse(ok(IosResidentMerge.manifest(shared, unit, setOf(b))))!!
    assertEquals(listOf("p.Charcoal", "p.Charcoal", "p.B1()"), merged.rows.map { it.key })
    val twice = manifest("<app>", listOf(a to "fa", b to "fb"), listOf(comp("p.Twin()")), listOf(row("p.Twin()", a), row("p.Twin()", b)))
    val unitTwin = manifest("<u>", listOf(b to "fb2"), listOf(comp("p.Twin()")), listOf(row("p.Twin()", b, fp = "new")))
    assertTrue(refusal(IosResidentMerge.manifest(twice, unitTwin, setOf(b))).contains("2 files"))
  }

  @Test fun `a unit file with rows where the installed build had none has no known place and is refused`() {
    val bare = manifest("<app>", listOf(a to "fa", b to "fb"), listOf(comp("p.A1()")), listOf(row("p.A1()", a)))
    val unit = manifest("<u>", listOf(b to "fb2"), listOf(comp("p.B1()")), listOf(row("p.B1()", b)))
    assertTrue(refusal(IosResidentMerge.manifest(bare, unit, setOf(b))).contains("B.kt gained its first"))
  }

  @Test fun `a unit row outside the unit, a composable joining no row, and another schema are refused`() {
    val stray = manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.C9()", c)))
    assertTrue(refusal(IosResidentMerge.manifest(snapshot, stray, setOf(b))).contains("C.kt"))
    val orphan = manifest("<app>", listOf(a to "fa", b to "fb"), listOf(comp("p.Nowhere()")), listOf(row("p.A1()", a), row("p.B1()", b)))
    val unit = manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B1()", b)))
    assertTrue(refusal(IosResidentMerge.manifest(orphan, unit, setOf(b))).contains("joins no row"))
    val v5 = unit.replaceFirst("\"schemaVersion\": 4", "\"schemaVersion\": 5")
    assertTrue(refusal(IosResidentMerge.manifest(snapshot, v5, setOf(b))).contains("schema"))
  }

  // ── subjects, censuses, promotion ──────────────────────────────────────────────────────────────────────

  private val unitB = manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B2()", b)))

  @Test fun `subjects of a unit file are replaced by the unit's`() {
    val merged = ok(
      IosResidentMerge.subjects(
        IosResidentMerge.renderSubjects(listOf("p.A1()", "p.B1()")),
        snapshot,
        IosResidentMerge.renderSubjects(listOf("p.B2()")),
        unitB,
        setOf(b),
      ),
    )
    assertEquals(IosResidentMerge.renderSubjects(listOf("p.A1()", "p.B2()")), merged)
  }

  @Test fun `a subject two files declare is refused when only one of them is recompiled`() {
    val shared = manifest("<app>", listOf(a to "fa", b to "fb"), emptyList(), listOf(row("p.Preview()", a), row("p.Preview()", b)))
    val unit = manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.Preview()", b)))
    val subjects = IosResidentMerge.renderSubjects(listOf("p.Preview()"))
    assertTrue(refusal(IosResidentMerge.subjects(subjects, shared, subjects, unit, setOf(b))).contains("only some were recompiled"))
  }

  @Test fun `a getter subject belongs to its property's row, and a disagreement on adaptability is refused`() {
    val getter = manifest("<app>", listOf(a to "fa", b to "fb"), emptyList(), listOf(row("p.A1()", a), row("p.Style", b), row("p.B1()", b)))
    val unit = manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.Style", b), row("p.B1()", b)))
    val base = IosResidentMerge.renderSubjects(listOf("p.<get-Style>()", "p.B1()"))
    assertEquals(base, ok(IosResidentMerge.subjects(base, getter, base, unit, setOf(b))))
    // The unit no longer adapts B1, which the installed build adapted and whose text still declares it.
    val narrowed = IosResidentMerge.renderSubjects(listOf("p.<get-Style>()"))
    assertTrue(refusal(IosResidentMerge.subjects(base, getter, narrowed, unit, setOf(b))).contains("disagree on whether p.B1()"))
  }

  @Test fun `an added name another file declares is refused unless every declaration of it is private`() {
    val unit = manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B1()", b), row("p.C1()", b)))
    val visible = "package p\n\nfun C1() {}\n"
    val hidden = "package p\n\n@Composable\nprivate fun C1() {}\n"
    assertTrue(refusal(IosResidentMerge.manifest(snapshot, unit, setOf(b)) { visible }).contains("C1 is new in B.kt"))
    ok(IosResidentMerge.manifest(snapshot, unit, setOf(b)) { hidden })
    assertTrue(IosResidentMerge.declaredPrivateOnly("private val X = 1\nprivate fun X(a: Int) = a\n", "X"))
    assertFalse(IosResidentMerge.declaredPrivateOnly("private val X = 1\ninternal fun X(a: Int) = a\n", "X"))
    assertFalse("no head found reads as visible", IosResidentMerge.declaredPrivateOnly("val Y = 1\n", "X"))
  }

  private fun adapterCensus(vararg records: Triple<String, String, String>, adapted: Int = 1, candidates: Int = adapted + records.size): String =
    ExclusionText.renderAdapter(
      2,
      true,
      "blanket",
      candidates,
      adapted,
      records.map { (fq, reason, source) ->
        ExclusionText.Record(
          "$fq()",
          fq,
          reason,
          source,
          emptyList(),
          "{\n      \"key\": \"$fq()\",\n      \"fqName\": \"$fq\",\n      \"reason\": \"$reason\",\n      \"detail\": \"d\",\n" +
            "      \"sourceFile\": \"$source\",\n      \"callers\": []\n    }",
        )
      },
    )

  private fun producerCensus(vararg records: Pair<String, String>, covered: Int = 0): String =
    ExclusionText.renderProducer(
      1,
      subjects = covered + records.size,
      covered = covered,
      records = records.map { (fq, source) ->
        ExclusionText.Record(
          "$fq()",
          fq,
          "UNSUPPORTED_CALL",
          source,
          listOf("UNSUPPORTED_CALL"),
          "{\n      \"key\": \"$fq()\",\n      \"fqName\": \"$fq\",\n      \"reason\": \"UNSUPPORTED_CALL\",\n      \"detail\": \"d\",\n" +
            "      \"sourceFile\": \"$source\",\n      \"blockers\": [{\"reason\": \"UNSUPPORTED_CALL\"}]\n    }",
        )
      },
    )

  @Test fun `adapter exclusions carry the other files' records and take the counts apart and back`() {
    // The installed build: 3 adapted (2 of them in B) and 2 declined (one per file).
    val base = adapterCensus(Triple("p.X", "NON_UNIT_RETURN", a), Triple("p.Y", "NON_UNIT_RETURN", b), adapted = 3)
    // The unit, B alone: 1 adapted, 1 declined.
    val unit = adapterCensus(Triple("p.Z", "ARITY_UNSUPPORTED", b), adapted = 1)
    val basePart = IosResidentMerge.BasePart(adapted = 2, covered = 0)
    val merged = ExclusionText.parse(ok(IosResidentMerge.adapterExclusions(base, unit, setOf(b), basePart))!!)!!
    assertEquals(listOf("p.X", "p.Z"), merged.records.map { it.fqName })
    assertEquals("3 - 2 + 1", 2, (merged.root["adapted"] as Number).toInt())
    assertEquals("5 - (2 + 1) + 2", 4, (merged.root["candidates"] as Number).toInt())
    assertNull(
      "nothing to census: the writer writes nothing",
      ok(IosResidentMerge.adapterExclusions(null, null, setOf(b), IosResidentMerge.BasePart(0, 0))),
    )
  }

  @Test fun `records that tie are ordered by the module's file order, as the writer's stable sort leaves them`() {
    // One fqName, key and reason declared in A and in B (two private copies), B first in the module's order, as the
    // installed build wrote them. B is recompiled, so its record joins after A's; the order must still be B's first.
    val base = adapterCensus(Triple("p.Dup", "NON_UNIT_RETURN", b), Triple("p.Dup", "NON_UNIT_RETURN", a))
    val unit = adapterCensus(Triple("p.Dup", "NON_UNIT_RETURN", b))
    val order = mapOf(b to 0, a to 1)
    val merged = ExclusionText.parse(
      ok(IosResidentMerge.adapterExclusions(base, unit, setOf(b), IosResidentMerge.BasePart(1, 0)) { order[it] ?: 9 })!!,
    )!!
    assertEquals(listOf(b, a), merged.records.map { it.sourceFile })
  }

  @Test fun `an adapter census from another mode than the installed build's is refused`() {
    val blanket = adapterCensus(Triple("p.X", "NON_UNIT_RETURN", a))
    val marker = adapterCensus(Triple("p.Z", "NON_UNIT_RETURN", b)).replace("\"mode\": \"blanket\"", "\"mode\": \"marker\"")
    assertTrue(refusal(IosResidentMerge.adapterExclusions(blanket, marker, setOf(b), IosResidentMerge.BasePart(0, 0))).contains("another mode"))
  }

  @Test fun `records that tie in a file with no place in the module's order are refused`() {
    val base = adapterCensus(Triple("p.Dup", "NON_UNIT_RETURN", c), Triple("p.Dup", "NON_UNIT_RETURN", a))
    val unit = adapterCensus(Triple("p.Dup", "NON_UNIT_RETURN", b))
    val withoutC = mapOf(a to 0, b to 1)
    val reason = refusal(IosResidentMerge.adapterExclusions(base, unit, setOf(b), IosResidentMerge.BasePart(1, 0)) { withoutC[it] ?: Int.MAX_VALUE })
    assertTrue(reason, reason.contains("not all of them have a place"))
    val producerBase = producerCensus("p.Dup" to c, "p.Dup" to a)
    val producerUnit = producerCensus("p.Dup" to b)
    val producerReason = refusal(
      IosResidentMerge.producerExclusions(producerBase, producerUnit, setOf(b), IosResidentMerge.BasePart(0, 0)) { withoutC[it] ?: Int.MAX_VALUE },
    )
    assertTrue(producerReason, producerReason.contains("not all of them have a place"))
  }

  @Test fun `a census whose total is not its first count plus its records cannot be split by file`() {
    // Two identical records (two `object : P { @Composable fun Item() }` in one file) are counted twice and written once.
    val merged = adapterCensus(Triple("p.X", "NON_UNIT_RETURN", a), adapted = 3, candidates = 5)
    val none = IosResidentMerge.BasePart(0, 0)
    assertTrue(refusal(IosResidentMerge.adapterExclusions(merged, null, setOf(b), none)).contains("cannot be split by file"))
    assertTrue(refusal(IosResidentMerge.adapterExclusions(null, merged, setOf(a), none)).contains("cannot be split by file"))
    val producer = ExclusionText.renderProducer(1, subjects = 3, covered = 1, records = emptyList())
    val clean = ExclusionText.renderProducer(1, subjects = 0, covered = 0, records = emptyList())
    assertTrue(refusal(IosResidentMerge.producerExclusions(producer, clean, setOf(b), none)).contains("cannot be split by file"))
    assertTrue(refusal(IosResidentMerge.producerExclusions(clean, producer, setOf(b), none)).contains("cannot be split by file"))
  }

  @Test fun `a record with no file, or a unit record outside the unit, is refused`() {
    val none = IosResidentMerge.BasePart(0, 0)
    val noFile = ExclusionText.renderAdapter(
      2,
      true,
      "blanket",
      2,
      1,
      listOf(
        ExclusionText.Record(
          "p.N()",
          "p.N",
          "NON_UNIT_RETURN",
          null,
          emptyList(),
          "{\n      \"key\": \"p.N()\",\n      \"fqName\": \"p.N\",\n      \"reason\": \"NON_UNIT_RETURN\",\n      \"detail\": \"d\",\n" +
            "      \"sourceFile\": null,\n      \"callers\": []\n    }",
        ),
      ),
    )
    assertTrue(refusal(IosResidentMerge.adapterExclusions(noFile, null, setOf(b), none)).contains("p.N with no file"))
    val stray = adapterCensus(Triple("p.Z", "ARITY_UNSUPPORTED", c))
    assertTrue(refusal(IosResidentMerge.adapterExclusions(null, stray, setOf(b), none)).contains("C.kt, which the unit did not compile"))
    val producerStray = producerCensus("p.Z" to c)
    assertTrue(
      refusal(IosResidentMerge.producerExclusions(producerCensus(), producerStray, setOf(b), none)).contains("C.kt, which the unit did not compile"),
    )
  }

  @Test fun `the recompiled files' share counts their adapted and covered functions, and an adapted shared key is refused`() {
    val uncovered = ManifestText.Row("p.b3", b, "{\"key\": \"p.b3\", \"fp\": \"x\", \"covered\": false, \"source\": \"$b\"}")
    val m = manifest(
      "<app>",
      listOf(a to "fa", b to "fb", c to "fc"),
      emptyList(),
      listOf(row("p.A1()", a), row("p.Twin()", a), row("p.Style", b), row("p.B1()", b), row("p.B2()", b), uncovered, row("p.Twin()", c)),
    )
    val subjects = IosResidentMerge.renderSubjects(listOf("p.A1()", "p.<get-Style>()", "p.B1()", "p.Twin()"))
    assertEquals(
      "B: Style (by its getter) and B1 adapted; three of its four rows covered",
      IosResidentMerge.BasePart(adapted = 2, covered = 3),
      ok(IosResidentMerge.basePart(m, subjects, setOf(b))),
    )
    assertTrue(refusal(IosResidentMerge.basePart(m, subjects, setOf(c))).contains("p.Twin() is adapted and declared in 2 files"))
  }

  @Test fun `an early-return exclusion on either side is refused, since its callers are the gate's`() {
    val early = adapterCensus(Triple("p.E", EARLY_RETURN_GROUP_EXIT_REASON, c))
    val none = IosResidentMerge.BasePart(0, 0)
    assertTrue(refusal(IosResidentMerge.adapterExclusions(early, null, setOf(b), none)).contains(EARLY_RETURN_GROUP_EXIT_REASON))
    assertTrue(refusal(IosResidentMerge.adapterExclusions(null, early, setOf(c), none)).contains(EARLY_RETURN_GROUP_EXIT_REASON))
  }

  @Test fun `producer exclusions take the counts apart and back`() {
    val real = fixture("producer-exclusions.json")
    val parsed = ExclusionText.parse(real)!!
    val source = parsed.records.first().sourceFile!!
    val inSource = parsed.records.count { it.sourceFile == source }
    // The unit: the same file, now with 2 covered composables and no uncovered one.
    val unit = ExclusionText.renderProducer(1, subjects = 2, covered = 2, records = emptyList())
    val merged = ExclusionText.parse(ok(IosResidentMerge.producerExclusions(real, unit, setOf(source), IosResidentMerge.BasePart(0, covered = 0))))!!
    val subjects = (parsed.root["subjects"] as Number).toInt()
    val covered = (parsed.root["covered"] as Number).toInt()
    assertEquals(parsed.records.size - inSource, merged.records.size)
    assertEquals(covered + 2, (merged.root["covered"] as Number).toInt())
    assertEquals(subjects - inSource + 2, (merged.root["subjects"] as Number).toInt())
  }

  @Test fun `promotions are replaced per file, and a set without attribution is refused`() {
    val base = PromotionText.render(listOf("x", "y"), mapOf(a to listOf("x"), b to listOf("y")))
    val unit = PromotionText.render(listOf("z"), mapOf(b to listOf("z")))
    assertEquals(PromotionText.render(listOf("x", "z"), mapOf(a to listOf("x"), b to listOf("z"))), ok(IosResidentMerge.promotion(base, unit, setOf(b))))
    // The edit took B's last promoted reference away: B's entry goes with it. This is the loss the gate's
    // `promotionLostSince` reads, so a stale entry here would hide exactly the edit that refusal exists for.
    val none = PromotionText.render(emptyList(), emptyMap())
    assertEquals(PromotionText.render(listOf("x"), mapOf(a to listOf("x"))), ok(IosResidentMerge.promotion(base, none, setOf(b))))
    val legacy = AdapterSubjectsManifestWriterShape.withoutAttribution
    assertTrue(refusal(IosResidentMerge.promotion(legacy, unit, setOf(b))).contains("predates per-file attribution"))
    val stray = PromotionText.render(listOf("z"), mapOf(c to listOf("z")))
    assertTrue(refusal(IosResidentMerge.promotion(base, stray, setOf(b))).contains("C.kt"))
  }

  /** The promotion sidecar in its older shape, without `bySource`. */
  private object AdapterSubjectsManifestWriterShape {
    const val withoutAttribution =
      "{\n  \"schemaVersion\": 1,\n  \"refused\": false,\n  \"collision\": null,\n  \"count\": 1,\n  \"promoted\": [\n    \"x\"\n  ]\n}\n"
  }

  // ── literal keys ───────────────────────────────────────────────────────────────────────────────────────

  private fun keys(source: String, text: String, vararg keys: String) =
    LiteralKeysText.render(source, LiteralKeysText.sourceHash(text), keys.toList())

  // ── the literal frozen table ───────────────────────────────────────────────────────────────────────────

  private fun frozen(vararg entries: LiteralFrozenText.Entry): String = LiteralFrozenText.render(entries.toList())

  @Test fun `the frozen table keeps each installed reader outside the unit and adds the unit's own`() {
    val base = frozen(
      LiteralFrozenText.Entry("p.Kept", "/m/Theme.kt", setOf("/m/Other.kt", "/m/Unit.kt")),
      LiteralFrozenText.Entry("p.Dropped", "/m/Unit.kt", setOf("/m/Unit.kt")),
    )
    val unit = frozen(
      LiteralFrozenText.Entry("p.Kept", "", setOf("/m/Unit.kt")),
      LiteralFrozenText.Entry("p.Local", "/m/Unit.kt", setOf("/m/Unit.kt")),
    )
    val merged = LiteralFrozenText.parse(ok(IosResidentMerge.literalFrozen(base, unit, setOf("/m/Unit.kt"))))!!
    assertEquals(
      "an installed reader inside the unit is the unit's to see: its edit removed Dropped's",
      listOf(
        LiteralFrozenText.Entry("p.Kept", "/m/Theme.kt", setOf("/m/Other.kt", "/m/Unit.kt")),
        LiteralFrozenText.Entry("p.Local", "/m/Unit.kt", setOf("/m/Unit.kt")),
      ),
      merged,
    )
  }

  @Test fun `a private namesake in another file is a different entry`() {
    // Speaker.kt's private Charcoal is frozen; the unit's own private namesake is not.
    val base = frozen(LiteralFrozenText.Entry("p.Charcoal", "/m/Speaker.kt", setOf("/m/Speaker.kt")))
    val unit = frozen(LiteralFrozenText.Entry("p.Charcoal", "/m/Info.kt", setOf("/m/Info.kt")))
    val merged = LiteralFrozenText.parse(ok(IosResidentMerge.literalFrozen(base, unit, setOf("/m/Info.kt"))))!!
    assertEquals(
      listOf(
        LiteralFrozenText.Entry("p.Charcoal", "/m/Info.kt", setOf("/m/Info.kt")),
        LiteralFrozenText.Entry("p.Charcoal", "/m/Speaker.kt", setOf("/m/Speaker.kt")),
      ),
      merged,
    )
  }

  @Test fun `a val the unit newly freezes and does not declare is refused by name`() {
    val base = frozen(LiteralFrozenText.Entry("p.Kept", "/m/Theme.kt", setOf("/m/Other.kt")))
    val unit = frozen(LiteralFrozenText.Entry("p.Accent", "", setOf("/m/Unit.kt")))
    val reason = refusal(IosResidentMerge.literalFrozen(base, unit, setOf("/m/Unit.kt")))
    assertTrue(reason, reason.startsWith("Accent is newly read by a field initializer in Unit.kt"))
    assertTrue(reason, reason.contains("the file declaring it"))
    // …and one the installed build already froze is not new.
    ok(IosResidentMerge.literalFrozen(frozen(LiteralFrozenText.Entry("p.Accent", "/m/Theme.kt", setOf("/m/Other.kt"))), unit, setOf("/m/Unit.kt")))
    assertTrue(refusal(IosResidentMerge.literalFrozen("garbage", unit, setOf("/m/Unit.kt"))).contains("could not be read"))
  }

  @Test fun `the frozen table's words are the compiler plugin's own`() {
    val table = repoFile("interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/LiteralFrozenTable.kt").readText()
    assertTrue(table.contains("const val HEADER: String = \"${LiteralFrozenText.HEADER}\""))
    assertTrue(table.contains("const val UNKNOWN_FILE: String = \"-\""))
    assertTrue(table.contains("const val FILE_NAME: String = \"${IosDynamicCacheDriver.LITERAL_FROZEN_NAME}\""))
    val cli = repoFile("interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/InterpreterCommandLineProcessor.kt").readText()
    assertTrue(cli.contains("OPTION_LITERAL_FROZEN_FROM: String = \"${IosResidentCompile.LITERAL_FROZEN_OPTION}\""))
    // The compiler's own round-trip test renders the same two entries to these bytes.
    val entries = listOf(
      LiteralFrozenText.Entry("p.B", "", setOf("/x/Two.kt", "/x/One.kt")),
      LiteralFrozenText.Entry("p.A", "/x/A.kt", setOf("/x/One.kt")),
    )
    assertTrue(LiteralFrozenText.render(entries).endsWith("count: 2\np.A\t/x/A.kt\t/x/One.kt\np.B\t-\t/x/One.kt\t/x/Two.kt\n"))
    // Ties by name order by file, as the compiler's render does.
    val tie = listOf(LiteralFrozenText.Entry("p.A", "/x/Z.kt", setOf("/x/Z.kt")), LiteralFrozenText.Entry("p.A", "/x/A.kt", setOf("/x/One.kt")))
    assertTrue(LiteralFrozenText.render(tie).endsWith("count: 2\np.A\t/x/A.kt\t/x/One.kt\np.A\t/x/Z.kt\t/x/Z.kt\n"))
    val compilerRender = repoFile("interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/LiteralFrozenTable.kt").readText()
    assertTrue(compilerRender.contains("sortedWith(compareBy({ it.fqName }, { it.declaringFile }))"))
  }

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }

  @Test fun `literal keys follow the compiler rule, a union at the same text and a replacement at another`() {
    val disk = mapOf(a to "A-now", b to "B-now", c to "C-now")
    val live = mapOf(
      "A.kt-1.keys" to keys(a, "A-now", "A:live"),
      "B.kt-1.keys" to keys(b, "B-old", "B:old"),
      "C.kt-1.keys" to keys(c, "C-old", "C:stale"),
    )
    val snapshot = mapOf(
      "A.kt-1.keys" to keys(a, "A-now", "A:snap"),
      "C.kt-1.keys" to keys(c, "C-older", "C:older"),
    )
    val unit = mapOf("B.kt-1.keys" to keys(b, "B-now", "B:new"))
    val out = ok(IosResidentMerge.literalKeys(live, snapshot, unit, setOf(b)) { disk[it] })
    assertEquals("A: the installed build's keys, unioned with the module's at the same text", keys(a, "A-now", "A:live", "A:snap"), out["A.kt-1.keys"])
    assertEquals("B: the unit's, the module's copy being another text", keys(b, "B-now", "B:new"), out["B.kt-1.keys"])
    assertFalse("C: the snapshot's copy is not this text, so the file is left as it is", "C.kt-1.keys" in out)
  }

  @Test fun `a visited file whose snapshot keys describe another text is recompiled, a leftover is not`() {
    // A and B have composables (a manifest composable, a subject); C has none, only an old keys file.
    val disk = mapOf(a to "A-now", b to "B-now", c to "C-now")
    val snap = dir(
      "snapshot-keys",
      mapOf(
        "op-stream-manifest.json" to manifest(
          "<app>",
          listOf(a to "fa", b to "fb", c to "fc"),
          listOf(comp("p.A1()")),
          listOf(row("p.A1()", a), row("p.B1()", b), row("p.c", c)),
        ),
        "op-stream-adapter-subjects.json" to IosResidentMerge.renderSubjects(listOf("p.B1()")),
        "literal-keys/A.kt-1.keys" to keys(a, "A-now", "A:1"),
        "literal-keys/B.kt-1.keys" to keys(b, "B-restored-from-cache", "B:1"),
        "literal-keys/C.kt-1.keys" to keys(c, "C-long-ago", "C:1"),
      ),
    )
    assertEquals(listOf(b), IosResidentMerge.literalKeysToRefresh(snap, emptySet()) { disk[it] })
    assertEquals("a file the unit compiles anyway is not listed twice", emptyList<String>(), IosResidentMerge.literalKeysToRefresh(snap, setOf(b)) { disk[it] })
  }

  // ── into the module ────────────────────────────────────────────────────────────────────────────────────

  private fun dir(name: String, files: Map<String, String>): File {
    val d = tmp.newFolder(name)
    files.forEach { (n, t) -> File(d, n).apply { parentFile.mkdirs() }.writeText(t) }
    return d
  }

  private fun checksums(d: File): Map<String, String> =
    d.walkTopDown().filter { it.isFile }.associate { it.relativeTo(d).path to EmittedClassFingerprint.hash(it.readBytes()) }

  @Test fun `a move that fails puts back every file already moved and leaves no staged file`() {
    val keyName = "B.kt-1.keys"
    val live = dir(
      "live-rollback",
      mapOf("op-stream-manifest.json" to "live manifest", "literal-keys/$keyName" to keys(b, "B-old", "B:old")),
    )
    // The literal-key file is written after the manifest; a non-empty directory at its path makes that move fail.
    File(live, "literal-keys/$keyName").delete()
    File(live, "literal-keys/$keyName/blocker").apply { parentFile.mkdirs() }.writeText("x")
    val snap = dir("snapshot-rollback", mapOf("op-stream-manifest.json" to snapshot))
    val unit = dir(
      "unit-rollback",
      mapOf(
        "op-stream-manifest.json" to manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B1()", b, fp = "new"))),
        "literal-keys/$keyName" to keys(b, "B-now", "B:new"),
      ),
    )
    val before = checksums(live)
    assertTrue(refusal(IosResidentMerge.mergeInto(live, snap, unit, setOf(b)) { null }).contains("the module's are as they were"))
    assertEquals(before, checksums(live))
    assertTrue("no staged or backup file remains", live.walkTopDown().none { it.name.endsWith(".resident") || it.name.endsWith(".resident-bak") })
  }

  @Test fun `an adapter census kept without its subjects, or a file that cannot be read, is refused`() {
    val unit = dir("unit-io", mapOf("op-stream-manifest.json" to manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B1()", b, fp = "new")))))
    val live = dir("live-io", mapOf("op-stream-manifest.json" to "live manifest"))
    val before = checksums(live)
    val noSubjects = dir("snapshot-no-subjects", mapOf("op-stream-manifest.json" to snapshot, "op-stream-adapter-exclusions.json" to adapterCensus()))
    assertTrue(refusal(IosResidentMerge.mergeInto(live, noSubjects, unit, setOf(b)) { null }).contains("no adapter subjects"))
    val unreadable = dir(
      "snapshot-unreadable",
      mapOf("op-stream-manifest.json" to snapshot, "op-stream-adapter-subjects.json" to IosResidentMerge.renderSubjects(listOf("p.A1()"))),
    )
    val subjects = File(unreadable, "op-stream-adapter-subjects.json")
    assertTrue("the test needs a file it cannot read", subjects.setReadable(false))
    try {
      assertTrue(refusal(IosResidentMerge.mergeInto(live, unreadable, unit, setOf(b)) { null }).contains("could not be read"))
    } finally {
      subjects.setReadable(true)
    }
    assertEquals(before, checksums(live))
  }

  @Test fun `a move that fails after its backup was copied leaves no backup behind`() {
    // An immutable target: its backup copies (a read), its move fails. That backup restores nothing.
    org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Mac"))
    val live = dir("live-immutable", mapOf("op-stream-manifest.json" to "live manifest"))
    val snap = dir("snapshot-immutable", mapOf("op-stream-manifest.json" to snapshot))
    val unit = dir("unit-immutable", mapOf("op-stream-manifest.json" to manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B1()", b, fp = "new")))))
    val target = File(live, "op-stream-manifest.json")
    fun chflags(flag: String) = assertEquals(0, ProcessBuilder("chflags", flag, target.path).inheritIO().start().waitFor())
    chflags("uchg")
    try {
      assertTrue(refusal(IosResidentMerge.mergeInto(live, snap, unit, setOf(b)) { null }).contains("could not be written"))
    } finally {
      chflags("nouchg")
    }
    assertEquals("live manifest", target.readText())
    assertTrue("no staged or backup file remains", live.walkTopDown().none { it.name.endsWith(".resident") || it.name.endsWith(".resident-bak") })
  }

  // ── a whole revert ─────────────────────────────────────────────────────────────────────────────────────

  @Test fun `a revert puts every kept sidecar back as kept, and leaves the ones the snapshot does not keep`() {
    val disk = mapOf(a to "A-now", b to "B-now", c to "C-now")
    val kept = mapOf(
      "op-stream-manifest.json" to snapshot,
      "op-stream-adapter-subjects.json" to IosResidentMerge.renderSubjects(listOf("p.A1()", "p.B1()")),
      "op-stream-adapter-exclusions.json" to adapterCensus(),
      "op-stream-producer-exclusions.json" to producerCensus(),
      "op-stream-promotion-set.json" to "{\"promotion\": \"installed\"}\n",
      IosDynamicCacheDriver.LITERAL_FROZEN_NAME to frozen(),
      "literal-keys/A.kt-1.keys" to keys(a, "A-now", "A:snap"),
      "literal-keys/B.kt-1.keys" to keys(b, "B-now", "B:snap"),
    )
    val snap = dir("snapshot-revert", kept)
    val live = dir(
      "live-revert",
      mapOf(
        "op-stream-manifest.json" to "the merged manifest of the edit",
        "op-stream-adapter-subjects.json" to "the merged subjects",
        "exit-registrars.json" to "[\"live\"]\n",
        "literal-keys/A.kt-1.keys" to keys(a, "A-edited", "A:edit"),
        "literal-keys/B.kt-1.keys" to keys(b, "B-now", "B:live"),
        "literal-keys/C.kt-1.keys" to keys(c, "C-now", "C:live"),
      ),
    )
    assertEquals(kept.size, ok(IosResidentMerge.restoreInto(live, snap) { disk[it] }))
    for ((name, text) in kept.filterKeys { !it.startsWith("literal-keys/") }) {
      assertEquals("$name is the installed build's, byte for byte", text, File(live, name).readText())
    }
    assertEquals("A: the edit's keys are another text, so the installed build's", keys(a, "A-now", "A:snap"), File(live, "literal-keys/A.kt-1.keys").readText())
    assertEquals("B: unioned with the module's copy of the same text", keys(b, "B-now", "B:live", "B:snap"), File(live, "literal-keys/B.kt-1.keys").readText())
    assertEquals("C: no copy in the snapshot, so as it was", keys(c, "C-now", "C:live"), File(live, "literal-keys/C.kt-1.keys").readText())
    assertEquals("[\"live\"]\n", File(live, "exit-registrars.json").readText())
    assertTrue("no staged or backup file remains", live.walkTopDown().none { it.name.endsWith(".resident") || it.name.endsWith(".resident-bak") })
  }

  @Test fun `a revert that would leave a visited file with keys of another text is refused and writes nothing`() {
    // B has a composable; the snapshot's keys for it came from a cached compile of another text.
    val disk = mapOf(a to "A-now", b to "B-now", c to "C-now")
    val snap = dir(
      "snapshot-stale-keys",
      mapOf(
        "op-stream-manifest.json" to snapshot,
        "literal-keys/A.kt-1.keys" to keys(a, "A-now", "A:1"),
        "literal-keys/B.kt-1.keys" to keys(b, "B-restored-from-cache", "B:1"),
      ),
    )
    val live = dir(
      "live-stale-keys",
      mapOf("op-stream-manifest.json" to "the merged manifest", "literal-keys/B.kt-1.keys" to keys(b, "B-edited", "B:edit")),
    )
    val before = checksums(live)
    assertTrue(refusal(IosResidentMerge.restoreInto(live, snap) { disk[it] }).contains("literal keys of B.kt describe another text"))
    assertEquals(before, checksums(live))
    // A unit that compiled B at this text left keys of it: nothing is stale, and they stay.
    File(live, "literal-keys/B.kt-1.keys").writeText(keys(b, "B-now", "B:unit"))
    ok(IosResidentMerge.restoreInto(live, snap) { disk[it] })
    assertEquals(keys(b, "B-now", "B:unit"), File(live, "literal-keys/B.kt-1.keys").readText())
    assertEquals(snapshot, File(live, "op-stream-manifest.json").readText())
  }

  @Test fun `a revert against a snapshot with no manifest is refused`() {
    val live = dir("live-no-manifest", mapOf("op-stream-manifest.json" to "live manifest"))
    val snap = dir("snapshot-no-manifest", mapOf("op-stream-adapter-subjects.json" to "[]\n"))
    assertTrue(refusal(IosResidentMerge.restoreInto(live, snap) { null }).contains("kept no manifest"))
    assertEquals("live manifest", File(live, "op-stream-manifest.json").readText())
  }

  @Test fun `a refusal writes nothing, a merge writes every file and leaves the exit registrars alone`() {
    val live = dir("live", mapOf("op-stream-manifest.json" to "live manifest", "exit-registrars.json" to "[\"live\"]\n"))
    val snap = dir("snapshot", mapOf("op-stream-manifest.json" to snapshot))
    val before = checksums(live)
    val bad = dir("unit-bad", mapOf("op-stream-manifest.json" to "{not json"))
    refusal(IosResidentMerge.mergeInto(live, snap, bad, setOf(b)) { null })
    assertEquals("a refused merge leaves every file as it was", before, checksums(live))

    val unit = dir("unit", mapOf("op-stream-manifest.json" to manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B1()", b, fp = "new")))))
    assertEquals(1, ok(IosResidentMerge.mergeInto(live, snap, unit, setOf(b)) { null }))
    assertTrue(File(live, "op-stream-manifest.json").readText().contains("\"fp\": \"new\""))
    assertEquals("[\"live\"]\n", File(live, "exit-registrars.json").readText())
    assertEquals("no staging or backup is left behind", setOf("op-stream-manifest.json", "exit-registrars.json"), live.list()!!.toSet())
  }

  // ── the module compile's own scope of the literal keys ───────────────────────────────────────────────────

  private val scope = "compileKotlinIosSimulatorArm64"

  @Test fun `a merge reads the live keys from the compile's scope and writes both copies`() {
    // The shared copy is another compile's text; a cache hit of the module compile restored only its scope.
    val disk = mapOf(a to "A-now", b to "B-now")
    val live = dir(
      "live-scope",
      mapOf(
        "op-stream-manifest.json" to "live manifest",
        "literal-keys/A.kt-1.keys" to keys(a, "A-other-compile", "A:other"),
        "literal-keys/$scope/A.kt-1.keys" to keys(a, "A-now", "A:scope"),
      ),
    )
    val snap = dir(
      "snapshot-scope",
      mapOf(
        "op-stream-manifest.json" to snapshot,
        IosDynamicCacheDriver.LITERAL_FROZEN_NAME to frozen(),
        "literal-keys/A.kt-1.keys" to keys(a, "A-now", "A:snap"),
      ),
    )
    val unit = dir(
      "unit-scope",
      mapOf(
        "op-stream-manifest.json" to manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B1()", b, fp = "new"))),
        IosDynamicCacheDriver.LITERAL_FROZEN_NAME to frozen(),
        "literal-keys/B.kt-1.keys" to keys(b, "B-now", "B:unit"),
      ),
    )
    ok(IosResidentMerge.mergeInto(live, snap, unit, setOf(b), scope) { disk[it] })
    for (copy in listOf("literal-keys", "literal-keys/$scope")) {
      assertEquals("$copy A: the scope's keys at this text, with the installed build's", keys(a, "A-now", "A:scope", "A:snap"), File(live, "$copy/A.kt-1.keys").readText())
      assertEquals("$copy B: the unit's", keys(b, "B-now", "B:unit"), File(live, "$copy/B.kt-1.keys").readText())
    }
    assertEquals(
      File(live, IosDynamicCacheDriver.LITERAL_FROZEN_NAME).readText(),
      File(live, "literal-keys/$scope/${IosDynamicCacheDriver.LITERAL_FROZEN_NAME}").readText(),
    )
  }

  @Test fun `with no scope, or one the compile never wrote, the merge reads and writes the shared copy only`() {
    val disk = mapOf(a to "A-now", b to "B-now")
    fun merged(name: String, scope: String?): File {
      val live = dir(name, mapOf("op-stream-manifest.json" to "live manifest", "literal-keys/A.kt-1.keys" to keys(a, "A-now", "A:live")))
      val snap = dir("$name-snap", mapOf("op-stream-manifest.json" to snapshot))
      val unit = dir(
        "$name-unit",
        mapOf(
          "op-stream-manifest.json" to manifest("<u>", listOf(b to "fb2"), emptyList(), listOf(row("p.B1()", b, fp = "new"))),
          "literal-keys/B.kt-1.keys" to keys(b, "B-now", "B:unit"),
        ),
      )
      ok(IosResidentMerge.mergeInto(live, snap, unit, setOf(b), scope) { disk[it] })
      return live
    }
    val unscoped = merged("live-unscoped", null)
    assertEquals(keys(b, "B-now", "B:unit"), File(unscoped, "literal-keys/B.kt-1.keys").readText())
    assertFalse(File(unscoped, "literal-keys/$scope").exists())
    // A scope the compile did not write is neither read nor started: one holding the saved file's keys alone would be
    // preferred to the shared copy's whole set.
    val unwritten = merged("live-unwritten", scope)
    assertEquals(keys(a, "A-now", "A:live"), File(unwritten, "literal-keys/A.kt-1.keys").readText())
    assertEquals(keys(b, "B-now", "B:unit"), File(unwritten, "literal-keys/B.kt-1.keys").readText())
    assertFalse(File(unwritten, "literal-keys/$scope").exists())
  }

  @Test fun `a revert reads the scope and puts both copies back`() {
    val disk = mapOf(a to "A-now", b to "B-now")
    val snap = dir(
      "snapshot-revert-scope",
      mapOf(
        "op-stream-manifest.json" to snapshot,
        "literal-keys/A.kt-1.keys" to keys(a, "A-now", "A:snap"),
        "literal-keys/B.kt-1.keys" to keys(b, "B-now", "B:snap"),
      ),
    )
    val live = dir(
      "live-revert-scope",
      mapOf(
        "op-stream-manifest.json" to "the merged manifest of the edit",
        // The shared copy is another compile's text for B; the scope holds the edit's keys.
        "literal-keys/B.kt-1.keys" to keys(b, "B-other-compile", "B:other"),
        "literal-keys/$scope/A.kt-1.keys" to keys(a, "A-edited", "A:edit"),
        "literal-keys/$scope/B.kt-1.keys" to keys(b, "B-now", "B:scope"),
      ),
    )
    ok(IosResidentMerge.restoreInto(live, snap, scope) { disk[it] })
    for (copy in listOf("literal-keys", "literal-keys/$scope")) {
      assertEquals("$copy A: the installed build's", keys(a, "A-now", "A:snap"), File(live, "$copy/A.kt-1.keys").readText())
      assertEquals("$copy B: the scope's, unioned at the same text", keys(b, "B-now", "B:scope", "B:snap"), File(live, "$copy/B.kt-1.keys").readText())
    }
  }
}
