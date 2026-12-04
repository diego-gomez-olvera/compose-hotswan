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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode

// A baseline, never-reloaded static of an ART-resident class must resolve to ART's instance.
//
// Model:
//   // com/example/app/navigation/LocalNavigationKt  (ART-resident baseline facade, never edited)
//   val LocalComposeNavigator = compositionLocalOf { error("No AppComposeNavigator provided!") }
//
// The interpreted `<clinit>` of that facade mints a second `compositionLocalOf` instance into
// `ic.staticFields["LocalComposeNavigator"]`, while the native
// `CompositionLocalProvider(LocalComposeNavigator provides navigator)` (in a skipped, native
// MainActivity) keys the CompositionLocalMap by ART's instance. An interpreted consumer reading the
// overlay copy misses the map, gets the error default, and `error(…)` throws inside composition,
// which live edit swallows into a silent freeze.
//
// So GETSTATIC of a baseline, never-reloaded static on an ART-resident class resolves
// `artBridge.getStaticField` (ART identity), the same instance the native provider keyed the map
// by. The interpreted `<clinit>`'s overlay write still wins for an edited-and-reloaded static val
// (the theme-token contract), gated by `ic.staticInitReloaded`, and a class absent from ART (a
// pure-interpreter fixture) keeps reading the overlay.
class BaselineStaticArtIdentityTest {

  /**
   * Stand-in for ART's canonical `compositionLocalOf` instance, the one the native
   * `CompositionLocalProvider` keys the CompositionLocalMap by.
   */
  private val artHeldInstance = Any()

  /** A different object, modelling the interpreted `<clinit>`'s second instance. */
  private val interpSecondInstance = Any()

  /**
   * Bridge whose `getStaticField` returns ART's canonical instance and whose `loadArtClass`
   * succeeds (the facade is DEX-resident), modelling
   * `com/example/app/navigation/LocalNavigationKt`.
   */
  private inner class ArtResidentFacadeBridge(
    private val artResident: Boolean = true,
  ) : StubArtBridge() {
    override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? =
      if (name == FIELD) artHeldInstance else null

    override fun loadArtClass(internalName: String): Class<*> =
      if (artResident && internalName == OWNER) {
        Any::class.java // any loadable Class: only success or failure matters to `absentFromArt`.
      } else {
        throw ClassNotFoundException(internalName)
      }
  }

