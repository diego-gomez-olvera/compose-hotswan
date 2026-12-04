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
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * `@Composable` property getters reload, and are never refused silently.
 *
 * A property accessor is the shape every Compose design system uses to expose tokens (`Theme.colors`,
 * `Theme.typography`, `LocalNavigator.current`, ...). It is not a `declarations` entry: it hangs off an
 * `IrProperty` as `getter`/`setter`, so walking `declarations.filterIsInstance<IrSimpleFunction>()` misses it.
 * A theme `object` whose only members are accessors would then get no `_INTERP` sibling at all (dropped as
 * empty, with no `SkipReasonCode`, manifest line or warning), and the IDE would report success while the
 * screen did not move. `ClassSplitter` walks `ClassSplitter.splittableFunctionsOf` instead.
 *
 * ## Fixture depth
 *
 * The defect lives in IR enumeration, which is Compose-independent, but the artefact gates downstream
 * (`VerifyComposableSiblingTask.isUserComposableMethod`) key on a literal `Landroidx/compose/runtime/Composer;`
 * in the descriptor. So the fixture declares a real `androidx.compose.runtime.Composer` interface and gives
 * every accessor that parameter, making the emitted descriptors byte-faithful to a Compose build. (`androidx.`
 * is a `FRAMEWORK_PREFIXES` package, so the stub interface itself is correctly never collected.) Shapes are
 * exercised at member / top-level / extension / object depth because the three rewrite sites and the facade
 * pass are four different code paths.
 */
class AccessorSiblingTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  /** The real descriptor `VerifyComposableSiblingTask` keys on. */
  private val composerStub = """
    package androidx.compose.runtime
    interface Composer { fun noop() }
  """.trimIndent()

  private fun compile(
    dir: String,
    source: String,
    instrumentObjects: Boolean = true,
    excludePatterns: List<String> = emptyList(),
    skipSink: MutableList<SkipRecord>? = null,
  ): InProcessKotlinCompiler.Result {
    val r = InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(dir),
      sources = mapOf(
        "Interpreter.kt" to interpreterStub,
        "Composer.kt" to composerStub,
        "Theme.kt" to source.trimIndent(),
      ),
      instrumentObjects = instrumentObjects,
      excludePatterns = excludePatterns,
      skipSink = skipSink,
    )
    assertTrue("compile of $dir must succeed: ${r.messages}", r.success)
    assertEquals(
      "compile of $dir must report no ERROR",
      emptyList<String>(),
      r.messages.filter { it.startsWith("ERROR") },
    )
    return r
  }

  // ── ASM readers ────────────────────────────────────────────────────────────────────────

  private data class Method(val name: String, val desc: String, val ldc: List<String>, val calls: List<String>)

  private fun methodsOf(r: InProcessKotlinCompiler.Result, internalName: String): List<Method> {
    val bytes = requireNotNull(r.bytesOf(internalName)) {
      "$internalName was not emitted; emitted = ${r.emittedClassInternalNames()}"
    }
    val out = mutableListOf<Method>()
    ClassReader(bytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(a: Int, n: String?, d: String?, s: String?, e: Array<out String>?): MethodVisitor {
          val ldc = mutableListOf<String>()
          val calls = mutableListOf<String>()
          out += Method(n.orEmpty(), d.orEmpty(), ldc, calls)
          return object : MethodVisitor(Opcodes.ASM9) {
            override fun visitLdcInsn(value: Any?) {
              if (value is String) ldc += value
            }
            override fun visitMethodInsn(op: Int, owner: String?, name: String?, desc: String?, itf: Boolean) {
              calls += "$owner.$name"
            }
          }
        }
      },
      0,
    )
    return out
  }

  private fun method(r: InProcessKotlinCompiler.Result, internalName: String, name: String): Method? =
    methodsOf(r, internalName).firstOrNull { it.name == name }

  /**
   * The dispatch key a rewritten stub baked in, or `null` if [name] is not a stub.
   *
   * Picked by shape, not by position: a stub body also LDCs the declaring class's internal name and, for a method with
   * reference params, the `Intrinsics.checkNotNullParameter` param-name strings, which kotlinc emits first.
   * Indexing positionally reads `"$this$shape"`.
   */
  private fun dispatchKeyOf(r: InProcessKotlinCompiler.Result, internalName: String, name: String): String? {
    val m = method(r, internalName, name) ?: return null
    if (m.calls.none { it.endsWith("Interpreter.dispatch") }) return null
    return m.ldc.lastOrNull { KEY_SHAPE.matches(it) }
  }

  // ── The headline shape: `object AppTheme { val colors @Composable get() = ... }` ────────────

  private val designSystemObject = """
    package theme
    import androidx.compose.runtime.Composer
    class Colors(val primary: Int)
    object AppTheme {
      val colors: Colors get() = Colors(1)
      fun colorsC(c: Composer): Colors = Colors(2)
      val current: Colors
        get() = Colors(3)
    }
    object TokenTheme {
      private var seed = 7
      val palette: Colors
        get() = Colors(seed)
    }
  """

  /**
   * An `object` whose only members are custom accessors. Without accessor enumeration its sibling is dropped as
   * empty (`hasCopiedMembers == false`) and the class vanishes from the artefact silently.
   */
  @Test fun `an object whose only members are custom accessors now gets a non-empty sibling`() {
    val r = compile(
      "objectonly",
      """
        package theme
        class Colors(val primary: Int)
        object AppThemeLike {
          val colors: Colors
            get() = Colors(1)
          val background: Colors
            get() = Colors(2)
        }
      """,
    )
    val sibling = methodsOf(r, "theme/AppThemeLike_INTERP").map { it.name }
    assertTrue("the sibling must carry getColors: $sibling", "getColors" in sibling)
    assertTrue("the sibling must carry getBackground: $sibling", "getBackground" in sibling)
    assertEquals(
      "…and the user class's accessors must be dispatch stubs pointing at exactly those",
      "getColors()Ltheme/Colors;",
      dispatchKeyOf(r, "theme/AppThemeLike", "getColors"),
    )
    assertEquals(
      "getBackground()Ltheme/Colors;",
      dispatchKeyOf(r, "theme/AppThemeLike", "getBackground"),
    )
  }

  /** The sibling method name and the baked key must be the same string, or nothing resolves. */
  @Test fun `the sibling method name and the dispatch key name are one string`() {
    val r = compile("names", designSystemObject)
    for ((owner, sib) in listOf("theme/AppTheme" to "theme/AppTheme_INTERP", "theme/TokenTheme" to "theme/TokenTheme_INTERP")) {
      val siblingNames = methodsOf(r, sib).map { it.name }.toSet()
      for (m in methodsOf(r, owner)) {
        val key = dispatchKeyOf(r, owner, m.name) ?: continue
        assertTrue(
          "$owner.${m.name} dispatches on key '$key' but $sib carries $siblingNames",
          key.substringBefore('(') in siblingNames,
        )
      }
    }
  }

  // ── Top-level / file-facade accessors ───────────────────────────────────────────────────

  /**
   * A top-level property and a top-level extension property. Both live on the `<File>Kt` facade, whose sibling
   * is built by a separate pass keyed on `IrSimpleFunction.parent`; if an accessor's parent is the `IrProperty`
   * rather than the `IrFile`, that pass drops it and the stub is orphaned (a blank screen), which is why
   * `ClassSplitter.topLevelFileOf` resolves both spellings.
   */
  @Test fun `top-level and extension property accessors reach the file facade sibling`() {
    val r = compile(
      "toplevel",
      """
        package theme
        import androidx.compose.runtime.Composer
        class Nav(val id: Int)
        class Card(val n: Int)
        val currentNav: Nav
          get() = Nav(1)
        val Card.shape: Int
          get() = n * 2
        fun readsComposer(c: Composer): Nav = Nav(3)
      """,
    )
    val siblingNames = methodsOf(r, "theme/ThemeKt_INTERP").map { it.name }.toSet()
    assertTrue("facade sibling must carry getCurrentNav: $siblingNames", "getCurrentNav" in siblingNames)
    assertTrue("facade sibling must carry getShape: $siblingNames", "getShape" in siblingNames)
    assertEquals("getCurrentNav()Ltheme/Nav;", dispatchKeyOf(r, "theme/ThemeKt", "getCurrentNav"))
    assertEquals("getShape(Ltheme/Card;)I", dispatchKeyOf(r, "theme/ThemeKt", "getShape"))
  }

  // ── The JvmAbi naming rules, taken from the compiler and not re-derived ────────────────

  /**
   * `is`-prefix and `@get:JvmName`. "Prepend get and capitalise" is the obvious wrong answer for `val isReady`:
   * kotlinc names it `isReady()`, and a sibling named `getIsReady` would be a method nothing ever calls.
   */
  @Test fun `is-prefix and JvmName follow kotlinc, on the sibling and in the key alike`() {
    val r = compile(
      "abi",
      """
        package theme
        object Flags {
          val isReady: Boolean
            get() = true
          @get:JvmName("customName") val renamed: String
            get() = "r"
          var tuning: Int
            get() = 5
            set(v) { println(v) }
        }
      """,
    )
    val real = methodsOf(r, "theme/Flags").map { it.name }.toSet()
    val sibling = methodsOf(r, "theme/Flags_INTERP").map { it.name }.toSet()
    // The relation, not a table: whatever kotlinc named the real member, the sibling matches.
    for (n in listOf("isReady", "customName", "getTuning", "setTuning")) {
      assertTrue("kotlinc really emits $n on the real class: $real", n in real)
      assertTrue("…and the sibling must agree: $sibling", n in sibling)
      assertTrue("…and the stub must key on it", dispatchKeyOf(r, "theme/Flags", n)?.startsWith("$n(") == true)
    }
    assertTrue("getIsReady is the wrong answer and must not appear: $sibling", "getIsReady" !in sibling)
  }

  // ── The narrowing, stated as a test so widening it is a decision ───────────────────────

  /**
   * A `DEFAULT_PROPERTY_ACCESSOR` (the synthesised getter of `val x = 1`) stays native. Admitting it would route
   * every trivial property read of every user class through `Interpreter.dispatch`; there is also nothing to
   * reload, because the field initialiser is siblinged separately by `copyUserFieldsToSibling`. Deliberate; see
   * `ClassSplitter.splittableFunctionsOf`.
   */
  @Test fun `a default backing-field accessor stays native — the narrowing is deliberate`() {
    val r = compile(
      "narrow",
      """
        package theme
        class Holder {
          val plain: Int = 1
          var mutable: String = "a"
          val computed: Int
            get() = plain + 1
        }
      """,
    )
    assertNull("a default getter must not be stubbed", dispatchKeyOf(r, "theme/Holder", "getPlain"))
    assertNull(dispatchKeyOf(r, "theme/Holder", "getMutable"))
    assertNull(dispatchKeyOf(r, "theme/Holder", "setMutable"))
    val sibling = methodsOf(r, "theme/Holder_INTERP").map { it.name }.toSet()
    assertEquals(
      "…and must not be siblinged either: $sibling",
      emptySet<String>(),
      sibling.intersect(setOf("getPlain", "getMutable", "setMutable")),
    )
    assertTrue("the custom one still is: $sibling", "getComputed" in sibling)
  }

  // ── The invariant every gate downstream depends on ─────────────────────────────────────

  /**
   * Rewrite-set ⊆ sibling-set, over a module that mixes every shape. This is the contract
   * `VerifyComposableSiblingTask` fails the build on (`"NOT a dispatch stub but its class IS siblinged"` / the
   * `#orphan-stub` guard), and the reason an accessor's key is JVM-named: that task reads `mn.name` off the
   * compiled class (`getColors`) and requires the baked LDC to start with `getColors(`.
   */
  @Test fun `every dispatch stub has a matching sibling method, and vice versa`() {
    val r = compile(
      "invariant",
      """
        package theme
        import androidx.compose.runtime.Composer
        class Colors(val p: Int)
        object AppTheme {
          val colors: Colors
            get() = Colors(1)
          fun tint(c: Composer): Colors = Colors(2)
        }
        class Widget {
          val label: String
            get() = "w"
          fun render(c: Composer): String = label
        }
        val topToken: Colors
          get() = Colors(9)
        fun topRender(c: Composer): Colors = topToken
      """,
    )
    // `theme/` only: the `Interpreter` stub is itself a user class in this fixture and is instrumented like any
    // other; it is scaffolding, not a shape under test.
    val siblings = r.emittedClassInternalNames().filter { it.endsWith("_INTERP") && it.startsWith("theme/") }
    assertTrue("the fixture must produce siblings at all: $siblings", siblings.size >= 3)
    for (sib in siblings) {
      val owner = sib.removeSuffix("_INTERP")
      val siblingKeys = methodsOf(r, sib).map { it.name + it.desc }.toSet()
      for (m in methodsOf(r, owner)) {
        val key = dispatchKeyOf(r, owner, m.name) ?: continue
        assertTrue(
          "$owner.${m.name} has a stub keyed '$key' with no counterpart in $sib ($siblingKeys) — " +
            "this is the orphan stub VerifyComposableSiblingTask fails the build on",
          key in siblingKeys,
        )
      }
    }
    // ...and the direction that proves the test is not vacuous: the accessors really are stubbed.
    assertEquals("getColors()Ltheme/Colors;", dispatchKeyOf(r, "theme/AppTheme", "getColors"))
    assertEquals("getLabel()Ljava/lang/String;", dispatchKeyOf(r, "theme/Widget", "getLabel"))
    assertEquals("getTopToken()Ltheme/Colors;", dispatchKeyOf(r, "theme/ThemeKt", "getTopToken"))
  }

  /**
   * The refusal seam. `wouldTripViewReceiverSubtype` decides whether to refuse a class by scanning its members'
   * stashed bodies for a `super.<method>()` or a non-public inherited read. If it scanned only
   * `filterIsInstance<IrSimpleFunction>()`, an accessor carrying that hazard would be invisible to it: the class
   * admitted, the body deep-copied, and K2's post-extension `SyntheticAccessorLowering` asserting
   * `Dispatch receiver type X_INTERP is not a subtype of <externalSuper>` in a phase no try/catch here can reach.
   * It scans `splittableFunctionsOf`.
   *
   * When the class is refused, the accessor's original body must be restored; `restoreOriginalBodies` walks the
   * same enumeration for the same reason. A stub left behind on a refused class paints nothing, which is
   * strictly worse than staying native.
   */
  @Test fun `an accessor carrying the refusal hazard is seen by the guard, and restored`() {
    val r = compile(
      "refusal",
      """
        package theme
        open class ExternalLike {
          protected open val secret: String = "s"
          open fun setup(): Int = 1
        }
        class Widget : ExternalLike() {
          val viaSuper: Int
            get() = super.setup()
        }
      """,
    )
    // Whatever the guard decides, the two halves must agree: either the class is siblinged and the accessor is a
    // stub with a counterpart, or it is refused and the accessor is native. What must never happen is a stub
    // with no sibling.
    val siblingKeys = r.bytesOf("theme/Widget_INTERP")
      ?.let { methodsOf(r, "theme/Widget_INTERP").map { m -> m.name + m.desc }.toSet() }
    val key = dispatchKeyOf(r, "theme/Widget", "getViaSuper")
    if (key == null) {
      assertTrue(
        "refused ⇒ the accessor body must be back to native, and no sibling copy may claim it",
        siblingKeys == null || "getViaSuper()I" !in siblingKeys,
      )
    } else {
      assertTrue(
        "stubbed ⇒ the sibling must carry it: $siblingKeys",
        siblingKeys != null && key in siblingKeys,
      )
    }
  }

  /**
   * The refusal seam, at the depth the guard actually lives. The test above uses a user supertype, so
   * `firstExternalNonAnyClassSupertype` returns `null` and `wouldTripViewReceiverSubtype` never runs: it shows
   * the two halves agree but says nothing about the guard. The guard's precondition is an external non-`Any`
   * class supertype, so the fixture needs one that is genuinely classpath-resident. `java.util.ArrayList` is (no
   * `android.jar` required), and `super.size` is a super-qualified property access, i.e. the hazard carried by an
   * accessor and by nothing else on the class.
   *
   * Two independent production lines are pinned here, and each fails a different way:
   *  - `wouldTripViewReceiverSubtype` must see the accessor (it scans `splittableFunctionsOf`). Blind to it, the
   *    class is admitted, the body is deep-copied onto an `Any`-extending sibling, and K2's post-extension
   *    `SyntheticAccessorLowering` asserts `Dispatch receiver type W_INTERP is not a subtype of
   *    java.util.ArrayList` in a phase after this extension returns, which no try/catch here can reach.
   *  - `restoreOriginalBodies` must restore the accessor when the class is refused (it walks the same
   *    enumeration). Missing it, the accessor keeps its `Interpreter.dispatch` stub with no sibling to answer
   *    it: the orphan stub, which paints nothing instead of running native.
   */
  @Test fun `a class refused for an ORDINARY method restores its accessors too`() {
    val skips = mutableListOf<SkipRecord>()
    val r = compile(
      "extsuper",
      """
        package theme
        class Listy : java.util.ArrayList<String>() {
          override fun clear() { super.clear() }
          val doubled: Int
            get() = 21 * 2
        }
      """,
      skipSink = skips,
    )
    // `clear()` super-calls into a real external super, so the guard refuses it. The refusal is per member (see
    // `ClassSplitter.viewReceiverMemberHazard`): `clear` is left native and the class keeps its sibling, instead
    // of the whole class going native for one member's hazard.
    assertTrue(
      "the guard must refuse the ORDINARY method carrying the hazard; skips=$skips",
      skips.any { it.fqClassName == "theme.Listy.clear" },
    )
    // The point, asserted in both directions: the rewrite-set and the sibling-set must agree member by member.
    // `clear` is refused, so neither stubbed nor copied; `getDoubled` is clean, so stubbed and copied. A stub with
    // no sibling counterpart is the orphan stub, which paints nothing instead of running native.
    val siblingKeys = methodsOf(r, "theme/Listy_INTERP").map { it.name + it.desc }.toSet()
    assertTrue("the refused member must not be copied: $siblingKeys", siblingKeys.none { it.startsWith("clear(") })
    assertNull("the refused member must not keep a dispatch stub", dispatchKeyOf(r, "theme/Listy", "clear"))
    val accessorKey = dispatchKeyOf(r, "theme/Listy", "getDoubled")
    assertNotNull(
      "the clean accessor must still be stubbed — refusing one member must not cost the class",
      accessorKey,
    )
    assertTrue(
      "…and the sibling must carry its counterpart, or the stub is an orphan: $siblingKeys",
      accessorKey in siblingKeys,
    )
  }

  /**
   * The refusal-reporting seam. `couldYieldNonEmptySibling` decides whether a config refusal is worth telling the
   * user about, and its error direction is chosen for silence: a class it answers `false` for is never named. If
   * it counted a property only when the property had a backing field, a getter-only theme object (whose sibling
   * is non-empty) would be refused by an `exclude(...)` pattern and the user would be told nothing.
   */
  @Test fun `an excluded getter-only object is REPORTED, not silently dropped`() {
    val skips = mutableListOf<SkipRecord>()
    compile(
      "excluded",
      """
        package theme
        class Colors(val p: Int)
        object ExcludedTheme {
          val colors: Colors
            get() = Colors(1)
        }
      """,
      excludePatterns = listOf("theme.ExcludedTheme"),
      skipSink = skips,
    )
    assertTrue(
      "the user must be told their exclude killed a reloadable class; skips=$skips",
      skips.any { it.fqClassName == "theme.ExcludedTheme" },
    )
  }

  /**
   * The sibling's name space is flatter than the JVM's, and accessors are in it. Every copy is re-emitted
   * `PUBLIC` under `jvmNameOf`, which drops `internal`'s `$module` mangle and ignores a `@JvmName` on an ordinary
   * function. So two members the frontend accepts (their real JVM signatures differ) can collapse onto one sibling
   * name+desc. Left alone that is a duplicate method, i.e. `CONFLICTING_JVM_DECLARATIONS` raised in a backend
   * phase after this extension returns, on a class the user never wrote; and it is also one dispatch key for two
   * bodies, so the ordinary function's stub could silently run the accessor's body.
   *
   * `splittableFunctionsOf` keeps the first claimant and leaves the rest native.
   */
  @Test fun `two members that collide on the sibling name space do not both get copied`() {
    for ((dir, src) in listOf(
      "collide-internal" to """
        package theme
        class Foo {
          internal fun getLabel(): String = "a"
          val label: String
            get() = "b"
        }
      """,
      "collide-jvmname" to """
        package theme
        class Foo {
          @JvmName("somethingElse") fun getLabel(): String = "a"
          val label: String
            get() = "b"
        }
      """,
    )) {
      val r = compile(dir, src)
      val keys = methodsOf(r, "theme/Foo_INTERP").map { it.name + it.desc }
      assertEquals(
        "$dir: the sibling must not carry a duplicate method — that is a backend " +
          "CONFLICTING_JVM_DECLARATIONS on a synthetic class. Got $keys",
        keys.distinct().size,
        keys.size,
      )
      // ...and the rewrite side must agree, or the loser is an orphan stub.
      val siblingKeys = keys.toSet()
      for (m in methodsOf(r, "theme/Foo")) {
        val key = dispatchKeyOf(r, "theme/Foo", m.name) ?: continue
        assertTrue("$dir: orphan stub ${m.name} keyed '$key' vs $siblingKeys", key in siblingKeys)
      }
    }
  }

  /**
   * The `+ only` half of making `wouldTripViewReceiverSubtype` see accessors. A per-class verdict would let an
   * accessor carrying the hazard refuse everything the class owns, including ordinary methods that reload. The
   * canonical shape is real Android (`class Sub : ExternalBase() { val x get() = super.thing() }`), so the
   * accessor is refused and the class is kept.
   *
   * `java.util.ArrayList` is the external super here for the same reason as the test above: it is genuinely
   * classpath-resident, where a user-source "ExternalLike" is not.
   */
  @Test fun `an accessor hazard refuses the ACCESSOR, not the whole class`() {
    val skips = mutableListOf<SkipRecord>()
    val r = compile(
      "accessoronly",
      """
        package theme
        class Listy : java.util.ArrayList<String>() {
          val doubled: Int
            get() = super.size * 2
          fun ordinary(): Int = 42
        }
      """,
      skipSink = skips,
    )
    assertEquals(
      "the class must NOT be refused — only its accessor is; skips=$skips",
      emptyList<String>(),
      skips.filter { it.fqClassName == "theme.Listy" }.map { it.reasonCode.code },
    )
    val sibling = methodsOf(r, "theme/Listy_INTERP").map { it.name }.toSet()
    assertTrue("the ordinary method must still reload: $sibling", "ordinary" in sibling)
    assertTrue("…and the hazardous accessor must not be copied: $sibling", "getDoubled" !in sibling)
    assertNull("…nor stubbed", dispatchKeyOf(r, "theme/Listy", "getDoubled"))
  }

  /**
   * No sibling method may be a dispatch stub. A duplicate enumeration would cause exactly that: visiting an
   * accessor twice stashes the stub over the original in `originalBodies`, so the sibling copy becomes a copy of
   * the stub and calls itself (`StackOverflowError` at first paint, which `VerifyComposableSiblingTask` also fails
   * the build on: "sibling carries a DISPATCH STUB"). `splittableFunctionsOf` uses a `LinkedHashSet` and the
   * rewrite sites use `putIfAbsent`; this asserts the observable consequence rather than the mechanism.
   */
  @Test fun `no sibling method is itself a dispatch stub`() {
    val r = compile("nostub", designSystemObject)
    for (sib in r.emittedClassInternalNames().filter { it.endsWith("_INTERP") && it.startsWith("theme/") }) {
      for (m in methodsOf(r, sib)) {
        assertTrue(
          "$sib.${m.name} is a dispatch stub — the sibling must hold the ORIGINAL body",
          m.calls.none { it.endsWith("Interpreter.dispatch") },
        )
      }
    }
  }

  // ── `::privateFun`: the accessor our own copy creates ─────────────────────────────────────────
  //
  // Without a guard the module does not compile at all:
  //
  //   AssertionError: Dispatch receiver type ...DetailsViewModel_INTERP is not a subtype of ...
  //     at SyntheticAccessorGenerator.makeSimpleFunctionAccessor(SyntheticAccessorGenerator.kt:175)
  //
  // The source is three ordinary lines: `fun retry() { loadedName?.let(::fetch) }` beside a
  // `private fun fetch(name: String)`. Nothing in the original body needs an accessor; the copy is what moves
  // the reference into a class that is a sibling rather than a subclass.
  //
  // The four cases below are the boundary: of the private-access shapes, only `::privateFun` is one the backend
  // cannot lower. The last case is the guard on the guard: a broader "any private member access" rule would
  // refuse `TokenTheme` above and lose coverage of shapes that work.

  @Test fun `a callable reference to a PRIVATE fun keeps its holder native instead of crashing the backend`() {
    val r = compile(
      "privatefunref",
      """
        package vm
        class DetailsViewModel {
          private var loadedName: String? = null
          fun retry() { loadedName?.let(::fetch) }
          private fun fetch(name: String) { loadedName = name }
        }
      """,
    )
    // What matters most is that `compile` returned at all: without the guard this throws
    // `BackendException: Backend Internal error` and there is no bytecode to assert on.
    val sibling = methodsOf(r, "vm/DetailsViewModel_INTERP").map { it.name }
    assertTrue("`retry` holds ::fetch and must stay native: $sibling", "retry" !in sibling)
  }

  @Test fun `the same reference inside an object crashes identically and is skipped identically`() {
    val r = compile(
      "privatefunrefobject",
      """
        package vm
        object Loader {
          private var last: String? = null
          fun retry() { last?.let(::fetch) }
          private fun fetch(name: String) { last = name }
        }
      """,
    )
    val sibling = methodsOf(r, "vm/Loader_INTERP").map { it.name }
    assertTrue("`retry` must stay native in an object too: $sibling", "retry" !in sibling)
  }

  @Test fun `the reference skip is symmetric - no orphan dispatch stub is left behind`() {
    // One-sided skipping would trade a compile-time crash for a runtime "method not found", which is
    // worse. rewrite-set must stay a subset of sibling-set.
    val r = compile(
      "refsymmetry",
      """
        package vm
        class Holder {
          private var n: String? = null
          fun pub() { n?.let(::priv) }
          private fun priv(s: String) { n = s }
        }
      """,
    )
    val siblingNames = methodsOf(r, "vm/Holder_INTERP").map { it.name }.toSet()
    for (m in methodsOf(r, "vm/Holder")) {
      val key = dispatchKeyOf(r, "vm/Holder", m.name) ?: continue
      assertTrue(
        "vm/Holder.${m.name} dispatches on '$key' but the sibling only carries $siblingNames",
        key.substringBefore('(') in siblingNames,
      )
    }
  }

  @Test fun `the guard does NOT widen past the callable-reference shape`() {
    // Each of these compiles and siblings without the guard and must keep doing so: calling (rather than
    // referencing) a private fun, and referencing a non-private one.
    val r = compile(
      "refboundary",
      """
        package vm
        open class Calls {
          private var n: String? = null
          fun callsPrivate(x: String) { priv(x) }
          fun refsProtected() { n?.let(::prot) }
          fun refsPublic() { n?.let(::open2) }
          private fun priv(s: String) { n = s }
          protected fun prot(s: String) { n = s }
          fun open2(s: String) { n = s }
        }
      """,
    )
    val sibling = methodsOf(r, "vm/Calls_INTERP").map { it.name }
    for (m in listOf("callsPrivate", "refsProtected", "refsPublic")) {
      assertTrue("$m was never broken and must still be siblinged: $sibling", m in sibling)
    }
  }

  // #32: the same crash through an ADAPTED reference. `collect(::onSnapshot)` passes a
  // `FlowCollector` (a `fun interface`), so the reference is SAM-converted and suspend-adapted: its symbol is a
  // local adapter and the private fun is only its `reflectionTarget`. The backend's SAM lowering folds a simple
  // adapter back into a handle on that private fun, built against the sibling's `this`.

  @Test fun `a SAM-converted adapted reference to a PRIVATE fun keeps its holder native`() {
    val r = compile(
      "samadapted",
      """
        package vm
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.launch
        fun interface Sink { fun put(v: Int) }
        fun register(s: Sink) {}
        class WarehouseOperator(private val scope: CoroutineScope, private val snapshots: Flow<Int>) {
          private var last = 0
          fun start() { scope.launch { snapshots.collect(::onSnapshot) } }
          suspend fun drain() { snapshots.collect(::onSnapshot) }
          fun coerced() { register(::count) }
          fun plain(n: Int): Int = n + last
          private fun onSnapshot(value: Int) { last = value }
          private fun count(value: Int): Int { last = value; return value }
        }
        object Registry {
          private var last = 0
          fun coerced() { register(::count) }
          private fun count(value: Int): Int { last = value; return value }
        }
      """,
    )
    val sibling = methodsOf(r, "vm/WarehouseOperator_INTERP").map { it.name }
    for (m in listOf("start", "drain", "coerced")) {
      assertTrue("`$m` holds a SAM-converted ::private reference and must stay native: $sibling", m !in sibling)
    }
    assertTrue("an unrelated method is still siblinged: $sibling", "plain" in sibling)
    val objectSibling = r.bytesOf("vm/Registry_INTERP")?.let { methodsOf(r, "vm/Registry_INTERP").map { it.name } }
    assertTrue("`Registry.coerced` must stay native too: $objectSibling", objectSibling == null || "coerced" !in objectSibling)
    for (m in methodsOf(r, "vm/WarehouseOperator")) {
      val key = dispatchKeyOf(r, "vm/WarehouseOperator", m.name) ?: continue
      assertTrue("no orphan dispatch stub: ${m.name} -> $key, sibling $sibling", key.substringBefore('(') in sibling)
    }
  }

  @Test fun `a SAM constructor around an adapted reference to a PRIVATE fun keeps its holder native`() {
    // `Clicker(::log)`: here the SAM conversion wraps the whole adapted block (adapter + reference), not the bare
    // reference the argument-position form produces. Found while reviewing the #32 fix.
    val r = compile(
      "samctor",
      """
        package vm
        fun interface Clicker { fun click(x: Int) }
        fun interface Loader { suspend fun load(x: Int) }
        class Screen {
          private fun log(x: Int): Boolean = x > 0
          private fun many(vararg x: Int) { println(x.size) }
          fun expr(): Clicker = Clicker(::log)
          fun block(): Clicker { return Clicker(::log) }
          fun local(): Clicker { val c: Clicker = Clicker(::log); return c }
          fun spread(): Clicker = Clicker(::many)
          fun suspending(): Loader = Loader(::log)
          val getter: Clicker get() = Clicker(::log)
          fun plain(n: Int): Int = n + 1
        }
      """,
    )
    val sibling = methodsOf(r, "vm/Screen_INTERP").map { it.name }
    for (m in listOf("expr", "block", "local", "spread", "suspending", "getGetter")) {
      assertTrue("`$m` builds a SAM over a ::private reference and must stay native: $sibling", m !in sibling)
    }
    assertTrue("an unrelated method is still siblinged: $sibling", "plain" in sibling)
  }

  @Test fun `an adapted reference to a private fun WITHOUT a SAM conversion is still siblinged`() {
    // The common ViewModel shape `flow.map(::toUi)` (suspend conversion), and plain function types with a
    // Unit coercion or a default argument: the adapter survives lowering with its own `Foo`-typed receiver,
    // so these always compiled and must stay hot-reloadable.
    val r = compile(
      "adaptednosam",
      """
        package vm
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.map
        fun consume(f: (Int) -> Unit) {}
        class Screen(private val source: Flow<Int>) {
          private var last = 0
          fun ui(): Flow<String> = source.map(::toUi)
          fun coerced() { consume(::count) }
          fun defaulted() { consume(::withDefault) }
          private fun toUi(v: Int): String = v.toString()
          private fun count(value: Int): Int { last = value; return value }
          private fun withDefault(value: Int, extra: Int = 0) { last = value + extra }
        }
      """,
    )
    val sibling = methodsOf(r, "vm/Screen_INTERP").map { it.name }
    for (m in listOf("ui", "coerced", "defaulted")) {
      assertTrue("$m compiles with a sibling and must keep one: $sibling", m in sibling)
    }
  }

  private companion object {
    /** `name(paramDescs)returnDesc`: what a dispatch key looks like and a param name never does. */
    val KEY_SHAPE = Regex("""^[^()\s]+\([^)]*\).+$""")
  }
}
