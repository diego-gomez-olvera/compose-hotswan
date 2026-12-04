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
package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodNode

// An interpreted `<clinit>` must not invert ART's class-initialization order.
//
// The shape, modelled by [testutil.SealedRoute]:
//
//   sealed class SealedRoute(val route: String) {
//     object Home : SealedRoute("home")
//     …
//     companion object { val All = listOf(Home, Search, Library) }
//   }
//
// This is a static cycle: `SealedRoute.<clinit>` reads `SealedRoute$Home.INSTANCE`, and `SealedRoute$Home`'s
// initialization must first initialize its superclass `SealedRoute`. Under JVMS 5.5 the outcome is
// decided purely by which class is touched first, and the loser reads a still-unassigned static
// (see [nativeOrderDecidesTheCycle], which pins both outcomes).
//
// If `StackInterpreter.ensureClassInitialized` ran the interpreted `<clinit>` under [ClinitGuard]
// without touching ART's class, ART's `SealedRoute.<clinit>` would first be entered later, nested
// inside `SealedRoute$Home`'s initialization (triggered by the interpreted `NEW` +
// `INVOKESPECIAL <init>`). ART's `All[0]` would then be `null` forever, and the interpreter
// serves that value (baseline statics of a DEX-resident owner resolve through ART), so
// `screen.route` throws an NPE that Compose's live-edit boundary swallows: a blank screen.
// `ensureClassInitialized` therefore calls `forceArtClassInitialization` first, so ART's
// `<clinit>` is entered at the same instruction the interpreter considers the class initialized
// and ART's ordering is exactly the un-instrumented build's. "Off ⇒ unchanged": this reproduces
// the app's native order, it does not invent a safer one.
class InterpretedClinitArtInitOrderTest {

  // ─── the fixture, reached by name only ──────────────────────────────────────────────────
  // Referencing `SealedRoute.Home` by symbol from a test body would initialize the
  // app-classloader copy and destroy the very ordering under measurement. Every test gets a
  // pristine [FreshClassLoader] instead.

  private val pkg = "com.skydoves.compose.hotswan.interpreter.runtime.testutil"
  private val routeBinary = "$pkg.SealedRoute"
  private val routeInternal = routeBinary.replace('.', '/')
  private val nestedBinaries = listOf("Home", "Search", "Library", "Companion").map { "$routeBinary$$it" }

  /**
   * Loads the [SealedRoute] family itself (never delegating to the parent for it), so each
   * test observes a class family ART has not yet initialized. Everything else (Kotlin
   * stdlib, JUnit, our own runtime) still comes from the parent, so `List`, `Object` and
   * friends stay identical across the boundary.
   */
  private class FreshClassLoader(parent: ClassLoader, private val ownedPrefix: String) :
    ClassLoader(parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
      if (!name.startsWith(ownedPrefix)) return super.loadClass(name, resolve)
      findLoadedClass(name)?.let { return it }
      val bytes = readBytes(name)
      return defineClass(name, bytes, 0, bytes.size).also { if (resolve) resolveClass(it) }
    }

