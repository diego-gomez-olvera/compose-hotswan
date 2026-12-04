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

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URLClassLoader

/**
 * An edit made inside a `@Composable` content lambda reaches the screen through a reload delta.
 *
 * A capture-free `@Composable` content lambda (for example `TopAppBar(title = { ... })`) is not memoised in
 * the body at all, so the memo re-init arm ([ReloadableAdapterInjector.memoReinitArmFor]) cannot reach it:
 * Compose hoists it into `ComposableSingletons$<File>Kt` and leaves a bare accessor read behind. A delta that
 * imports that accessor runs the base image's frozen `ComposableLambdaImpl`, so an edit to the direct body
 * shows up while an edit inside the lambda leaves the screen unchanged.
 *
 * A reload delta is a per-file `dynamic_cache` linked against the app's already-loaded cache dylibs: it
 * defines its own entry and imports everything else. A single-module fixture cannot reproduce that (two
 * declarations in one compile get two different durable keys), so the same file is compiled twice under the
 * same module name, pre-edit and post-edit, and the delta's classes are loaded in a child loader whose
 * parent owns the app's. Every name the app already has resolves to the app's class, as the dynamic linker
 * binds it. The two compiles are first asserted to agree on the accessor name.
 *
 * The fixture makes all four properties visible in one run:
 *  - the content lambda is capture-free, so Compose hoists it (the shape at issue);
 *  - it is handed to a skippable child, so a frozen instance shows up as a stale screen;
 *  - it holds its own `remember`ed state, so re-creating the group instead of re-entering it shows up as
 *    state loss rather than success;
 *  - the enclosing body also renders a plain statement, the control: if it ever stops, the failure is in the
 *    delta path generally, not in this class.
 */
class RealComposeDeltaHoistedLambdaTest {

  @get:Rule val tmp = TemporaryFolder()

  /** The one declaration under test; `deltaInstallDecls` names it exactly as `FunKey` renders it. */
  private val newsScreenContract = "demo.NewsScreen(kotlin.Int)"

  /**
   * @param tag `"A"` (pre-edit) or `"B"` (post-edit). It appears in two places on purpose (inside the
   *   hoisted content lambda and in the enclosing body's own statement), so one run distinguishes "the delta
   *   did nothing" from "the delta carried the body but not the lambda".
   */
  private fun screen(tag: String) = """
    @file:OptIn(InternalComposeApi::class)

    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.InternalComposeApi
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.currentComposer
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.snapshots.ObserverHandle
    import androidx.compose.runtime.snapshots.Snapshot
    import androidx.compose.runtime.tooling.CompositionData
    import kotlin.coroutines.EmptyCoroutineContext

    object Sink {
      @JvmField var title: String = ""
      @JvmField var body: String = ""
      /** Every DISTINCT content-lambda instance the child was handed, by identity: the memo churn. */
      @JvmField val identities: ArrayList<Int> = ArrayList()
      /** `remember`ed INSIDE the hoisted lambda, so a re-created group would show up as a reset. */
      @JvmField var state: androidx.compose.runtime.MutableState<Int>? = null
    }

    // SKIPPABLE by construction (one stable `@Composable` lambda parameter): handed the identical instance
    // it skips, which is what turns a frozen hoisted lambda into a stale SCREEN rather than a slot detail.
    @Composable fun Bar(title: @Composable () -> Unit) {
      val id = System.identityHashCode(title)
      if (Sink.identities.isEmpty() || Sink.identities[Sink.identities.size - 1] != id) {
        Sink.identities.add(id)
      }
      title()
    }

    @Composable fun NewsScreen(seed: Int) {
      // CAPTURE-FREE: Compose hoists this whole lambda into `ComposableSingletons${'$'}ScreenKt`.
      Bar(title = {
        val n = remember { mutableStateOf(0) }
        Sink.state = n
        Sink.title = "$tag" + n.value
      })
      // The control: a statement in the declaration's OWN body, which the delta always carried.
      Sink.body = "body-$tag"
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    object Harness {
      @JvmField var data: CompositionData? = null
      @JvmField val rendered: ArrayList<String> = ArrayList()
      private var composition: ControlledComposition? = null
      private var handle: ObserverHandle? = null
      private val pending = LinkedHashSet<Any>()

      fun start() {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }
        c.setContent {
          data = currentComposer.compositionData
          NewsScreen(3)
        }
        rendered.add(Sink.title + "/" + Sink.body)
      }

      /** Move the state the hoisted lambda remembers, WITHOUT settling. */
      fun poke(v: Int) {
        Snapshot.withMutableSnapshot { Sink.state!!.value = v }
      }

      fun settle() {
        repeat(3) { pump() }
        rendered.add(Sink.title + "/" + Sink.body)
      }

      /**
       * Re-run the carried declaration with NOTHING installed in between — the "did the delta's lambda
       * stay ONE instance?" probe. Bumping the key's own generation is what an install does minus the
       * install, and it is the state the adapter shell's `blockFor(key, …)` read has subscribed to, so the
       * body really does re-run rather than the pump quietly finding nothing to do.
       */
      fun settleAgain(key: Int) {
        com.skydoves.compose.hotswan.reload.HotSwanBlocks.genFor(key).value++
        repeat(3) { pump() }
        rendered.add(Sink.title + "/" + Sink.body)
      }

      private fun pump() {
        Snapshot.sendApplyNotifications()
        val c = composition ?: return
        if (pending.isNotEmpty()) {
          val changed = LinkedHashSet(pending)
          pending.clear()
          c.recordModificationsOf(changed)
        }
        if (c.recompose()) c.applyChanges()
      }

      fun dispose() {
        handle?.dispose()
        handle = null
        composition?.dispose()
        composition = null
      }
    }
  """

