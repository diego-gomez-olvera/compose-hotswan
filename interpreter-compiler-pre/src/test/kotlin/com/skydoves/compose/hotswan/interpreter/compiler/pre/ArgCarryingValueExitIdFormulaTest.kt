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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The id the general arg-carrying op-14 value EXIT uses, and why no other formula may be used.
 *
 * `OpStreamProducer.composableArgValueCallOps` converts a `@Composable` value call that supplies arguments or
 * has an extension receiver, and the third test pins each call shape's stream carrying its own id. The first
 * two tests pin the choice of id formula, so that nobody replaces it with the obvious-looking one; the
 * registrar's twin (`ComposableArgValueExitRegistrationTest`) registers the same hand-written ids and runs the
 * invokers.
 *
 * The obvious-looking one is `"<fq>(<supplied param type fqNames>)"`, the shape the curated arg-carrying
 * families use (`stringResource(<StringResource>)`, `animateColorAsState(<Color>)`,
 * `collectAsStateWithLifecycle(<Flow>,<initial>)`). Those are safe only because each is pinned to one curated
 * declaration with a fixed trailing-param list; as a general formula it collides two ways:
 *
 *  - Overload collapse. `vf(p: Int, q: String): Int` and `vf(a: Int, n: Int = 0, s: String = ""): String`
 *    coexist legally (two distinct JVM methods). `vf(1,"x")` binds the first and `vf(a = 1, s = "x")` binds
 *    the second, proved here by `BindingProof`, whose declared local types make the compiler the oracle.
 *    Both call sites supply `[kotlin.Int, kotlin.String]`.
 *  - Slot collapse, which needs no overloading at all. One declaration `pair(a: Int = 1, b: Int = 2)`:
 *    `pair(a = 9)` and `pair(b = 9)` supply the same single `kotlin.Int` and mean different things (92 vs 19
 *    when run). A supplied-type id cannot say which parameter was filled, so the invoker would put the value
 *    in the wrong slot, a silent wrong value. Same-typed defaulted pairs are common in Compose
 *    (`padding(horizontal, vertical)`).
 *
 * The formula that survives both already exists: the op-13 declared signature
 * ([OmittedSlotIdMirror.contract], mirrored by `OpStreamProducer.registeredContractString` and
 * `ComposableThunkInjector.registeredContractIdString`) plus the omitted-slot suffix
 * ([OmittedSlotIdMirror.omittedSlotId]). The declared signature discriminates overloads because
 * Kotlin's own conflicting-overload rule forces two declarations of one name to differ in it; the suffix
 * discriminates call shapes of one declaration.
 */
class ArgCarryingValueExitIdFormulaTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Label(text: String) { }

    // ── HAZARD A — two DISTINCT declarations of one name, both legal Kotlin. ──────────────
    @Composable fun vf(p: Int, q: String): Int = p + q.length
    @Composable fun vf(a: Int, n: Int = 0, s: String = ""): String = s + n

    // The compiler is the oracle: these declared types cannot both typecheck unless the two calls
    // bind to DIFFERENT declarations. Compile success IS the binding proof.
    @Composable fun BindingProof() {
      val fromFirst: Int = vf(1, "x")
      val fromSecond: String = vf(a = 1, s = "x")
      Label(fromFirst.toString() + fromSecond)
    }

    @Composable fun OverloadHostA() { Label(vf(1, "x").toString()) }
    @Composable fun OverloadHostB() { Label(vf(a = 1, s = "x")) }

    // ── HAZARD B — ONE declaration, two same-typed defaulted params. ──────────────────────
    @Composable fun pair(a: Int = 1, b: Int = 2): String = (a * 10 + b).toString()

    @Composable fun SlotHostA() { Label(pair(a = 9)) }
    @Composable fun SlotHostB() { Label(pair(b = 9)) }

    // The POSITIVE control for the migration question — the SAME declaration with NOTHING supplied.
    @Composable fun AllOmittedHost() { Label(pair()) }

    // The `PaddingValues(16.dp) + bottomInsetPadding()` shape: an extension receiver, one argument.
    class Pad(val v: Int)
    @Composable operator fun Pad.plus(other: Pad): Pad = Pad(v + other.v)
    @Composable fun PadLabel(p: Pad) { }
    @Composable fun PlusHost(a: Pad, b: Pad) { PadLabel(a + b) }

    // A reference vararg rides as one list: `stringResource(res, count)`'s shape. A primitive vararg and a spread
    // have no encoding.
    @Composable fun fmt(pattern: String, vararg args: Any): String = pattern + args.joinToString(",")
    @Composable fun FmtHost(n: Int) { Label(fmt("p:", n, "x")) }
    @Composable fun total(vararg n: Int): Int = n.sum()
    @Composable fun IntLabel(i: Int) { }
    @Composable fun TotalHost() { IntLabel(total(1, 2)) }
    @Composable fun SpreadHost(arr: Array<Any>) { Label(fmt("p:", *arr)) }
    // A vararg given no elements is supplied all the same, as an empty list: it has no default for a call to omit, and
    // the registrar's `${'$'}default` words carry no bit for it, so the id takes no `@` suffix.
    @Composable fun EmptyFmtHost() { Label(fmt("p:")) }
    // The resource path owns `stringResource(res)`; the `formatArgs` overload is this family's (SessionCard's `timeNote`).
    @Composable fun ResFmtHost(res: org.jetbrains.compose.resources.StringResource, n: Int) {
      Label(org.jetbrains.compose.resources.stringResource(res, n))
    }
  """

  /** The two `stringResource` overloads, declared where the resource path looks for them. */
  private val resources = """
    package org.jetbrains.compose.resources

    import androidx.compose.runtime.Composable

    class StringResource(val key: String)
    @Composable fun stringResource(resource: StringResource): String = resource.key
    @Composable fun stringResource(resource: StringResource, vararg formatArgs: Any): String = resource.key + formatArgs.size
  """

  private val sources get() = mapOf("Screen.kt" to fixture, "Res.kt" to resources)

  /** The obvious-looking general formula: the fq name over the supplied params' type fqNames. */
  private fun suppliedTypeId(fq: String, suppliedTypeFqs: List<String>): Int =
    "$fq(${suppliedTypeFqs.joinToString(",")})".hashCode()

  /** The shipped op-13 formula: the declared signature, plus the omitted-slot suffix. */
  private fun declaredSignatureId(fq: String, declaredTypeFqs: List<String>, supplied: Set<Int>): Int {
    val contract = OmittedSlotIdMirror.contract(fq, declaredTypeFqs)
    val omitted = OmittedSlotIdMirror.omittedFor(declaredTypeFqs.size, supplied)
    // Nothing omitted ⇒ the plain contract id, never an empty `@` suffix.
    return if (omitted.isEmpty()) contract.hashCode() else OmittedSlotIdMirror.omittedSlotId(contract, omitted)
  }

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("arg-carrying-value-exit"),
      moduleName = "pre-arg-carrying-value-exit",
      sources = sources,
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue("the op-stream manifest must be written", r.opStreamManifest.isFile)
    return r.opStreamManifest.readText()
  }

  @Test
  fun `a SUPPLIED-type id collides two ways where the DECLARED-signature id does not`() {
    // Overload collapse: two declarations, one supplied-type list.
    val naiveA1 = suppliedTypeId("demo.vf", listOf("kotlin.Int", "kotlin.String"))
    val naiveA2 = suppliedTypeId("demo.vf", listOf("kotlin.Int", "kotlin.String"))
    assertEquals(
      "the supplied-type formula CANNOT discriminate `vf(1,\"x\")` (decl #1, fully supplied) from " +
        "`vf(a = 1, s = \"x\")` (decl #2, `n` defaulted) — whichever invoker registered first would serve " +
        "both, a silent wrong VALUE. BindingProof below proves the two calls really do bind differently.",
      naiveA1,
      naiveA2,
    )
    val declaredA1 = declaredSignatureId("demo.vf", listOf("kotlin.Int", "kotlin.String"), setOf(0, 1))
    val declaredA2 =
      declaredSignatureId("demo.vf", listOf("kotlin.Int", "kotlin.Int", "kotlin.String"), setOf(0, 2))
    assertNotEquals(
      "the DECLARED signature separates them: Kotlin's conflicting-overload rule forces two declarations " +
        "of one name to differ in it, so `demo.vf(kotlin.Int,kotlin.String)` and " +
        "`demo.vf(kotlin.Int,kotlin.Int,kotlin.String)@1` can never coincide",
      declaredA1,
      declaredA2,
    )

    // Slot collapse: one declaration, two supplied slots, one supplied-type list. No overloading involved.
    val naiveB1 = suppliedTypeId("demo.pair", listOf("kotlin.Int"))
    val naiveB2 = suppliedTypeId("demo.pair", listOf("kotlin.Int"))
    assertEquals(
      "the supplied-type formula cannot say WHICH parameter was filled, so `pair(a = 9)` and " +
        "`pair(b = 9)` hash identically and the invoker would fill the wrong slot",
      naiveB1,
      naiveB2,
    )
    val declaredB1 = declaredSignatureId("demo.pair", listOf("kotlin.Int", "kotlin.Int"), setOf(0))
    val declaredB2 = declaredSignatureId("demo.pair", listOf("kotlin.Int", "kotlin.Int"), setOf(1))
    assertNotEquals(
      "the omitted-slot suffix is exactly the missing discriminator: `…@1` vs `…@0`",
      declaredB1,
      declaredB2,
    )

    // …and the two hazards must not be separated by accident either: every id above is distinct.
    val all = listOf(declaredA1, declaredA2, declaredB1, declaredB2)
    assertEquals("the four declared-signature ids must be pairwise distinct", all.size, all.toSet().size)
  }

  @Test
  fun `the two overloads are legal Kotlin and the shipped declared-signature key discriminates them`() {
    // Compile success alone proves the overload-collapse premise: `BindingProof`'s declared local types
    // cannot typecheck unless `vf(1,"x")` and `vf(a = 1, s = "x")` bind to different declarations.
    val text = manifestText()
    assertTrue(
      "decl #1 must appear in reloadableDecls under its DECLARED signature; manifest: $text",
      text.contains("\"key\": \"demo.vf(kotlin.Int,kotlin.String)\""),
    )
    assertTrue(
      "decl #2 must appear under a DIFFERENT declared signature — this is `stableKey`, the same " +
        "derivation `registeredContractString` uses, so the discrimination is the shipped one, not a " +
        "formula invented by this test; manifest: $text",
      text.contains("\"key\": \"demo.vf(kotlin.Int,kotlin.Int,kotlin.String)\""),
    )
  }

  @Test
  fun `every supplied-arg value call converts, each shape under its own declared-signature id`() {
    // All four formula hosts are covered by the arg-carrying value EXIT.
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("arg-carrying-value-exit-streams"),
      moduleName = "pre-arg-carrying-value-exit",
      sources = sources,
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val manifest = ComposeSlotShapeOracle.parseManifest(r.opStreamManifest)
    // Written from the formula by hand, the strings the registrar's twin registers: the declared signature,
    // then `@<omitted>` when the call leaves a param to its default.
    val expected = mapOf(
      "OverloadHostA" to ("demo.vf(kotlin.Int,kotlin.String)" to 2),
      "OverloadHostB" to ("demo.vf(kotlin.Int,kotlin.Int,kotlin.String)@1" to 2),
      "SlotHostA" to ("demo.pair(kotlin.Int,kotlin.Int)@1" to 1),
      "SlotHostB" to ("demo.pair(kotlin.Int,kotlin.Int)@0" to 1),
      "PlusHost" to ("demo.plus(demo.Pad,demo.Pad)" to 2),
      "FmtHost" to ("demo.fmt(kotlin.String,kotlin.Array)" to 2),
      "EmptyFmtHost" to ("demo.fmt(kotlin.String,kotlin.Array)" to 2),
      "ResFmtHost" to (
        "org.jetbrains.compose.resources.stringResource(org.jetbrains.compose.resources.StringResource,kotlin.Array)" to 2
        ),
    )
    for ((host, idAndCount) in expected) {
      val (idString, argCount) = idAndCount
      val decl = manifest.decls.singleOrNull { it.key.startsWith("demo.$host(") } ?: error("no row for $host")
      assertTrue("$host must be covered now", decl.covered)
      val ops = manifest.streams.getValue(decl.funKey).ops.toList()
      val call = listOf(14, idString.hashCode(), argCount)
      assertTrue(
        "$host's stream must invoke op-14 on `$idString` with $argCount argument(s); ops: $ops",
        ops.windowed(3).any { it == call },
      )
    }
    // The vararg's two elements, then the list they ride as, then the call.
    val fmt = manifest.streams.getValue(manifest.decls.single { it.key == "demo.FmtHost(kotlin.Int)" }.funKey).ops.toList()
    assertTrue("the elements become one list (op-35 of 2); ops: $fmt", fmt.windowed(2).any { it == listOf(35, 2) })
    val empty = manifest.streams.getValue(manifest.decls.single { it.key == "demo.EmptyFmtHost()" }.funKey).ops.toList()
    assertTrue("no elements are still one list (op-35 of 0); ops: $empty", empty.windowed(2).any { it == listOf(35, 0) })
    for (bail in listOf("TotalHost", "SpreadHost")) {
      assertTrue("$bail has no encoding", !manifest.decls.single { it.key.startsWith("demo.$bail(") }.covered)
    }
    // Declined by name, not by the element walk failing on a spread it cannot read.
    val exclusions = r.producerExclusions.readText()
    assertTrue("the spread is named as the reason; exclusions: $exclusions", "is spread from an array" in exclusions)
    assertTrue("so is the primitive vararg; exclusions: $exclusions", "is a vararg of a primitive type" in exclusions)
  }

  @Test
  fun `the all-omitted shape of the SAME declaration converts today — so a new id would be ADDITIVE`() {
    // `pair()`, the all-omitted shape of the same declaration, converts under `(#fn)`. The shapes are
    // disjoint at the classifier, because `composableZeroArgFnCallOps` returns null as soon as
    // `call.argumentFor(p) != null`. The arg-carrying classifier is therefore only reachable where the
    // `(#fn)` one already declined, so every `(#fn)` stream keeps its bytes and the new id is additive.
    val text = manifestText()
    assertTrue(
      "AllOmittedHost must be covered; manifest: $text",
      Regex("\"key\": \"demo\\.AllOmittedHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    assertTrue(
      "…and its stream must carry the `(#fn)` id ${"demo.pair(#fn)".hashCode()}; manifest: $text",
      text.contains("demo.pair(#fn)".hashCode().toString()),
    )
  }
}
