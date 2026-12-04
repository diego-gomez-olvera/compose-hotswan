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
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodNode

// A push that carries a file the user never edited must not re-run that file's static initializer.
//
// The canonical shape of the whole DI/init category is one line:
//
//   val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")
//
// which compiles to a file facade `…/utils/DataStoreKt` carrying `dataStore$delegate` and a
// `<clinit>` that constructs the delegate. The first push of a Gradle session carries the whole
// module, so most classes in it are byte-identical ride-alongs. If the shadow-register in
// `ClassTable.swapAndCollectComposableKeyDelta` claimed a static-init change for each of them, it
// would set [InterpretedClass.staticInitReloaded], the flag `StackInterpreter.getStatic` uses to
// serve the interpreted `<clinit>`'s second instance of whatever the initializer constructs. Reads
// of `dataStore$delegate` would then build a second androidx `DataStore` over the same file, which
// androidx refuses with `IllegalStateException: There are multiple DataStores active for the same
// file`. The same holds for `startKoin`, `WorkManager.initialize` or
// `Room.databaseBuilder(...).build()`.
//
// The overlay is therefore authoritative only where the pushed bytes are shown to differ from the
// ones this process already holds. A `<clinit>` we cannot show changed is not re-run
// ([InterpretedClass.clinitDeferredUntilArtMiss]) until an ART static read misses, which is itself
// proof that the class changed.
class RideAlongClinitNotReRunTest {

  // ─── the fixtures ──────────────────────────────────────────────────────────

  private companion object {
    const val FACADE = "com/example/DataStoreKt"
    const val DELEGATE = "dataStore\$delegate"
    const val NEW_STATIC = "lambda\$deadbeef"
    const val FACTORY = "com/example/Singletons"

    /** What ART's already-initialised copy of the facade holds. Identity matters, not the value. */
    val ART_SINGLETON: Any = Any()
  }