  /**
   * @param delta true for the second image, the one that carries `deltaInstallDecls` and therefore gets an
   *   install entry. The module name is shared deliberately: Compose puts the module name in the holder's
   *   accessor (`getLambda$53273943$newsapp`), and two names would make the delta import a symbol the app
   *   does not export, i.e. a link failure standing in for the behaviour under test.
   */
  private fun compile(tag: String, source: String, delta: Boolean, ceiling: Boolean) =
    RealComposeK2Compiler.compile(
      ceiling = ceiling,
      workDir = tmp.newFolder(tag),
      moduleName = "newsapp",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to screen(source)),
      hotswanPluginOptions = listOfNotNull(
        "reloadAdapterBlanket=true",
        // The delta tier's door (iOS simulator and the dynamic-cache topology). Both images carry it,
        // because the app image and the delta must be built from the same configuration.
        "promoteFileLocalRefs=true",
        "deltaInstallDecls=$newsScreenContract".takeIf { delta },
      ),
      jvmTarget = "11",
    )

  @Test fun `an edit inside a hoisted @Composable content lambda renders through a delta`() =
    editInsideHoistedLambdaRendersThroughDelta(ceiling = false)

  /**
   * The same on the ceiling Kotlin line. Kotlin 2.5's Compose builds the hoisted instance in the holder's getter on
   * first read and leaves its backing field without an initializer, which the carrier used to read as "cannot
   * resolve" and refuse: every delta reading a hoisted lambda took the full leg.
   */
  @Test fun `an edit inside a hoisted @Composable content lambda renders through a delta on the ceiling Kotlin`() =
    editInsideHoistedLambdaRendersThroughDelta(ceiling = true)

  private fun editInsideHoistedLambdaRendersThroughDelta(ceiling: Boolean) {
    val app = compile("app", "A", delta = false, ceiling = ceiling)
    val dlt = compile("delta", "B", delta = true, ceiling = ceiling)
    assertTrue("app compile must succeed: ${app.errors} ${app.pluginLog}", app.exitOk && app.errors.isEmpty())
    assertTrue("delta compile must succeed: ${dlt.errors} ${dlt.pluginLog}", dlt.exitOk && dlt.errors.isEmpty())
    if (ceiling) assertCeilingShape(app)

    // Arrange 1: the two images agree on the durable key, so the linkage below is the real one. If the key
    // moved, the delta would import a symbol the app does not export and this test would be measuring a
    // link failure instead of a stale lambda.
    assertEquals(
      "the two compiles must hoist the content lambda under the SAME durable key, or the delta is not " +
        "modelling the device's linkage at all",
      holderAccessorsOf(app),
      holderAccessorsOf(dlt),
    )
    assertEquals(
      "arrange: this fixture hoists exactly two capture-free `@Composable` lambdas — the screen's " +
        "`title = { … }` and the harness's `setContent { … }` — and only the FIRST is reachable from the " +
        "carried declaration, which is what the delta-entry count below pins. got: ${holderAccessorsOf(app)}",
      2,
      holderAccessorsOf(app).size,
    )

    // Arrange 2: the module's own output is untouched by the fix. The enclosing body still reads the holder
    // accessor, so its own slot run is byte-identical and the op-stream's "a capture-free `@Composable`
    // lambda costs zero own-slots" model still holds.
    assertTrue(
      "the app image's compiled body must still read the hoisted holder — this fix may not change the " +
        "module's own output. calls = ${callsIn(app, "demo/ScreenKt")}",
      callsIn(app, "demo/ScreenKt").any { it.startsWith("demo/ComposableSingletons\$ScreenKt.getLambda") },
    )

    // The fix, on the artifact: the delta entry must define the lambda it runs, not import the app's.
    assertTrue(
      "the delta entry must not read the base image's hoisted holder; that read IS the defect. " +
        "calls = ${callsIn(dlt, deltaEntryInternalNameOf(dlt))}",
      callsIn(dlt, deltaEntryInternalNameOf(dlt))
        .none { it.startsWith("demo/ComposableSingletons\$ScreenKt.getLambda") },
    )
    // ...and it must build its own, through Compose's own factory. Exactly one: the delta carries the
    // hoisted lambdas its carried declaration reads and no others; the harness's own `setContent { ... }`
    // block is hoisted into the same holder and must not be dragged in.
    assertEquals(
      "the delta entry must build exactly the ONE hoisted lambda its carried declaration reads. " +
        "calls = ${callsIn(dlt, deltaEntryInternalNameOf(dlt))}",
      1,
      callsIn(dlt, deltaEntryInternalNameOf(dlt))
        .count { it == "androidx/compose/runtime/internal/ComposableLambdaKt.composableLambdaInstance" },
    )

    // ── The composition, over the device's linkage ───────────────────────────────────────────────────
    val loaderApp = URLClassLoader(
      (listOf(app.classesDir) + RealComposeK2Compiler.composeRuntimeJars())
        .map { it.toURI().toURL() }.toTypedArray(),
      RealComposeK2Compiler::class.java.classLoader,
    )
    // Parent-first, which is the point: everything the app already owns resolves to the app's class, and
    // only the delta's own entry comes from the delta, as `dlopen` binds a delta dylib against the app's
    // cache dylibs.
    val loaderDelta = URLClassLoader(arrayOf(dlt.classesDir.toURI().toURL()), loaderApp)
    assertTrue(
      "arrange: the holder must resolve to the APP's class through the delta's loader, or the linkage " +
        "being modelled is not the device's",
      loaderDelta.loadClass("demo.ComposableSingletons\$ScreenKt").classLoader === loaderApp,
    )

    val harness = loaderApp.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    assertEquals(
      "arrange: the APP image renders first, with the hoisted lambda's own state at 0",
      "A0/body-A",
      renderedOf(harness, instance).last(),
    )
    val identitiesAfterStart = identitiesOf(harness, instance).size

    // Move the state the hoisted lambda remembers, unsettled, so the install and the state change land in
    // one pass: re-creating the lambda's group instead of re-entering it would render `B0` here, which is
    // state loss, not success.
    harness.getMethod("poke", Int::class.javaPrimitiveType).invoke(instance, 7)

    val entry = loaderDelta.loadClass(deltaEntryInternalNameOf(dlt).replace('/', '.'))
      .getDeclaredMethod("hotswanInstallDeltaV1").apply { isAccessible = true }
    assertEquals("arrange: the delta entry must install the one declaration it carries", 1, entry.invoke(null))
    harness.getMethod("settle").invoke(instance)

    assertEquals(
      "`B7` = the edit inside the hoisted content lambda is on screen (`B`) AND the " +
        "state that lambda remembers survived the reload (`7`). The defect reads `A7/body-B`: the " +
        "declaration's own body is carried and rendered while the content lambda keeps the base image's " +
        "frozen instance — installed, acked, and stale. rendered = ${renderedOf(harness, instance)}",
      "B7/body-B",
      renderedOf(harness, instance).last(),
    )
    val identitiesAfterInstall = identitiesOf(harness, instance).size
    assertEquals(
      "…and it must be ONE new instance, not a stream of them: the child may be handed exactly one " +
        "replacement. identities = ${identitiesOf(harness, instance)}",
      identitiesAfterStart + 1,
      identitiesAfterInstall,
    )

    // Stuck churning would cost every frame rather than one reload, so it is asserted: the delta's copy lives
    // in a `val` of the install entry, which runs once, so every later composition of the carried body hands
    // the child the same instance and the skippable child keeps skipping. Splicing the
    // `composableLambdaInstance(...)` call into the body instead fails exactly here.
    harness.getMethod("settleAgain", Int::class.javaPrimitiveType)
      .invoke(instance, newsScreenContract.hashCode())
    assertEquals(
      "the delta's lambda is built ONCE, when the entry runs — a new instance per composition would " +
        "defeat skipping on every frame for every content slot of every reloaded declaration. " +
        "identities = ${identitiesOf(harness, instance)}",
      identitiesAfterInstall,
      identitiesOf(harness, instance).size,
    )
    assertEquals(
      "…and the screen must not move either",
      "B7/body-B",
      renderedOf(harness, instance).last(),
    )
    harness.getMethod("dispose").invoke(instance)
  }

  /**
   * What the hoisted lambda reads has to be promoted too, or carrying its body refuses every delta.
   *
   * `DeltaFileLocalPromotion` renames the top-level `private` declarations a carried body names, because
   * Kotlin anchors such a declaration's `IdSignature` to its own file and a delta is a different file. Its
   * walk therefore has to include the hoisted bodies the delta carries, not only the extracted lambda.
   *
   * The two halves are asserted together because they are one decision:
   *  - the private the lambda reads is promoted (so the common shape still rides the delta), and
   *  - the delta really carries the declaration (`installNative` emitted, entry returns 1).
   *
   * Without that extra root the second half is a refusal ("reload delta cannot carry demo.Screen(kotlin.Int)
   * ... references `Accent`") and every save on that module takes the full leg. The refusal still fires for
   * anything the promotion cannot reach.
   */
  @Test fun `a private declaration read only inside a hoisted lambda is promoted, not refused`() =
    privateReadOnlyInsideHoistedLambdaIsPromoted(ceiling = false)

  @Test fun `a private declaration read only inside a hoisted lambda is promoted on the ceiling Kotlin`() =
    privateReadOnlyInsideHoistedLambdaIsPromoted(ceiling = true)

  private fun privateReadOnlyInsideHoistedLambdaIsPromoted(ceiling: Boolean) {
    val fixture = """
      package demo

      import androidx.compose.runtime.Composable

      private val Accent: String = "accent"

      object Sink { @JvmField var text: String = "" }

      @Composable fun Slot(content: @Composable () -> Unit) { content() }

      @Composable fun Screen(seed: Int) {
        // `Accent` is read ONLY from inside the hoisted lambda — never from `Screen`'s own body.
        Slot(content = { Sink.text = Accent })
      }
    """
    val r = RealComposeK2Compiler.compile(
      ceiling = ceiling,
      workDir = tmp.newFolder("filelocal"),
      moduleName = "filelocal",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "promoteFileLocalRefs=true",
        "deltaInstallDecls=demo.Screen(kotlin.Int)",
      ),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors} ${r.pluginLog}", r.exitOk && r.errors.isEmpty())
    if (ceiling) assertCeilingShape(r)

    val promotion = r.messages.firstOrNull { "file-local promotion" in it }
    assertTrue(
      "the private the hoisted lambda reads must be promoted — got: $promotion, all = ${r.messages}",
      promotion != null && "1/1 declaration(s) promoted" in promotion,
    )
    assertTrue(
      "…and the declaration must still be CARRIED, not refused — got: ${r.messages}",
      r.messages.none { "reload delta cannot carry" in it },
    )
    val entry = deltaEntryInternalNameOf(r)
    assertTrue(
      "the entry must install the declaration. calls = ${callsIn(r, entry)}",
      callsIn(r, entry).any { it == "com/skydoves/compose/hotswan/reload/HotSwanBlocks.installNative" },
    )
    assertTrue(
      "…and the carried hoisted body must reach the private through its PROMOTED name, or the delta " +
        "image cannot link it. calls = ${callsIn(r, entry)}",
      callsIn(r, entry).any { DeltaFileLocalPromotion.MANGLE_INFIX in it },
    )
  }

  // ── Helpers ────────────────────────────────────────────────────────────────────────────────────────

  /**
   * Arrange for a ceiling run: the classes really are from the ceiling line, and its holder really is the lazy
   * shape (no `composableLambdaInstance` in `<clinit>`, one in a getter). Without this a ceiling test that silently
   * compiled on the catalog line, or on a Compose that went back to field initializers, would pass for the wrong
   * reason.
   */
  private fun assertCeilingShape(r: RealComposeK2Compiler.Result) {
    val ceiling = RealComposeK2Compiler.ceilingKotlinVersion().split('.').take(2).joinToString(".")
    assertEquals(
      "arrange: the holder must be compiled by the ceiling Kotlin",
      ceiling,
      RealComposeK2Compiler.metadataVersionOf(r, "demo/ComposableSingletons\$ScreenKt"),
    )
    val holder = ClassNode().also {
      ClassReader(r.bytesOf("demo/ComposableSingletons\$ScreenKt")).accept(it, ClassReader.SKIP_FRAMES)
    }
    val builders = holder.methods.filter { m ->
      m.instructions.toArray().any { it is MethodInsnNode && it.name == "composableLambdaInstance" }
    }.map { it.name }
    assertTrue(
      "arrange: the ceiling holder builds its lambdas in getters, not in `<clinit>`: $builders",
      builders.isNotEmpty() && builders.all { it.startsWith("getLambda") },
    )
  }

  /** The holder's `getLambda$<durableKey>$<module>` accessors: the names the delta would have imported. */
  private fun holderAccessorsOf(r: RealComposeK2Compiler.Result): List<String> {
    val bytes = r.bytesOf("demo/ComposableSingletons\$ScreenKt") ?: return emptyList()
    val node = ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_FRAMES) }
    return node.methods.map { it.name }.filter { it.startsWith("getLambda") }.sorted()
  }

  private fun deltaEntryInternalNameOf(r: RealComposeK2Compiler.Result): String =
    requireNotNull(
      r.emittedClassInternalNames()
        .firstOrNull { it.startsWith("com/skydoves/compose/hotswan/reload/delta/") },
    ) { "no delta entry class emitted; got ${r.emittedClassInternalNames()}" }

  /** `<owner>.<name>` for every call in every method of [internalName] and its lambda children. */
  private fun callsIn(r: RealComposeK2Compiler.Result, internalName: String): List<String> {
    val out = mutableListOf<String>()
    for (name in r.emittedClassInternalNames()) {
      if (name != internalName && !name.startsWith("$internalName$")) continue
      val node = ClassNode().also {
        ClassReader(requireNotNull(r.bytesOf(name))).accept(it, ClassReader.SKIP_FRAMES)
      }
      for (m in node.methods) {
        out += m.instructions.toArray().filterIsInstance<MethodInsnNode>().map { "${it.owner}.${it.name}" }
      }
    }
    return out
  }

  private fun renderedOf(harness: Class<*>, instance: Any): List<String> {
    @Suppress("UNCHECKED_CAST")
    return harness.getField("rendered").get(instance) as List<String>
  }

  private fun identitiesOf(harness: Class<*>, instance: Any): List<Int> {
    val sink = harness.classLoader.loadClass("demo.Sink")
    @Suppress("UNCHECKED_CAST")
    return sink.getField("identities").get(null) as List<Int>
  }
}