    fun readBytes(binaryName: String): ByteArray {
      val path = binaryName.replace('.', '/') + ".class"
      return checkNotNull(parent.getResourceAsStream(path)) { "fixture class not on test classpath: $path" }
        .use { it.readBytes() }
    }
  }

  private fun freshLoader() = FreshClassLoader(javaClass.classLoader!!, routeBinary)

  /** Register the whole fixture family as interpreter baseline classes, from its real bytes. */
  private fun registerFixtureFamily(ct: ClassTable, loader: FreshClassLoader): InterpretedClass {
    val owner = ct.installNewFromBytecode(loader.readBytes(routeBinary))
    nestedBinaries.forEach { ct.installNewFromBytecode(loader.readBytes(it)) }
    return owner
  }

  /**
   * The companion `val All` backing field, discovered rather than hard-coded: Kotlin puts a
   * companion property's backing field on the outer class, and the exact name is codegen
   * detail we must not pin by hand.
   */
  private fun listFieldName(owner: InterpretedClass): String = listFieldName(owner.node)

  private fun listFieldName(node: ClassNode): String =
    checkNotNull(
      node.fields.firstOrNull {
        (it.access and Opcodes.ACC_STATIC) != 0 && it.desc == "Ljava/util/List;"
      },
    ) { "fixture lost its companion List field — the shape under test no longer exists" }.name

  /** Same lookup, straight off the fixture's bytes (no ClassTable in play). */
  private fun listFieldNameOf(loader: FreshClassLoader): String =
    listFieldName(ClassNode().also { ClassReader(loader.readBytes(routeBinary)).accept(it, 0) })

  /** A host body that is exactly `GETSTATIC <owner>.<field> : <desc> ; ARETURN`. */
  private fun readStaticHost(
    owner: String,
    field: String,
    desc: String,
    hostName: String = "com/x/ClinitOrderHostKt",
  ): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "read", "()$desc", null, null)
    m.maxStack = 1
    m.maxLocals = 0
    m.instructions = InsnList().apply {
      add(FieldInsnNode(Opcodes.GETSTATIC, owner, field, desc))
      add(InsnNode(Opcodes.ARETURN))
    }
    m.tryCatchBlocks = mutableListOf()
    val host = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = hostName
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(host) to m
  }

  // ─── 1. the fixture really is order-sensitive (guards the test, not the product) ─────────

  /**
   * The interpreted `<clinit>` HotSwan runs must actually contain the static cycle: a
   * `GETSTATIC` of a nested subclass's `INSTANCE` from inside the base class's own
   * initializer. That read is the entire hazard: it is legal, it is what Kotlin emits for
   * `companion object { val All = listOf(Home, …) }`, and its value depends on initialization
   * order. If a future Kotlin codegen change dissolved the cycle, every other test here would
   * pass while measuring nothing.
   */
  @Test
  fun fixtureClinitStillReadsTheNestedObjectsInstance() {
    val loader = freshLoader()
    val node = ClassNode().also { ClassReader(loader.readBytes(routeBinary)).accept(it, 0) }
    val clinit = checkNotNull(node.methods.firstOrNull { it.name == "<clinit>" && it.desc == "()V" }) {
      "fixture lost its <clinit> — the shape under test no longer exists"
    }
    val reads = clinit.instructions.toArray()
      .filterIsInstance<FieldInsnNode>()
      .filter { it.opcode == Opcodes.GETSTATIC && it.name == "INSTANCE" }
      .map { it.owner }
    listOf("Home", "Search", "Library").forEach { simple ->
      assertTrue(
        "SealedRoute.<clinit> must read $routeInternal\$$simple.INSTANCE — that read IS the " +
          "cycle the ART-init-order handling exists for; got $reads",
        reads.contains("$routeInternal\$$simple"),
      )
    }
  }

  /**
   * Pins the JVMS 5.5 mechanic the hazard rides on, on a plain JVM with no interpreter
   * involved. If a future Kotlin codegen change dissolved the cycle, the product test below
   * would start passing for the wrong reason; this test fails first and says so.
   */
  @Test
  fun nativeOrderDecidesTheCycle() {
    // (a) Outer first: what an un-instrumented app typically does (the list is read before any
    //     element's property). Every element is a real object.
    freshLoader().let { loader ->
      val outer = loader.loadClass(routeBinary)
      val all = outer.getDeclaredField(listFieldNameOf(loader))
        .apply { isAccessible = true }
        .get(null) as List<*>
      assertEquals("fixture must hold three objects", 3, all.size)
      assertFalse("outer-first initialization must yield no nulls", all.contains(null))
    }

    // (b) Nested object first, the order an interpreted `<clinit>` would impose without the
    //     ART-first initialization. `All[0]` is null, forever.
    freshLoader().let { loader ->
      val home = loader.loadClass("$routeBinary\$Home")
      // Touching `INSTANCE` initializes `Home` → which initializes its super `SealedRoute`
      // → whose `<clinit>` reads the still-unassigned `Home.INSTANCE`.
      assertNotNull(home.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null))
      val outer = loader.loadClass(routeBinary)
      val all = outer.getDeclaredField(listFieldNameOf(loader))
        .apply { isAccessible = true }
        .get(null) as List<*>
      assertNull(
        "precondition of the whole defect: nested-object-first initialization poisons All[0]",
        all[0],
      )
    }
  }

  // ─── 2. the product assertion ────────────────────────────────────────────────────────────

  /**
   * Interpreted code reads the companion list of a baseline, ART-resident sealed class and must
   * get the three real ART singletons. With the order inverted it would get
   * `[null, Search, Library]`, and the next `element.route` would throw
   * "invoke …getRoute() on null receiver".
   */
  @Test
  fun interpretedClinitDoesNotInvertArtInitializationOrder() {
    val loader = freshLoader()
    val ct = ClassTable()
    val owner = registerFixtureFamily(ct, loader)
    val field = listFieldName(owner)
    val si = StackInterpreter(ct, ReflectionArtBridge(loader))

    val (host, method) = readStaticHost(routeInternal, field, "Ljava/util/List;")
    ct.installNew(host)

    @Suppress("UNCHECKED_CAST")
    val all = si.interpret(host, method, emptyArray()) as List<Any?>

    assertEquals(3, all.size)
    assertFalse(
      "interpreting a baseline sealed class's companion list must not observe a null element — " +
        "a null here blanks the screen (screen.route → NPE on null receiver)",
      all.contains(null),
    )
    // And they must be ART's singletons, not a second interpreter-minted identity: the native
    // half of the app compares `route == SealedRoute.Home` by reference.
    listOf("Home", "Search", "Library").forEachIndexed { i, simple ->
      val artInstance = loader.loadClass("$routeBinary\$$simple")
        .getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
      assertSame("All[$i] must be ART's own singleton", artInstance, all[i])
    }
  }

  /**
   * The same cycle reached through the other door: interpreted code that touches the nested
   * object first. Here HotSwan must not "improve" anything: ART's own order genuinely
   * poisons the list, and the contract is `off ⇒ unchanged`, not `on ⇒ better`. Pins
   * that [forceArtClassInitialization] reproduces the native order rather than imposing one.
   */
  @Test
  fun nestedObjectFirstStillMatchesTheUninstrumentedOutcome() {
    val loader = freshLoader()
    val ct = ClassTable()
    val owner = registerFixtureFamily(ct, loader)
    val si = StackInterpreter(ct, ReflectionArtBridge(loader))

    val (homeHost, homeMethod) = readStaticHost(
      "$routeInternal\$Home",
      "INSTANCE",
      "L$routeInternal\$Home;",
      hostName = "com/x/ClinitOrderNestedFirstHostKt",
    )
    ct.installNew(homeHost)
    assertNotNull(si.interpret(homeHost, homeMethod, emptyArray()))

    val (listHost, listMethod) = readStaticHost(routeInternal, listFieldName(owner), "Ljava/util/List;")
    ct.installNew(listHost)

    @Suppress("UNCHECKED_CAST")
    val all = si.interpret(listHost, listMethod, emptyArray()) as List<Any?>
    assertNull(
      "off ⇒ unchanged: nested-object-first must reproduce ART's own (poisoned) outcome, " +
        "exactly as the plugin-free build does — see nativeOrderDecidesTheCycle(b)",
      all[0],
    )
  }

  // ─── 3. carve-outs the ART-first initialization must not break ───────────────────────────

  /**
   * A pure-interpreter class (brand-new or DEX-stripped, `absentFromArt == true`) has no ART
   * twin to initialize. `forceArtClassInitialization` must skip it silently; its interpreted
   * `<clinit>` must still run and its overlay static must still be readable. Without the
   * `dexAbsent` guard this would surface the bridge's `loadArtClass` failure.
   */
  @Test
  fun dexAbsentClassStillRunsItsInterpretedClinit() {
    val ct = ClassTable()
    val owner = ct.installNew(InterpretedClass(overlayOnlyClass()))
    val si = StackInterpreter(ct, StubArtBridge())

    val (host, method) = readStaticHost(OVERLAY_OWNER, "TOKEN", "Ljava/lang/String;")
    ct.installNew(host)

    assertEquals("clinit-ran", si.interpret(host, method, emptyArray()))
    assertTrue("the class must have been probed and memoised as DEX-absent", owner.absentFromArt == true)
  }

  /**
   * Best-effort by contract: an ART `<clinit>` that throws must not become a new failure mode.
   * ART leaves the class erroneous either way and the next genuine ART touch raises the same
   * error it raises today, so the interpreted `<clinit>` must still run to completion here.
   */
  @Test
  fun artClinitFailureIsSwallowedAndInterpretedClinitStillRuns() {
    val ct = ClassTable()
    ct.installNew(InterpretedClass(overlayOnlyClass()))
    val bridge = object : StubArtBridge() {
      var attempts = 0
      override fun loadArtClass(internalName: String): Class<*> = Any::class.java
      override fun initializeArtClass(internalName: String) {
        attempts += 1
        throw ExceptionInInitializerError(IllegalStateException("boom in ART <clinit>"))
      }
      override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? =
        throw NoSuchFieldError(name)
    }
    val si = StackInterpreter(ct, bridge)

    val (host, method) = readStaticHost(OVERLAY_OWNER, "TOKEN", "Ljava/lang/String;")
    ct.installNew(host)

    assertEquals("clinit-ran", si.interpret(host, method, emptyArray()))
    assertEquals("ART initialization must be attempted exactly once (guarded by ClinitGuard)", 1, bridge.attempts)
  }

  /** `class OverlayOnlyKt { static String TOKEN; static { TOKEN = "clinit-ran"; } }`. */
  private fun overlayOnlyClass(): ClassNode {
    val clinit = MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    clinit.maxStack = 1
    clinit.maxLocals = 0
    clinit.instructions = InsnList().apply {
      add(LdcInsnNode("clinit-ran"))
      add(FieldInsnNode(Opcodes.PUTSTATIC, OVERLAY_OWNER, "TOKEN", "Ljava/lang/String;"))
      add(InsnNode(Opcodes.RETURN))
    }
    clinit.tryCatchBlocks = mutableListOf()
    return ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = OVERLAY_OWNER
      superName = "java/lang/Object"
      fields.add(
        FieldNode(
          Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
          "TOKEN",
          "Ljava/lang/String;",
          null,
          null,
        ),
      )
      methods.add(clinit)
    }
  }

  private companion object {
    const val OVERLAY_OWNER = "com/x/OverlayOnlyKt"
  }
}
