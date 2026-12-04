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
@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * **A private `@Composable` callee: its own file's exit first, inline expansion (op 20) only where no exit serves it.**
 *  - a file-private callee the registrar can register (Unit, not inline, no dispatch or context receiver, erasable type
 *    parameters) is called through its salted exit, registered from its own file: the compiled callee opens its own
 *    restart group, so the interpreted caller writes the layout the compiled caller wrote (op-20 splices the body into
 *    the caller's frame without that group, which would discard the callee's state on the caller's first install);
 *  - a public callee keeps the shared exit path;
 *  - op-20 remains for a private callee no exit serves. Its mechanics are pinned on callees whose self-referential bound
 *    bars the exit: the call-site args become the nested stream's params, an omitted default is pushed as the callee's
 *    own default expression, and a cycle, the depth cap, a body blocker or a default reading another param each bail
 *    the whole enclosing body (no exit to fall back to).
 *
 * Same in-process K2 harness as the other producer goldens.
 */
class OpStreamProducerInlineExpandGoldenTest {

  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_INVOKE_INLINE_COMPOSABLE = 20
  private val OP_PUSH_DEFAULT_OMITTED = 12
  private val OP_START_MOVABLE_GROUP = 31
  private val OP_END_MOVABLE_GROUP = 32
  private val OP_INVOKE_COMPOSABLE_VALUE = 14
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16

  /**
   * A restartable callee's expansion runs in a movable group of its own, keyed by the callee (its name the object
   * key, its hash the group key), as the compiled callee runs in its restart group.
   */
  private fun groupName(callee: String) = "HotSwanInlineCall|$callee"
  private fun groupKey(callee: String) = groupName(callee).hashCode()

  private val LEAF_ID = "demo.Leaf(kotlin.String)".hashCode()
  private val PUBLIC_IMPL_ID = "demo.PublicImpl(kotlin.String)".hashCode()

  private val fixtures = mapOf(
    "ComposeRuntimeStubs.kt" to """
      package androidx.compose.runtime

      @Target(
        AnnotationTarget.FUNCTION, AnnotationTarget.TYPE, AnnotationTarget.PROPERTY_GETTER,
        AnnotationTarget.PROPERTY, AnnotationTarget.PROPERTY_SETTER, AnnotationTarget.TYPE_PARAMETER,
      )
      annotation class Composable

      @Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER)
      annotation class NonRestartableComposable
    """.trimIndent(),
    "InlineFixtures.kt" to """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.NonRestartableComposable

      // A PUBLIC leaf EXIT: the inlined private bodies call it, so a nested stream references a real EXIT id.
      @Composable fun Leaf(text: String) { }

      // A PUBLIC impl: a caller of THIS keeps the shared EXIT path.
      @Composable fun PublicImpl(name: String) { Leaf(name) }
      @Composable fun ExitHost(label: String) { PublicImpl(label) }

      // ── FILE-PRIVATE callees the registrar can register: each rides its salted EXIT ──
      @Composable private fun PrivImpl(name: String) { Leaf(name) }
      @Composable fun InlineHost(label: String) { PrivImpl(label) }
      @Composable private fun PrivConst(t: String) { Leaf(t) }
      @Composable fun InlineConstHost() { PrivConst("Hi") }
      @Composable private fun DefImpl(name: String, suffix: String = "!") { Leaf(name + suffix) }
      @Composable fun DefHost(label: String) { DefImpl(label) }
      @Composable private fun Recur(n: String) { Recur(n) }
      @Composable fun CycleHost() { Recur("x") }
      @Composable private fun D2(s: String) { Leaf(s) }
      @Composable private fun D1(s: String) { D2(s) }
      @Composable fun DepthHost(label: String) { D1(label) }
      @Composable private fun DepDef(a: String, b: String = a) { Leaf(b) }
      @Composable fun DepDefHost(label: String) { DepDef(label) }
      @Composable private fun BadImpl(flag: Boolean) {
        var n = "a"
        n = "b"
        Leaf(n)
      }
      @Composable fun BadHost(flag: Boolean) { BadImpl(flag) }

      // ── Private callees whose self-referential bound bars the EXIT: op-20 is their only path ──
      @Composable private fun <T : Comparable<T>> GImpl(name: String) { Leaf(name) }
      @Composable fun GInlineHost(label: String) { GImpl<String>(label) }
      @Composable private fun <T : Comparable<T>> GConst(t: String) { Leaf(t) }
      @Composable fun GInlineConstHost() { GConst<String>("Hi") }
      // The default is a caller-context-free const, pushed at the site like the compiled `${'$'}default` prologue.
      @Composable private fun <T : Comparable<T>> GDef(name: String, suffix: String = "!") { Leaf(name + suffix) }
      @Composable fun GDefHost(label: String) { GDef<String>(label) }
      // A default reading ANOTHER param resolves nothing in the caller's scope.
      @Composable private fun <T : Comparable<T>> GDepDef(a: String, b: String = a) { Leaf(b) }
      @Composable fun GDepDefHost(label: String) { GDepDef<String>(label) }
      @Composable private fun <T : Comparable<T>> GRecur(n: String) { GRecur<T>(n) }
      @Composable fun GCycleHost() { GRecur<String>("x") }
      // A 7-level chain: inlining from the host passes the depth cap (6) at the deepest.
      @Composable private fun <T : Comparable<T>> G7(s: String) { Leaf(s) }
      @Composable private fun <T : Comparable<T>> G6(s: String) { G7<T>(s) }
      @Composable private fun <T : Comparable<T>> G5(s: String) { G6<T>(s) }
      @Composable private fun <T : Comparable<T>> G4(s: String) { G5<T>(s) }
      @Composable private fun <T : Comparable<T>> G3(s: String) { G4<T>(s) }
      @Composable private fun <T : Comparable<T>> G2(s: String) { G3<T>(s) }
      @Composable private fun <T : Comparable<T>> G1(s: String) { G2<T>(s) }
      @Composable fun GDepthHost(label: String) { G1<String>(label) }
      @Composable private fun <T : Comparable<T>> GBad(flag: Boolean) {
        var n = "a"
        n = "b"
        Leaf(n)
      }
      @Composable fun GBadHost(flag: Boolean) { GBad<String>(flag) }
      // A non-restartable callee writes into its caller's group when compiled: its expansion must too, ungrouped.
      @NonRestartableComposable @Composable private fun <T : Comparable<T>> GNonRestart(name: String) { Leaf(name) }
      @Composable fun GNonRestartHost(label: String) { GNonRestart<String>(label) }
      // An explicit argument that can write slots: the compiled call evaluates it in the caller's group.
      @Composable fun rememberLabel(): String = "x"
      @Composable fun GExplicitHost() { GImpl<String>(rememberLabel()) }
      // The same value call as an omitted default: the compiled callee evaluates it in its own group.
      @Composable private fun <T : Comparable<T>> GValDef(name: String, s: String = rememberLabel()) { Leaf(name) }
      @Composable fun GValDefHost(label: String) { GValDef<String>(label) }
    """.trimIndent(),
  )

  // ── File-private callees: the salted exit first ─────────────────────────────────────────────────────────

  /** A param forward and a const each reach the compiled callee through its salted exit; no op-20 is emitted. */
  @Test
  fun fileprivateCallee_ridesItsExitFirst() {
    val dir = freshWorkDir("exitFirst")
    val (ok, messages, produced) = compileAndProduce(dir)
    assertTrue("compile failed: $messages", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, privateExitId(dir, "demo.PrivImpl(kotlin.String)"), 1),
        emptyList(),
        valueParamCount = 1,
      ),
      produced["InlineHost"],
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, privateExitId(dir, "demo.PrivConst(kotlin.String)"), 1, 0),
        listOf(Const.S("Hi")),
        valueParamCount = 0,
      ),
      produced["InlineConstHost"],
    )
  }

  /** An omitted default rides the sentinel into the exit, whether it is a const or reads another param. */
  @Test
  fun fileprivateCallee_omittedDefaultRidesTheSentinel() {
    val dir = freshWorkDir("exitDefault")
    val (ok, messages, produced) = compileAndProduce(dir)
    assertTrue("compile failed: $messages", ok)
    for ((host, key) in listOf(
      "DefHost" to "demo.DefImpl(kotlin.String,kotlin.String)",
      "DepDefHost" to "demo.DepDef(kotlin.String,kotlin.String)",
    )) {
      assertEquals(
        host,
        OpStreamModel(
          intArrayOf(OP_LOAD_PARAM, 0, OP_PUSH_DEFAULT_OMITTED, OP_INVOKE_COMPOSABLE_STACK, privateExitId(dir, key), 2),
          emptyList(),
          valueParamCount = 1,
        ),
        produced[host],
      )
    }
  }

  /** A recursive callee, a helper chain and a body the producer cannot express are all called compiled, not inlined. */
  @Test
  fun fileprivateCallee_recursionChainsAndBlockersRunCompiled() {
    val dir = freshWorkDir("exitCompiled")
    val (ok, messages, produced) = compileAndProduce(dir)
    assertTrue("compile failed: $messages", ok)
    assertEquals(
      OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, privateExitId(dir, "demo.Recur(kotlin.String)"), 1, 0), listOf(Const.S("x")), 0),
      produced["CycleHost"],
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, privateExitId(dir, "demo.D1(kotlin.String)"), 1),
        emptyList(),
        valueParamCount = 1,
      ),
      produced["DepthHost"],
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, privateExitId(dir, "demo.BadImpl(kotlin.Boolean)"), 1),
        emptyList(),
        valueParamCount = 1,
      ),
      produced["BadHost"],
    )
    assertTrue("BadImpl was seen", produced.containsKey("BadImpl"))
    assertNull("BadImpl's own body (a reassigned var) still does not convert", produced["BadImpl"])
  }

  /** A public callee keeps the exit path, op-9 to PublicImpl, no op-20. */
  @Test
  fun publicCallee_keepsExitPathNotInline() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("exitPath"))
    assertTrue("compile failed: $messages", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, PUBLIC_IMPL_ID, 1),
        emptyList(),
        valueParamCount = 1,
      ),
      produced["ExitHost"],
    )
  }

  // ── op-20: a private callee no exit serves ──────────────────────────────────────────────────────────────

  /** A param forward inlines: push the arg, then op-20 with the callee's own body as the nested stream. */
  @Test
  fun barredCalleeWithParamForward_inlinesAsOp20() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlineParam"))
    assertTrue("compile failed: $messages", ok)
    val expectedNested = OpStreamModel(
      intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, LEAF_ID, 1),
      emptyList(),
      valueParamCount = 1,
    )
    val callee = "demo.GImpl(kotlin.String)"
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST, 0, OP_START_MOVABLE_GROUP, groupKey(callee),
          OP_LOAD_PARAM, 0, OP_INVOKE_INLINE_COMPOSABLE, 1, 1,
          OP_END_MOVABLE_GROUP,
        ),
        listOf(Const.S(groupName(callee)), Const.Nested(expectedNested)),
        valueParamCount = 1,
      ),
      produced["GInlineHost"],
    )
  }

  /** A const arg is pushed and becomes the nested stream's param 0. */
  @Test
  fun barredCalleeWithConstArg_inlinesAsOp20() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlineConst"))
    assertTrue("compile failed: $messages", ok)
    val expectedNested = OpStreamModel(
      intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, LEAF_ID, 1),
      emptyList(),
      valueParamCount = 1,
    )
    val callee = "demo.GConst(kotlin.String)"
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST, 0, OP_START_MOVABLE_GROUP, groupKey(callee),
          OP_LOAD_CONST, 1, OP_INVOKE_INLINE_COMPOSABLE, 2, 1,
          OP_END_MOVABLE_GROUP,
        ),
        listOf(Const.S(groupName(callee)), Const.S("Hi"), Const.Nested(expectedNested)),
        valueParamCount = 0,
      ),
      produced["GInlineConstHost"],
    )
  }

  /**
   * An omitted defaulted arg at the inline site pushes the callee's own default expression (a caller-context-free
   * stackable), so the nested stream's param 1 receives what the compiled `${'$'}default` prologue computes.
   */
  @Test
  fun barredCallee_omittedDefaultedArgPushesTheDefaultExpression() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlineDefault"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["GDefHost"]
    assertTrue("GDefHost must convert: the omitted `suffix` default is a pushable const; got $host", host != null)
    assertTrue(
      "the inline op must carry BOTH args (label + the pushed default), argCount 2; got $host",
      host!!.ops.toList().windowed(3).any { it[0] == OP_INVOKE_INLINE_COMPOSABLE && it[2] == 2 },
    )
    // The default is evaluated inside the callee's group, as the compiled callee evaluates it in its restart group's
    // `startDefaults`; pushed before the group opens, a slot-writing default (such as `rememberLazyListState()`) would
    // land among the caller's own slots and crash.
    val ops = host.ops.toList()
    val callee = "demo.GDef(kotlin.String,kotlin.String)"
    val nameAt = host.consts.indexOf(Const.S(groupName(callee)))
    assertEquals("opened right after the group name", listOf(OP_LOAD_CONST, nameAt, OP_START_MOVABLE_GROUP), ops.subList(0, 3))
    assertEquals("keyed by the callee", groupKey(callee), ops[3])
    assertEquals("closed last", OP_END_MOVABLE_GROUP, ops.last())
    val defaultAt = host.consts.indexOf(Const.S("!"))
    val defaultPush = ops.indices.first { ops[it] == OP_LOAD_CONST && ops[it + 1] == defaultAt }
    assertTrue("the default's push lies inside the group: $host", defaultPush > 3 && defaultPush < ops.indexOf(OP_INVOKE_INLINE_COMPOSABLE))
  }

  /**
   * An explicit argument stays in the caller's group, where the compiled call evaluates it before the callee opens its
   * own: a value call, which can write slots, is evaluated into a local first, and only its load lies inside the group.
   */
  @Test
  fun explicitArgThatCanWrite_isEvaluatedBeforeTheGroup() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlineExplicit"))
    assertTrue("compile failed: $messages", ok)
    val expectedNested = OpStreamModel(
      intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, LEAF_ID, 1),
      emptyList(),
      valueParamCount = 1,
    )
    val callee = "demo.GImpl(kotlin.String)"
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_COMPOSABLE_VALUE, "demo.rememberLabel(#fn)".hashCode(), 0, OP_STORE_LOCAL, 0,
          OP_LOAD_CONST, 0, OP_START_MOVABLE_GROUP, groupKey(callee),
          OP_LOAD_LOCAL, 0, OP_INVOKE_INLINE_COMPOSABLE, 1, 1,
          OP_END_MOVABLE_GROUP,
        ),
        listOf(Const.S(groupName(callee)), Const.Nested(expectedNested)),
        valueParamCount = 0,
      ),
      produced["GExplicitHost"],
    )
  }

  /** A default that can write slots is evaluated inside the group, never hoisted with the explicit arguments. */
  @Test
  fun defaultThatCanWrite_isEvaluatedInsideTheGroup() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlineValDefault"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["GValDefHost"] ?: throw AssertionError("GValDefHost must inline")
    val callee = "demo.GValDef(kotlin.String,kotlin.String)"
    assertEquals(Const.S(groupName(callee)), host.consts[0])
    assertEquals(
      listOf(
        OP_LOAD_CONST, 0, OP_START_MOVABLE_GROUP, groupKey(callee),
        OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_VALUE, "demo.rememberLabel(#fn)".hashCode(), 0,
        OP_INVOKE_INLINE_COMPOSABLE, 1, 2,
        OP_END_MOVABLE_GROUP,
      ),
      host.ops.toList(),
    )
  }

  /** A non-restartable callee runs in its caller's group when compiled, so its expansion opens no group either. */
  @Test
  fun nonRestartableCallee_inlinesWithoutAGroup() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlineNonRestart"))
    assertTrue("compile failed: $messages", ok)
    val host = produced["GNonRestartHost"] ?: throw AssertionError("GNonRestartHost must inline")
    assertTrue("op-20 is there: $host", OP_INVOKE_INLINE_COMPOSABLE in host.ops.toList())
    assertTrue("and no group around it: $host", OP_START_MOVABLE_GROUP !in host.ops.toList())
  }

  /** With no exit to fall back to, each op-20 refusal bails the whole enclosing body. */
  @Test
  fun barredCallee_eachInlineRefusalBailsTheWholeBody() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("inlineBail"))
    assertTrue("compile failed: $messages", ok)
    assertNull("a private composable that inlines to itself must bail (cycle)", produced["GCycleHost"])
    assertNull("a private-helper chain deeper than the cap must bail", produced["GDepthHost"])
    assertNull("a callee whose body bails must bail the caller", produced["GBadHost"])
    assertTrue("GDepDefHost was seen", produced.containsKey("GDepDefHost"))
    assertNull(
      "`b = a` resolves nothing in the CALLER's scope, and pushing anything else would diverge from the compiled default",
      produced["GDepDefHost"],
    )
    // Attribution: a shallow op-20 in the same compile converts, so the bails are the shapes, not the harness.
    assertTrue("GInlineHost must still inline", produced["GInlineHost"] != null)
  }

  // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────────

  private data class Compiled(
    val ok: Boolean,
    val messages: List<String>,
    val produced: Map<String, OpStreamModel?>,
  )

  private fun compileAndProduce(workDir: File): Compiled {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    fixtures.forEach { (name, text) -> File(srcDir, name).writeText(text) }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val produced = LinkedHashMap<String, OpStreamModel?>()
    val disposable = Disposer.newDisposable("OpStreamProducerInlineExpandGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-inline-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(hostClasspath())
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(InlineExpandCaptureExtension(produced))
      val ok = compileForTest(configuration, disposable)
      return Compiled(ok, messages.toList(), produced.toMap())
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty()
      .split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map { File(it) }
      .filter { it.exists() }

  private fun freshWorkDir(name: String): File =
    File("build/op-stream-producer-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }

  /** A file-private callee's exit id: its key plus its file's salt, the first 8 bytes of SHA-256 of the file's path. */
  private fun privateExitId(workDir: File, key: String): Int {
    val path = File(workDir, "src/InlineFixtures.kt").absolutePath
    val salt = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
      .take(8).joinToString("") { "%02x".format(it) }
    return "$key@$salt".hashCode()
  }
}

/** Runs the producer over every top-level fn (recording name → model): the shared golden collection pattern. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class InlineExpandCaptureExtension(
  private val sink: MutableMap<String, OpStreamModel?>,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl !is IrSimpleFunction) continue
        sink[decl.name.asString()] = OpStreamProducer.bodyToOpStream(decl)
      }
    }
  }
}