  /** A facade `…Kt` carrying one reference-typed static field [FIELD]. No `<clinit>` needed. */
  private fun facadeClass(): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = OWNER
      superName = "java/lang/Object"
      fields.add(
        FieldNode(
          Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
          FIELD,
          "Ljava/lang/Object;",
          null,
          null,
        ),
      )
    }
    return InterpretedClass(cn)
  }

  /** A host method whose body is just `GETSTATIC OWNER.FIELD ; ARETURN`. */
  private fun readStaticBody(): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "test",
      "()Ljava/lang/Object;",
      null,
      null,
    )
    m.maxStack = 1
    m.maxLocals = 0
    val list = InsnList()
    list.add(FieldInsnNode(Opcodes.GETSTATIC, OWNER, FIELD, "Ljava/lang/Object;"))
    list.add(InsnNode(Opcodes.ARETURN))
    m.instructions = list
    m.tryCatchBlocks = mutableListOf()
    val host = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "com/x/ConsumerKt"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(host) to m
  }

  @Test
  fun baselineArtResidentStaticResolvesArtIdentity() {
    val facade = facadeClass()
    // The interpreted `<clinit>` already minted its second instance into the overlay.
    facade.staticFields[FIELD] = interpSecondInstance
    // Baseline registration never sets `staticInitReloaded` (it stays false).
    assertSame(
      "precondition: baseline class is not marked reload-changed",
      false,
      facade.staticInitReloaded,
    )

    val ct = ClassTable()
    ct.installNew(facade)
    val si = StackInterpreter(ct, ArtResidentFacadeBridge())

    val (host, method) = readStaticBody()
    ct.installNew(host)
    val result = si.interpret(host, method, emptyArray())

    // A baseline ART-resident `compositionLocalOf`/singleton val resolves to ART's one instance
    // (the one the native provider keyed the map by), not the overlay's second identity. `===` is
    // the whole point: `composer.consume` does identity lookups.
    assertSame(
      "GETSTATIC of a baseline ART-resident static must resolve ART's identity " +
        "(so a native CompositionLocalProvider and an interpreted .current agree)",
      artHeldInstance,
      result,
    )
    assertNotSame(
      "must NOT return the interpreter `<clinit>`'s bogus second instance",
      interpSecondInstance,
      result,
    )
  }

  @Test
  fun reloadChangedStaticValStillReturnsNewInterpValue() {
    val facade = facadeClass()
    // The reload swap re-ran the `<clinit>` (the user edited the val initializer, for example a
    // theme token), so the overlay holds the intended new value and `staticInitReloaded` is set.
    facade.staticFields[FIELD] = interpSecondInstance // here: the new reloaded value.
    facade.staticInitReloaded = true

    val ct = ClassTable()
    ct.installNew(facade)
    val si = StackInterpreter(ct, ArtResidentFacadeBridge())

    val (host, method) = readStaticBody()
    ct.installNew(host)
    val result = si.interpret(host, method, emptyArray())

    // Theme-token contract: an edited-and-reloaded static val's new overlay value wins over ART's
    // stale value. The flag flips the resolution back to the overlay.
    assertSame(
      "an edited-and-reloaded static val must keep returning the new interp overlay value",
      interpSecondInstance,
      result,
    )
    assertNotSame(
      "must NOT fall back to ART's stale pre-reload value for a reload-changed static val",
      artHeldInstance,
      result,
    )
  }

  @Test
  fun absentFromArtFixtureStaticReadsOverlayNotArt() {
    // A pure-interpreter baseline fixture (e.g. `CounterKt`) is in the baseline assets but never in
    // the DEX, so routing its GETSTATIC to ART would throw ClassNotFoundException. The
    // `absentFromArt` probe (loadArtClass fails) keeps it on the overlay path.
    val facade = facadeClass()
    facade.staticFields[FIELD] = interpSecondInstance

    val ct = ClassTable()
    ct.installNew(facade)
    // Bridge whose loadArtClass fails for OWNER, so `absentFromArt` resolves to true.
    val si = StackInterpreter(ct, ArtResidentFacadeBridge(artResident = false))

    val (host, method) = readStaticBody()
    ct.installNew(host)
    val result = si.interpret(host, method, emptyArray())

    assertSame(
      "a DEX-absent (pure-interpreter) baseline static must read its overlay value, not ART " +
        "(ART has no slot — a route there would ClassNotFoundException)",
      interpSecondInstance,
      result,
    )
  }

  // ── self-`INSTANCE` ART pin for object-shaped classes ───
  //
  // The pin does not depend on the registration path: an object-shaped class registered through
  // the plain baseline path (`installIfAbsentFromBytecode`, not the object shadow that sets
  // `suppressedSelfInstanceField`) must still pin its self `INSTANCE: L<self>;` read to ART's one
  // singleton, both before and after `staticInitReloaded = true`. An edited `val` field still
  // serves the overlay after reload, `putstatic INSTANCE` from interpreted code is swallowed, and a
  // DEX-absent (brand-new) object keeps serving its overlay INSTANCE.

  /**
   * Bridge for the object-shape suite: ART holds the one true singleton. `putStaticField` is
   * deliberately not overridden: the inherited [StubArtBridge] stub throws, so any write-through
   * to ART (the dual-identity hazard the swallow prevents) fails the test loudly.
   */
  private inner class ObjectOwnerBridge(
    private val artResident: Boolean = true,
  ) : StubArtBridge() {
    override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? =
      if (name == "INSTANCE") artHeldInstance else null

    override fun loadArtClass(internalName: String): Class<*> =
      if (artResident && internalName == OBJ_OWNER) {
        Any::class.java
      } else {
        throw ClassNotFoundException(internalName)
      }
  }

  /**
   * Object-shaped class bytes: static `INSTANCE: L<self>;` (the Kotlin `object`
   * marker) + a static reference-typed theme-token `val` field. Built as bytes
   * so registration goes through the real baseline path
   * ([ClassTable.installIfAbsentFromBytecode]).
   */
  private fun objectClassBytes(): ByteArray {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = OBJ_OWNER
      superName = "java/lang/Object"
      fields.add(
        FieldNode(
          Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
          "INSTANCE",
          "L$OBJ_OWNER;",
          null,
          null,
        ),
      )
      fields.add(
        FieldNode(
          Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
          OBJ_VAL_FIELD,
          "Ljava/lang/Object;",
          null,
          null,
        ),
      )
    }
    val cw = org.objectweb.asm.ClassWriter(0)
    cn.accept(cw)
    return cw.toByteArray()
  }

  /** Host whose body is `GETSTATIC OBJ_OWNER.[field] : [desc] ; ARETURN`. */
  private fun objectReadBody(field: String, desc: String, hostName: String): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "test", "()Ljava/lang/Object;", null, null)
    m.maxStack = 1
    m.maxLocals = 0
    val list = InsnList()
    list.add(FieldInsnNode(Opcodes.GETSTATIC, OBJ_OWNER, field, desc))
    list.add(InsnNode(Opcodes.ARETURN))
    m.instructions = list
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

  /** Host whose body is `ACONST_NULL ; PUTSTATIC OBJ_OWNER.INSTANCE ; RETURN`. */
  private fun objectWriteInstanceBody(hostName: String): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "test", "()V", null, null)
    m.maxStack = 1
    m.maxLocals = 0
    val list = InsnList()
    list.add(InsnNode(Opcodes.ACONST_NULL))
    list.add(FieldInsnNode(Opcodes.PUTSTATIC, OBJ_OWNER, "INSTANCE", "L$OBJ_OWNER;"))
    list.add(InsnNode(Opcodes.RETURN))
    m.instructions = list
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

  @Test
  fun baselineObjectSelfInstancePinsArtIdentityBeforeAndAfterClinitReload() {
    val ct = ClassTable()
    // Baseline path, not the object shadow; `suppressedSelfInstanceField` stays null.
    val ic = ct.installIfAbsentFromBytecode(objectClassBytes())
    assertNull("precondition: not the shadow path", ic.suppressedSelfInstanceField)
    // The interpreted `<clinit>` (or any overlay write) minted a second identity.
    ic.staticFields["INSTANCE"] = interpSecondInstance

    val si = StackInterpreter(ct, ObjectOwnerBridge())
    val (host, method) = objectReadBody("INSTANCE", "L$OBJ_OWNER;", "com/x/ObjConsumerA")
    ct.installNew(host)

    assertSame(
      "BEFORE reload: getstatic INSTANCE must resolve ART's one true singleton",
      artHeldInstance,
      si.interpret(host, method, emptyArray()),
    )

    // After a clinit-changed reload (`staticInitReloaded = true`) the overlay INSTANCE is a second
    // identity; the pin must hold regardless of `staticInitReloaded`.
    ic.staticInitReloaded = true
    assertSame(
      "AFTER reload: getstatic INSTANCE must STILL resolve ART's singleton, never the overlay second identity",
      artHeldInstance,
      si.interpret(host, method, emptyArray()),
    )
  }

  @Test
  fun reloadedObjectValFieldServesOverlayWhileInstanceStaysPinned() {
    val ct = ClassTable()
    val ic = ct.installIfAbsentFromBytecode(objectClassBytes())
    // Edited-and-reloaded theme-token val: the overlay holds the new value.
    val newAccent = Any()
    ic.staticFields[OBJ_VAL_FIELD] = newAccent
    ic.staticFields["INSTANCE"] = interpSecondInstance
    ic.staticInitReloaded = true

    val si = StackInterpreter(ct, ObjectOwnerBridge())
    val (valHost, valMethod) = objectReadBody(OBJ_VAL_FIELD, "Ljava/lang/Object;", "com/x/ObjConsumerB")
    ct.installNew(valHost)
    assertSame(
      "edited object val must serve the new overlay value after reload",
      newAccent,
      si.interpret(valHost, valMethod, emptyArray()),
    )

    val (instHost, instMethod) = objectReadBody("INSTANCE", "L$OBJ_OWNER;", "com/x/ObjConsumerC")
    ct.installNew(instHost)
    assertSame(
      "self-INSTANCE stays ART-pinned while sibling val fields read the overlay",
      artHeldInstance,
      si.interpret(instHost, instMethod, emptyArray()),
    )
  }

  @Test
  fun interpretedPutstaticOfSelfInstanceIsSwallowed() {
    val ct = ClassTable()
    val ic = ct.installIfAbsentFromBytecode(objectClassBytes())
    ic.staticFields["INSTANCE"] = interpSecondInstance

    val bridge = ObjectOwnerBridge()
    val si = StackInterpreter(ct, bridge)
    val (writeHost, writeMethod) = objectWriteInstanceBody("com/x/ObjWriter")
    ct.installNew(writeHost)
    // The bridge's putStaticField stub throws, so completing without an exception proves the write
    // never reached ART.
    si.interpret(writeHost, writeMethod, emptyArray())

    assertSame(
      "putstatic INSTANCE must be swallowed — the overlay slot keeps its prior value",
      interpSecondInstance,
      ic.staticFields["INSTANCE"],
    )

    val (readHost, readMethod) = objectReadBody("INSTANCE", "L$OBJ_OWNER;", "com/x/ObjConsumerD")
    ct.installNew(readHost)
    assertSame(
      "after the swallowed write, getstatic INSTANCE still resolves ART's singleton",
      artHeldInstance,
      si.interpret(readHost, readMethod, emptyArray()),
    )
  }

  @Test
  fun dexAbsentObjectStillServesOverlayInstance() {
    // A brand-new object with no ART home must keep serving its overlay INSTANCE: there is nothing
    // on ART to pin to (routing there would throw ClassNotFoundException), and its interpreted
    // `<clinit>` write is the only instance.
    val ct = ClassTable()
    val ic = ct.installIfAbsentFromBytecode(objectClassBytes())
    ic.staticFields["INSTANCE"] = interpSecondInstance

    val si = StackInterpreter(ct, ObjectOwnerBridge(artResident = false))
    val (host, method) = objectReadBody("INSTANCE", "L$OBJ_OWNER;", "com/x/ObjConsumerE")
    ct.installNew(host)

    assertSame(
      "a DEX-absent (truly-new) object must serve its overlay INSTANCE",
      interpSecondInstance,
      si.interpret(host, method, emptyArray()),
    )
  }

  // ── The `object` half of the theme-token contract ────────────────────────
  //
  // An edited top-level `val` hot-reloads (the theme-token contract above), but the same edit
  // written as
  //
  //     internal object Neon { val Cyan: Color = Color(0xFF33E7FF) }
  //
  // reads back stale on Android, because `selfInstancePinnedToArt` pins the `INSTANCE` field to
  // ART's singleton regardless of `staticInitReloaded`, and that singleton's fields were built by
  // the pre-edit `<init>`. (An iOS reload replaces the whole framework image, so iOS does not show
  // this.)
  //
  // These two tests pin the behaviour as it is, so the pinning rule and its cost are both written
  // down and neither can drift silently.

  @Test
  fun reloadedObjectInstanceStaysPinnedToArtEvenWhenItsInitializerChanged() {
    val obj = objectClass()
    // The reload re-ran the interpreted `<clinit>`, so the overlay holds a fresh singleton built
    // by the edited initializer, and the swap path set the flag.
    obj.staticFields[INSTANCE] = interpSecondInstance
    obj.staticInitReloaded = true

    val ct = ClassTable()
    ct.installNew(obj)
    val si = StackInterpreter(ct, ArtResidentObjectBridge())

    val (host, method) = readObjectInstanceBody()
    ct.installNew(host)
    val result = si.interpret(host, method, emptyArray())

    // Identity is the reason for the rule: a second singleton breaks every native call that keys
    // on the first (CompositionLocalMap lookups, `===` checks, DI graphs).
    assertSame(
      "a Kotlin object's INSTANCE stays pinned to ART's singleton across a clinit-changed reload",
      artHeldInstance,
      result,
    )
    // …and this is what that costs, stated rather than left to be discovered: the caller then reads
    // this singleton's fields, which the pre-edit initializer wrote. An edited `val` inside an
    // `object` therefore does not reach the screen until the app restarts.
    assertNotSame(
      "the freshly-initialised overlay singleton is deliberately NOT served",
      interpSecondInstance,
      result,
    )
  }

  @Test
  fun theSameEditAsATopLevelValDOESReload_soTheGapIsTheObjectWrapperAlone() {
    // The contrast that makes the gap legible: identical edit, identical flag, different container.
    val facade = facadeClass()
    facade.staticFields[FIELD] = interpSecondInstance
    facade.staticInitReloaded = true

    val ct = ClassTable()
    ct.installNew(facade)
    val si = StackInterpreter(ct, ArtResidentFacadeBridge())
    val (host, method) = readStaticBody()
    ct.installNew(host)

    assertSame(
      "a top-level val's edited value reloads — only the object wrapper does not",
      interpSecondInstance,
      si.interpret(host, method, emptyArray()),
    )
  }

  /** A Kotlin `object` shape: `public static final L<self>; INSTANCE`. */
  private fun objectClass(): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = OBJECT_OWNER
      superName = "java/lang/Object"
      fields.add(
        FieldNode(
          Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
          INSTANCE,
          "L$OBJECT_OWNER;",
          null,
          null,
        ),
      )
    }
    return InterpretedClass(cn)
  }

  /** `GETSTATIC OBJECT_OWNER.INSTANCE ; ARETURN`: what `Neon.Cyan` starts with. */
  private fun readObjectInstanceBody(): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "test",
      "()Ljava/lang/Object;",
      null,
      null,
    )
    m.maxStack = 1
    m.maxLocals = 0
    val list = InsnList()
    list.add(FieldInsnNode(Opcodes.GETSTATIC, OBJECT_OWNER, INSTANCE, "L$OBJECT_OWNER;"))
    list.add(InsnNode(Opcodes.ARETURN))
    m.instructions = list
    m.tryCatchBlocks = mutableListOf()
    val host = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      name = "com/x/ObjectConsumerKt"
      superName = "java/lang/Object"
      methods.add(m)
    }
    return InterpretedClass(host) to m
  }

  /** ART holds the one true `Neon.INSTANCE`; the class is DEX-resident. */
  private inner class ArtResidentObjectBridge : StubArtBridge() {
    override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? =
      if (name == INSTANCE) artHeldInstance else null

    override fun loadArtClass(internalName: String): Class<*> =
      if (internalName == OBJECT_OWNER) Any::class.java else throw ClassNotFoundException(internalName)
  }

  companion object {
    private const val OWNER = "com/example/app/navigation/LocalNavigationKt"
    private const val FIELD = "LocalComposeNavigator"
    private const val OBJECT_OWNER = "com/example/app/shared/details/Neon"
    private const val INSTANCE = "INSTANCE"
    private const val OBJ_OWNER = "com/x/ThemeTokens"
    private const val OBJ_VAL_FIELD = "accent"
  }
}