  /**
   * A file facade (no instance fields, only the synthetic no-op `<init>()V`, so
   * [ClassTable.isStaticContainerClass] takes it) whose `<clinit>` calls out to build the value it
   * stores. `preferencesDataStore(name = "settings")` is exactly that call, and the call is the
   * hazard: running it twice is what androidx refuses.
   *
   * [extraStatic] adds a static the ART twin does not declare, modelling Compose's
   * `ComposableSingletons$<File>Kt.lambda$<durable key>` moving under an ordinary edit.
   */
  private fun facadeBytes(
    factoryMethod: String = "build",
    extraStatic: Boolean = false,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, FACADE, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, DELEGATE, "Ljava/lang/Object;", null, null).visitEnd()
    if (extraStatic) {
      cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, NEW_STATIC, "Ljava/lang/Object;", null, null).visitEnd()
    }
    val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    init.visitCode()
    init.visitVarInsn(Opcodes.ALOAD, 0)
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    init.visitInsn(Opcodes.RETURN)
    init.visitMaxs(1, 1)
    init.visitEnd()
    val clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    clinit.visitCode()
    clinit.visitMethodInsn(Opcodes.INVOKESTATIC, FACTORY, factoryMethod, "()Ljava/lang/Object;", false)
    clinit.visitFieldInsn(Opcodes.PUTSTATIC, FACADE, DELEGATE, "Ljava/lang/Object;")
    if (extraStatic) {
      clinit.visitMethodInsn(Opcodes.INVOKESTATIC, FACTORY, factoryMethod, "()Ljava/lang/Object;", false)
      clinit.visitFieldInsn(Opcodes.PUTSTATIC, FACADE, NEW_STATIC, "Ljava/lang/Object;")
    }
    clinit.visitInsn(Opcodes.RETURN)
    clinit.visitMaxs(1, 0)
    clinit.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * Stands in for the DEX twin and for androidx's own "only one instance per file" rule. Every
   * `<clinit>` run costs one [builds]; the second one throws, as `FileStorage.createConnection`
   * does, so a test fails the way the app would rather than only by a count.
   */
  private open class SingletonBridge(
    private val artStatics: Map<String, Any?> = mapOf(DELEGATE to ART_SINGLETON),
  ) : StubArtBridge() {
    var builds = 0

    override fun loadArtClass(internalName: String): Class<*> = Any::class.java

    override fun invoke(
      opcode: Int,
      ownerInternalName: String,
      name: String,
      descriptor: String,
      receiver: Any?,
      args: Array<Any?>,
    ): Any? {
      if (ownerInternalName != FACTORY) return super.invoke(opcode, ownerInternalName, name, descriptor, receiver, args)
      builds += 1
      check(builds <= 1) {
        "There are multiple DataStores active for the same file: settings.preferences_pb"
      }
      return Any()
    }

    override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? =
      if (artStatics.containsKey(name)) artStatics[name] else throw NoSuchFieldError(name)
  }

  /** A host body that is exactly `GETSTATIC <owner>.<field> : <desc> ; ARETURN`. */
  private fun readStaticHost(
    owner: String,
    field: String,
    hostName: String = "com/example/RideAlongHostKt",
  ): Pair<InterpretedClass, MethodNode> {
    val m = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "read", "()Ljava/lang/Object;", null, null)
    m.maxStack = 1
    m.maxLocals = 0
    m.instructions = InsnList().apply {
      add(FieldInsnNode(Opcodes.GETSTATIC, owner, field, "Ljava/lang/Object;"))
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

  /** A table whose ART probe says "DEX-resident" (the shadow-register precondition) for everything. */
  private fun dexResidentTable(baseline: ((String) -> ByteArray?)? = null): ClassTable =
    ClassTable().apply {
      setArtClassProbe { true }
      baseline?.let { setBaselineBytesProbe(it) }
    }

  /** The registered [InterpretedClass], or a failure that names what was expected instead. */
  private fun registered(table: ClassTable, internalName: String): InterpretedClass =
    requireNotNull(table.findInterpretedClass(internalName)) {
      "$internalName must be registered by this swap — the assertions below have nothing to read otherwise"
    }

  private fun readDelegate(table: ClassTable, bridge: StubArtBridge, field: String = DELEGATE): Any? {
    val (host, method) = readStaticHost(FACADE, field)
    table.installNew(host)
    return StackInterpreter(table, bridge).interpret(host, method, emptyArray())
  }

  // ─── 1. the ride-along: no proof of an edit ⇒ no second singleton ───────────

  /**
   * A first push carries a facade the user never edited and the process has no baseline copy of
   * (`heldClassDigest` answers `null`). Registering it is fine, because a reload-added member has to
   * resolve somewhere, but claiming its static initializer changed is not: re-running that
   * initializer is what builds the second `DataStore`.
   *
   * Non-vacuity: the class is registered and is in `staticInitChangedClasses` (the conservative
   * recompose signal is deliberately unchanged), so this pins the split between the two signals
   * rather than "the shadow-register stopped happening".
   */
  @Test fun `a facade we cannot show changed is registered but neither authoritative nor re-run`() {
    val table = dexResidentTable()
    val delta = table.swapAndCollectComposableKeyDelta(facadeBytes())

    assertTrue("the shadow-register itself must still happen — a reload-added member has to resolve", delta.installed)
    assertTrue(
      "the conservative recompose signal is unchanged; got ${delta.staticInitChangedClasses}",
      FACADE in delta.staticInitChangedClasses,
    )
    val ic = registered(table, FACADE)
    assertFalse(
      "with no measurement against the running copy, the overlay must NOT be declared authoritative " +
        "— that flag is what makes getStatic serve the interpreted <clinit>'s second singleton",
      ic.staticInitReloaded,
    )
    assertTrue("and its <clinit> must be deferred, not scheduled", ic.clinitDeferredUntilArtMiss)

    val bridge = SingletonBridge()
    val read = readDelegate(table, bridge)

    assertEquals("the interpreted <clinit> must not have run at all", 0, bridge.builds)
    assertSame("the read must resolve ART's one true singleton", ART_SINGLETON, read)
  }

  /**
   * The crash, end to end. `FileStorage.createConnection` raises `IllegalStateException` the moment
   * a second `DataStore` on a file is read, so here the factory refuses every interpreter-side
   * construction, as androidx refuses one while the boot instance is live. The reload must complete
   * and the read must resolve, because nothing was re-initialised.
   *
   * Non-vacuity: this test fails by throwing androidx's own error text rather than by an assertion.
   * Setting `staticInitReloaded` on a ride-along, or dropping the deferral, makes it raise
   * `There are multiple DataStores active for the same file`.
   */
  @Test fun `a ride-along push of a process-singleton facade does not build a second one`() {
    val table = dexResidentTable()
    table.swapAndCollectComposableKeyDelta(facadeBytes())

    val bridge = object : SingletonBridge() {
      override fun invoke(
        opcode: Int,
        ownerInternalName: String,
        name: String,
        descriptor: String,
        receiver: Any?,
        args: Array<Any?>,
      ): Any? {
        builds += 1
        throw IllegalStateException(
          "There are multiple DataStores active for the same file: settings.preferences_pb. " +
            "You should either maintain your DataStore as a singleton or confirm that there is " +
            "no two DataStore's active on the same file",
        )
      }
    }

    val read = readDelegate(table, bridge)

    assertEquals("the second singleton must never be attempted", 0, bridge.builds)
    assertSame("and the app keeps the one it booted with", ART_SINGLETON, read)
  }

  /**
   * The same push seen from the other end: the process can speak for the class (it has the APK
   * baseline bytes), and they equal the pushed bytes. A ride-along is not an edit, so nothing is
   * registered at all, the same "leave it to ART" outcome as any DEX-resident class that is not
   * shadow-eligible.
   *
   * Non-vacuity: hand the probe different bytes and the next test's assertions are what fire.
   */
  @Test fun `a facade proven byte-identical to what the app holds is not registered`() {
    val bytes = facadeBytes()
    val table = dexResidentTable { name -> if (name == FACADE) bytes else null }

    val delta = table.swapAndCollectComposableKeyDelta(bytes)

    assertFalse("a byte-identical ride-along is not reloaded work", delta.installed)
    assertEquals(
      "nothing changed, so nothing may be flagged",
      emptySet<String>(),
      delta.staticInitChangedClasses,
    )
    assertNull("and no second identity may be minted", table.findInterpretedClass(FACADE))
  }

  // ─── 2. an edit still applies, singleton shape or not ──────────────────────

  /**
   * The other direction, and the one a change here is most likely to break: when the pushed bytes
   * differ from the copy this process runs, the class is registered, the overlay is authoritative
   * (the theme-token contract) and the `<clinit>` re-runs, even though this facade has the
   * process-singleton shape. Refusing on shape would be a blocklist; the discriminator is evidence
   * of an edit, not what the initializer happens to call.
   */
  @Test fun `a facade proven to differ is re-initialised even with the singleton shape`() {
    val installed = facadeBytes(factoryMethod = "buildOld")
    val pushed = facadeBytes(factoryMethod = "build")
    val table = dexResidentTable { name -> if (name == FACADE) installed else null }

    val delta = table.swapAndCollectComposableKeyDelta(pushed)

    assertTrue("a measured difference is a real reload", delta.installed)
    assertTrue("…and must be flagged; got ${delta.staticInitChangedClasses}", FACADE in delta.staticInitChangedClasses)
    val ic = registered(table, FACADE)
    assertTrue("the overlay owns the statics the user just edited", ic.staticInitReloaded)
    assertFalse("nothing to defer — we have the proof", ic.clinitDeferredUntilArtMiss)

    val bridge = SingletonBridge()
    val read = readDelegate(table, bridge)

    assertEquals("the edited initializer must run", 1, bridge.builds)
    assertFalse("and its value must win over ART's stale one", read === ART_SINGLETON)
  }

  /**
   * The deferral is a deferral, not a skip. ART cannot gain a static at reload time, so a static the
   * pushed class declares and ART does not is proof the class changed; the canonical producer is
   * `ComposableSingletons$<File>Kt.lambda$<durable key>` moving when an edit re-parents a
   * `@Composable` lambda. That miss lifts the deferral and the `<clinit>` runs then, so the new
   * static is served instead of reading back its JVM default.
   *
   * Non-vacuity: without the lift the read returns `null` (the pre-seeded default), the
   * silent-blank-lambda failure this branch exists to prevent.
   */
  @Test fun `an ART static miss lifts the deferral and runs the clinit then`() {
    val table = dexResidentTable()
    table.swapAndCollectComposableKeyDelta(facadeBytes(extraStatic = true))
    val ic = registered(table, FACADE)
    assertTrue("precondition: deferred", ic.clinitDeferredUntilArtMiss)

    // ART declares only the delegate: `lambda$deadbeef` raises NoSuchFieldError, as the real
    // ReflectionArtBridge does for a static the install-time DEX never had.
    val bridge = object : SingletonBridge() {
      override fun invoke(
        opcode: Int,
        ownerInternalName: String,
        name: String,
        descriptor: String,
        receiver: Any?,
        args: Array<Any?>,
      ): Any? {
        // Two stores in this fixture's <clinit>; androidx's one-per-file rule is not what is
        // under test here, so allow both and let `builds` do the counting.
        builds += 1
        return Any()
      }
    }
    val read = readDelegate(table, bridge, field = NEW_STATIC)

    assertEquals("the miss must have run the deferred <clinit> exactly once", 2, bridge.builds)
    assertNotNull("and the new static must be served from the overlay, not read back as null", read)
    assertFalse("the deferral is spent", ic.clinitDeferredUntilArtMiss)
  }

  // ─── 3. off ⇒ unchanged ───────────────────────────────────────────────────

  /**
   * A genuinely new class (no ART twin) is not a shadow-register at all, and its interpreted
   * `<clinit>` is the only thing that can populate its statics. It must still run on first active
   * use, unconditionally: every pure-interpreter baseline fixture takes this path, and a deferral
   * leaking into it would blank every one of them.
   */
  @Test fun `a DEX-absent brand-new class still runs its interpreted clinit`() {
    val table = ClassTable().apply { setArtClassProbe { false } }
    table.swapAndCollectComposableKeyDelta(facadeBytes())
    val ic = registered(table, FACADE)
    assertFalse("nothing was deferred on this path", ic.clinitDeferredUntilArtMiss)

    val bridge = SingletonBridge(artStatics = emptyMap())
    val read = readDelegate(table, bridge)

    assertEquals("its <clinit> is the only source of its statics", 1, bridge.builds)
    assertNotNull("so the read must serve the value it computed", read)
  }

  /**
   * The ordinary reload of an already-registered class is untouched: a `<clinit>` whose body
   * changed between two pushes still flags, still becomes authoritative, and still re-runs. The
   * theme-token reload uses this path, and it is the one `staticInitReloaded` is narrowed to, so a
   * narrowing one step too far fails here.
   */
  @Test fun `an edited clinit on an already-registered class is still authoritative`() {
    val table = ClassTable().apply { setArtClassProbe { false } }
    table.swapAndCollectComposableKeyDelta(facadeBytes(factoryMethod = "buildOld"))
    val first = registered(table, FACADE)
    assertFalse("precondition: a first install is not a reload", first.staticInitReloaded)

    val delta = table.swapAndCollectComposableKeyDelta(facadeBytes(factoryMethod = "build"))

    assertTrue("an EDITED <clinit> must flag; got ${delta.staticInitChangedClasses}", FACADE in delta.staticInitChangedClasses)
    assertTrue("…and must make the overlay authoritative", first.staticInitReloaded)

    val bridge = SingletonBridge(artStatics = emptyMap())
    readDelegate(table, bridge)
    assertEquals("the re-run the user asked for must happen", 1, bridge.builds)
  }

  /**
   * A DEX-resident class that matches no shadow carve-out is still skipped outright, with no digest
   * consulted and nothing registered. The proven-unchanged case is routed into this same branch.
   */
  @Test fun `a DEX-resident non-shadow-eligible class is still refused`() {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/example/HasField", null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC, "y", "I", null, null).visitEnd()
    cw.visitEnd()

    val table = dexResidentTable()
    val delta = table.swapAndCollectComposableKeyDelta(cw.toByteArray())

    assertFalse("unchanged: an instance-field class is not shadow-eligible", delta.installed)
    assertNull("and must not be registered", table.findInterpretedClass("com/example/HasField"))
  }
}
