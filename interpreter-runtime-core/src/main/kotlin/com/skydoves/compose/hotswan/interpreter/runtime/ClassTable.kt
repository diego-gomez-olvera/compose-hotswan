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

import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.lang.ref.SoftReference
import java.util.concurrent.ConcurrentHashMap

/**
 * The interpreter's class registry, keyed by JVM internal name (e.g. `com/skydoves/Foo`). One per
 * process. Mutations publish through `ConcurrentHashMap`, so readers see the old or the new entry,
 * never a partial one. Virtual-dispatch supertype walks belong to StackInterpreter, which falls
 * back to ART when the chain leaves interpreted classes.
 */
@InternalHotSwanApi
public class ClassTable {
  private val classes = ConcurrentHashMap<String, InterpretedClass>()

  /**
   * Answers "is this internal name already loadable on the host ART class loader?". Used by
   * [swapAndCollectComposableKeyDelta] so a pushed class that already exists in the install-time
   * DEX is not registered as an [InterpretedClass]: that would mint a second identity (a new
   * `INSTANCE` from an interpreted `<clinit>`) that ART `instanceof` checks reject. Genuinely new
   * classes fail the probe and are registered. Null means always register (tests without a host
   * class loader).
   */
  @Volatile
  private var artClassProbe: ((String) -> Boolean)? = null

  /** See [artClassProbe]. Wired once by [HotSwanRoot.dispatcherForApplication]. */
  public fun setArtClassProbe(probe: (String) -> Boolean) {
    artClassProbe = probe
  }

  /**
   * Registers a not-yet-registered class from the install-time baseline. Android registers each
   * baseline class when the app first needs it, so a baseline class nothing has used yet is absent
   * from [classes]; every read that must see it goes through [findInterpretedClass] or
   * [registeredOrBaseline]. A callback wired by the platform shell (Android:
   * `HotSwanRoot.lazyRegisterBaseline`), which keeps this class platform-neutral. Null means a
   * table miss stays a miss.
   */
  @Volatile
  private var lazyBaselineProbe: ((String) -> InterpretedClass?)? = null

  /** See [lazyBaselineProbe]. Wired once by [HotSwanRoot.dispatcherForApplication]. */
  public fun setLazyBaselineProbe(probe: (String) -> InterpretedClass?) {
    lazyBaselineProbe = probe
  }

  /**
   * The APK's own bytes for a class: the comparand for the slot-shape check. The composition's
   * slots were written by the installed APK, and [applyShapeAndMethodTable] overwrites the baseline
   * `MethodNode`s on the first reload, so comparing against the previous push would miss a
   * divergence from the second reload on. Null (desktop, tests) leaves the check inert.
   */
  @Volatile
  private var baselineBytesProbe: ((String) -> ByteArray?)? = null

  /**
   * Parsed baseline methods, once per class. Soft references: a parsed class is an order of
   * magnitude larger than its bytecode and a session's first push can carry a whole module, so
   * strong values could run the app out of memory. A cleared entry is simply re-parsed by
   * [baselineMethods].
   */
  private val baselineMethodCache = ConcurrentHashMap<String, SoftReference<Map<String, MethodNode>>>()

  /** See [baselineBytesProbe]. Wired once by [HotSwanRoot.dispatcherForApplication]. */
  public fun setBaselineBytesProbe(probe: (String) -> ByteArray?) {
    baselineBytesProbe = probe
  }

  /**
   * SHA-256 of the bytes a DEX-resident class with no baseline bytes was built from, or `null`.
   */
  @Volatile
  private var installDigestProbe: ((String) -> String?)? = null

  /** See [installDigestProbe]. Wired by the Android shell from the APK's digest index. */
  public fun setInstallDigestProbe(probe: (String) -> String?) {
    installDigestProbe = probe
  }

  /**
   * The install-time [com.skydoves.compose.hotswan.protocol.ClassCodeDigest] (digest without debug
   * information) of a DEX-resident class, or `null`. Lets a push that differs only in line numbers
   * be treated as held rather than refused.
   */
  @Volatile
  private var installedCodeDigestProbe: ((String) -> String?)? = null

  /** See [installedCodeDigestProbe]. Wired by the Android shell from the APK's code digest index. */
  public fun setInstalledCodeDigestProbe(probe: (String) -> String?) {
    installedCodeDigestProbe = probe
  }

  /**
   * The APK's methods for [internalName], keyed `name + desc`; empty when the probe is unwired, the
   * class is new, or the read fails. Never throws: a failed read leaves the slot-shape check inert
   * and is retried next time (only answers the APK gave are cached).
   */
  private fun baselineMethods(internalName: String): Map<String, MethodNode> {
    baselineMethodCache[internalName]?.get()?.let { return it }
    // A cleared reference is a miss: re-derive it. Racing threads may parse twice, which is cheaper
    // than holding a lock across an ASM parse.
    val probe = baselineBytesProbe ?: return emptyMap()
    val parsed = try {
      probe(internalName)?.let { bytes -> parseClassNode(bytes).methods.orEmpty().associateBy { it.name + it.desc } }
        ?: emptyMap()
    } catch (t: Throwable) {
      if (baselineReadFailures.add(internalName)) {
        HotLog.w(TAG, "baselineMethods($internalName) failed, the slot-shape check is inert until a read succeeds: ${t.message}")
      }
      return emptyMap()
    }
    baselineMethodCache[internalName] = SoftReference(parsed)
    return parsed
  }

  /** Classes whose baseline read failed at least once: each is logged on its first failure only. */
  private val baselineReadFailures: MutableSet<String> = ConcurrentHashMap.newKeySet()

  /**
   * For a [ShadowKind.OBJECT] shadow: internal name to its self `INSTANCE` field, so the installed
   * [InterpretedClass] keeps that field pinned to the real ART singleton. Cleared once consumed.
   */
  private val shadowSelfInstanceField = ConcurrentHashMap<String, String>()

  /**
   * The digest of the bytes this process installed for a class. Overrides the APK baseline in
   * [heldClassDigest]; without it, an undo (pushing the baseline bytes back) would be skipped as
   * already held. Cleared by [unregister] and [revertToBaseline].
   */
  private val appliedDigests = ConcurrentHashMap<String, String>()

  /**
   * Classes running a mixed body: a declined method kept its old body while the rest took the push,
   * so the class matches neither artifact and [heldClassDigest] must answer `null` (never skip a
   * re-send that would repair it). Cleared by a later clean install, [revertToBaseline] and
   * [unregister].
   */
  private val declinedBodyClasses: MutableSet<String> = ConcurrentHashMap.newKeySet()

  /**
   * Memoised SHA-256 of each APK baseline class. Strong, unlike [baselineMethodCache]: values are
   * small and bounded by the APK, and re-hashing the baseline on every first push would be costly.
   */
  private val baselineDigests = ConcurrentHashMap<String, String>()

  /**
   * SHA-256 hex of the bytes this process would use for [internalName]: the last reload it
   * installed, else the APK baseline copy; `null` when it has neither or the read fails. `null` is
   * the fail-safe answer (the pusher only skips classes it gets a digest for), so this never
   * throws. The comparand is content, never a name or timestamp.
   */
  public fun heldClassDigest(internalName: String): String? {
    // A declined method left this class holding neither artifact whole; see [declinedBodyClasses].
    if (internalName in declinedBodyClasses) return null
    appliedDigests[internalName]?.let { return it }
    baselineDigests[internalName]?.let { return it }
    val bytes = runCatching { baselineBytesProbe?.invoke(internalName) }
      .onFailure { HotLog.w(TAG, "heldClassDigest($internalName): baseline read failed: ${it.message}") }
      .getOrNull() ?: return null
    val digest = runCatching { sha256Hex(bytes) }.getOrNull() ?: return null
    baselineDigests[internalName] = digest
    return digest
  }

  /**
   * [heldClassDigest], or for a class still running from the install-time DEX, the digest of the
   * bytes the APK was built from. Evidence of sameness only: a mismatch says the bytes differ, not
   * that `<clinit>` does, so it must never license the interpreted static overlay.
   */
  public fun heldOrInstalledDigest(internalName: String): String? {
    // A reloaded class answers here with what it installed.
    heldClassDigest(internalName)?.let { return it }
    // A declined class holds neither artefact whole (see [declinedBodyClasses]), so not the APK's either.
    if (internalName in declinedBodyClasses) return null
    return runCatching { installDigestProbe?.invoke(internalName) }.getOrNull()
  }

  /**
   * Whether [classBytes] differ from the install-time DEX class only in debug information (shifted
   * line numbers). Asked only for a class no reload has installed, so the app still runs that code
   * and the push can be held rather than refused. `false` when unknown.
   */
  private fun runsInstalledCode(internalName: String, classBytes: ByteArray): Boolean {
    // A declined class holds neither artefact whole (see [declinedBodyClasses]), so not the APK's either.
    if (internalName in declinedBodyClasses) return false
    val installed = runCatching { installedCodeDigestProbe?.invoke(internalName) }.getOrNull() ?: return false
    return ClassCodeDigest.of(classBytes) == installed
  }

  /**
   * Installs a brand-new class and returns it.
   *
   * @throws IllegalStateException if [cls] is already registered; reloads must use
   *   [swapExistingFromBytecode] so `staticFields` and `clinitGuard` survive.
   */
  public fun installNew(cls: InterpretedClass): InterpretedClass {
    val prior = classes.putIfAbsent(cls.internalName, cls)
    check(prior == null) {
      "ClassTable.installNew: '${cls.internalName}' already registered. Use swapExisting* instead."
    }
    return cls
  }

  /** Parse `.class` bytes and install as new. See [installNew]. */
  public fun installNewFromBytecode(classBytes: ByteArray): InterpretedClass =
    installNew(InterpretedClass(parseClassNode(classBytes)))

  /**
   * Swaps an installed class to a new ClassNode, keeping the same [InterpretedClass] instance (so
   * in-flight frames stay valid), its static field values and its `clinitGuard`; only the method
   * table is replaced. New static fields get default values; removed ones stay in the map.
   */
  public fun swapExistingFromBytecode(classBytes: ByteArray): InterpretedClass {
    val newNode = parseClassNode(classBytes)
    val existing = checkNotNull(classes[newNode.name]) {
      "ClassTable.swapExistingFromBytecode: '${newNode.name}' not registered. Use installNew* first."
    }
    applyShapeAndMethodTable(existing, newNode)
    return existing
  }

  /**
   * Installs as new if absent, otherwise swaps preserving static state. Uses `computeIfAbsent`, so
   * concurrent reloads of the same class cannot race into [installNew]'s exception; the swap runs
   * outside it ([applyShapeAndMethodTable]).
   */
  public fun installOrSwapFromBytecode(classBytes: ByteArray): InterpretedClass {
    val newNode = parseClassNode(classBytes)
    var installed = false
    val cls = classes.computeIfAbsent(newNode.name) {
      installed = true
      InterpretedClass(newNode)
    }
    if (!installed) applyShapeAndMethodTable(cls, newNode)
    return cls
  }

  /**
   * Installs if absent but never swaps. For baseline sources ([HotSwanRoot.lazyRegisterBaseline],
   * an eager fill): a reload push may have registered the class first, and swapping it back to the
   * baseline would silently revert the user's edit.
   */
  public fun installIfAbsentFromBytecode(classBytes: ByteArray): InterpretedClass {
    val newNode = parseClassNode(classBytes)
    return classes.computeIfAbsent(newNode.name) { InterpretedClass(newNode) }
  }

  /**
   * Like [installOrSwapFromBytecode], but also returns the `@FunctionKeyMeta` keys of every
   * `@Composable` whose group structure changed (or is new); see
   * [ComposableKeyDelta.structuralKeys].
   */
  public fun swapAndCollectChangedComposableKeys(classBytes: ByteArray): List<Int> =
    swapAndCollectComposableKeyDelta(classBytes).structuralKeys

  /**
   * Result of [swapAndCollectComposableKeyDelta].
   *
   *  - [structuralKeys]: composables whose call structure ([composeStructureFingerprint]) changed
   *    or that are new; their groups are re-created.
   *  - [bodyChangedKeys]: composables whose bytecode changed at all (a superset); their bodies
   *    re-run with slots kept, so a literal edit shows without re-navigating.
   *  - [changedCacheOrdinals]: per body, the 0-based ordinals of `remember { }` calls whose
   *    initializer changed. Keyed by the `@FunctionKeyMeta` key for a restart-group composable, or
   *    by the declaring class name for any other method (e.g. a composable lambda's `invoke`);
   *    [StackInterpreter] re-initializes exactly those slots. Undecidable bodies are left out
   *    (preserving is the safe direction; see [diffCacheInitializers]).
   *  - [staticInitChangedClasses]: classes whose `<clinit>` changed or was added. A `<clinit>`-only
   *    edit leaves every composable body identical, so [HotSwanV2Server] forces a whole-tree
   *    recompose to pick up the new static values.
   */
  public data class ComposableKeyDelta(
    val structuralKeys: List<Int>,
    val bodyChangedKeys: List<Int>,
    val changedCacheOrdinals: Map<Any, Set<Int>> = emptyMap(),
    val staticInitChangedClasses: Set<String> = emptySet(),
    /**
     * Classes where a keyless method's body changed (a `lambda$N$M` helper, an inner lambda's
     * `invoke`). With no key to target, `HotSwanV2Server` forces a whole-tree restart-scope
     * recompose.
     */
    val keylessBodyChangedClasses: Set<String> = emptySet(),
    /**
     * Whether the swap took the pushed bytes. `false` only on the DEX-resident skip path, so the
     * server counts only classes actually taken. Deliberately not derived from the key sets above:
     * a changed non-composable helper produces an empty delta yet was applied.
     */
    val installed: Boolean = true,
    /**
     * Methods this swap refused (`<internalName>.<method>`), each with the remedy for its cause. A
     * refused method keeps the body that wrote its live slots instead of desyncing the slot cursor.
     * `HotSwanV2Server` reports every entry on `Messages.Ok.message`.
     */
    val declinedMethods: List<DeclinedMethod> = emptyList(),
    /**
     * `<class>.<method>` for every method whose pushed body was repaired (see
     * [alignSlotWalkToBaseline]). Applied, so logged on the device rather than reported on the
     * refusal channel the IDE shows as a partial reload.
     */
    val reconciledMethods: List<String> = emptyList(),
    /**
     * Group keys to replace rather than patch: a pushed body's data-slot walk diverged from the
     * body that wrote those slots, so `HotSwanV2Server` disposes and re-inserts these groups and
     * the new body builds its own slots. See [MethodAdmission.RebuildGroup].
     */
    val groupReplaceKeys: Set<Int> = emptySet(),
    /**
     * The Kotlin lambda classes among [keylessBodyChangedClasses] ([isKotlinLambdaClass]).
     * `EffectRestarter` uses it to restart only the effects whose body the user edited.
     */
    val changedLambdaClasses: Set<String> = emptySet(),
    /**
     * `name + desc` of every method of this class whose code this swap changed, keyed or not, ctor
     * helpers included and `<clinit>` excluded: the code tokens `HotSwanV2Server` bumps instead of
     * recomposing the whole tree ([CodeInvalidationSignal]). Compared with [sameCode], never by
     * fingerprint: a change missing here is a scope nobody re-runs.
     */
    val codeChangedMethods: Set<String> = emptySet(),
    /** `name + desc` of every method this swap added to the class (`<clinit>` excluded). */
    val codeAddedMethods: Set<String> = emptySet(),
    /** `name + desc` of every method this swap removed from the class (`<clinit>` excluded). */
    val codeRemovedMethods: Set<String> = emptySet(),
    /** True when this swap changed the class's superclass or interfaces. */
    val superTypesChanged: Boolean = false,
    /**
     * True when this swap shadow-registered a class that until now ran from the install-time DEX. Its
     * old code ran natively, so no scope ever observed its code token, and only the whole-tree pass can
     * reach the scopes that called it.
     */
    val firstInterpreted: Boolean = false,
    /**
     * With [installed] false: the class was skipped because the app already holds these exact
     * bytes. Not a refusal, so the pusher may record it as delivered instead of re-sending it every
     * reload.
     */
    val heldAlready: Boolean = false,
  )

  /**
   * Why a method was declined, and so what the user must do. The causes need opposite actions, and
   * an enum forces every renderer to handle each cause explicitly.
   */
  public enum class DeclineRemedy(
    /** The sentence the device log carries. Platform-neutral; the console rewords it per platform. */
    public val deviceLog: String,
  ) {
    /**
     * The bodies differ only because they were compiled in different modes (full versus
     * incremental); recompiling the module the way the APK was built removes the skew.
     */
    COMPILE_MODE_SKEW(
      "This is a compile-mode skew: rebuild the module non-incrementally " +
        "(delete <module>/build/kotlin) and save again.",
    ),

    /**
     * The edit changed which of its own data slots the method uses, at an ordinal the installed
     * build already wrote. Needs a rebuild and reinstall: restarting re-runs the same installed
     * build, so the next reload would decline again.
     */
    SLOT_SHAPE_CHANGE(
      "The edit genuinely changed this method's own data-slot usage, and the installed build wrote " +
        "this composition's slots — a restart re-runs that same build, so it declines again. " +
        "Rebuild and reinstall the app (on a host JVM: rebuild and relaunch it) to apply this edit.",
    ),
  }

  /** One refused method, named `<internalName>.<method>`, with the remedy its cause actually needs. */
  public data class DeclinedMethod(val method: String, val remedy: DeclineRemedy)

  /**
   * Pairs every pushed body with the running body that laid down the slots it will run against.
   *
   * `name + desc` alone is not enough: a Kotlin lambda's captures are ordered by first use, so an
   * edit can reorder them and change a lambda body's descriptor while its name and
   * `@FunctionKeyMeta` key stay the same. When the exact lookup misses, the body is joined by group
   * key, which is what the slot table is indexed by, and only when that key is unique on both
   * sides.
   *
   * Known limitation: undoing a descriptor-changing edit is not detected, because the method table
   * keeps both spellings. It is benign: the reverse direction reads past the group's slots and gets
   * `Composer.Empty`, so values are simply re-created.
   */
  private fun runningCounterparts(
    prior: InterpretedClass?,
    baseline: Map<String, MethodNode>,
    node: ClassNode,
  ): List<Pair<MethodNode, MethodNode>> {
    val pushed = node.methods.orEmpty()
    if (pushed.isEmpty()) return emptyList()
    val out = ArrayList<Pair<MethodNode, MethodNode>>(pushed.size)
    var unmatched: MutableList<MethodNode>? = null
    for (cand in pushed) {
      val exact = prior?.findDeclaredMethod(cand.name + cand.desc) ?: baseline[cand.name + cand.desc]
      if (exact != null) {
        out.add(exact to cand)
      } else {
        (unmatched ?: ArrayList<MethodNode>().also { unmatched = it }).add(cand)
      }
    }
    val leftovers = unmatched ?: return out
    // Built only when something actually missed, so an ordinary push never pays for it.
    val pool: Collection<MethodNode> = if (prior != null) {
      LinkedHashMap(baseline).apply { putAll(prior.methodTable) }.values
    } else {
      baseline.values
    }
    if (pool.isEmpty()) return out
    for (cand in leftovers) {
      out.add((runningCounterpartByKey(cand, pushed, pool) ?: continue) to cand)
    }
    return out
  }

  /**
   * Analysis shared by one reload request's previews and its swap, so [admitMethod]'s slot-walk
   * analysis runs once per method instead of up to four times.
   *
   * [admitMethod] is pure for a given (running table, baseline, pushed bytes), so answers are keyed
   * by the pushed bytes and the identity of the running method table:
   * [InterpretedClass.replaceMethodTable] always publishes a new map, so no answer outlives the
   * bodies it was computed against. `Repaired` answers are not kept (they carry a body built from
   * the asked node). Parsed preview nodes are shared up to [PREVIEW_PARSE_BUDGET_BYTES], since a
   * parsed class holds about 5.7 times its bytes.
   *
   * The switches [admitMethod] reads are not part of the key, so flipping one applies from the next
   * request.
   */
  private class ReloadAnalysis {
    private val byPush = java.util.IdentityHashMap<ByteArray, PushAnswers>()
    private val parsed = java.util.IdentityHashMap<ByteArray, ClassNode>()
    private var parsedBytes = 0
    private val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ByteArray, Boolean>())
    var computed = 0
    var reused = 0
    var parsesReused = 0
    val classes: Int get() = seen.size

    /** [classBytes] parsed for a preview: kept for the next one while the kept classes fit the budget. */
    fun previewNode(classBytes: ByteArray, parse: () -> ClassNode?): ClassNode? {
      parsed[classBytes]?.let {
        parsesReused += 1
        return it
      }
      val node = parse() ?: return null
      if (parsedBytes + classBytes.size <= PREVIEW_PARSE_BUDGET_BYTES) {
        parsed[classBytes] = node
        parsedBytes += classBytes.size
      }
      return node
    }

    /** The answers about [classBytes] that hold while [prior] runs the method table it runs now. */
    fun answersFor(prior: InterpretedClass?, classBytes: ByteArray): PushAnswers {
      seen += classBytes
      val table = prior?.methodTable
      byPush[classBytes]?.let { if (it.table === table) return it }
      return PushAnswers(table).also { byPush[classBytes] = it }
    }

    /**
     * Memory only, never correctness: once the swap has installed [classBytes] nothing asks about it
     * again, and its answers name the class's old method table, which would stay reachable until the
     * request ends.
     */
    fun release(classBytes: ByteArray) {
      byPush.remove(classBytes)
      if (parsed.remove(classBytes) != null) parsedBytes -= classBytes.size
    }

    private companion object {
      /** Covers one large file's push (a big screen file and its item lambda, about 163 KB). */
      const val PREVIEW_PARSE_BUDGET_BYTES = 512 * 1024
    }
  }

  /** What is known about one pushed class against one running method table. */
  private class PushAnswers(val table: Map<String, MethodNode>?) {
    val admissions = HashMap<String, MethodAdmission>()
    var restructures: Boolean? = null
  }

  @Volatile private var analysis: ReloadAnalysis? = null

  /**
   * Opens one request's shared analysis; [endReloadAnalysis] closes it. Kill switch:
   * `adb shell setprop debug.hotswan.shareReloadAnalysis false` (or
   * `-Dhotswan.shareReloadAnalysis=false` on a desktop JVM), read per request.
   */
  internal fun beginReloadAnalysis() {
    analysis = if (shareReloadAnalysisEnabled()) ReloadAnalysis() else null
  }

  /** Closes the request's analysis and says what it saved, or null when none was open. */
  internal fun endReloadAnalysis(): String? {
    val a = analysis ?: return null
    analysis = null
    return "reload analysis: ${a.classes} class(es) analysed, ${a.parsesReused} preview parse(s) reused, " +
      "${a.computed} admission(s) computed, ${a.reused} reused"
  }

  /** The pushed class as a preview reads it; see [ReloadAnalysis.previewNode]. */
  private fun previewNode(classBytes: ByteArray): ClassNode? {
    fun parse() = runCatching { parseClassNode(classBytes) }.getOrNull()
    val a = analysis ?: return parse()
    return a.previewNode(classBytes) { parse() }
  }

  /**
   * [admitMethod], answered once per request while an analysis is open. Only answers that compared
   * bodies are kept; the rest are cheaper to recompute.
   */
  private fun admitShared(
    prior: InterpretedClass?,
    internalName: String,
    node: ClassNode,
    method: MethodNode,
    classBytes: ByteArray,
  ): MethodAdmission {
    val a = analysis ?: return admitMethod(prior, internalName, node, method)
    if (comparedBaselineOf(internalName, method) == null) return MethodAdmission.Install
    val answers = a.answersFor(prior, classBytes)
    val member = method.name + method.desc
    answers.admissions[member]?.let {
      a.reused += 1
      return it
    }
    a.computed += 1
    return admitMethod(prior, internalName, node, method).also {
      if (it !is MethodAdmission.Repaired) answers.admissions[member] = it
    }
  }

  /** Whether any running body is re-nested by its counterpart in [node], once per request. */
  private fun restructuresShared(
    prior: InterpretedClass?,
    internalName: String,
    node: ClassNode,
    classBytes: ByteArray,
  ): Boolean {
    fun compute() = runningCounterparts(prior, baselineMethods(internalName), node)
      .any { (running, cand) -> requiresGroupReplace(running, cand) }
    val answers = analysis?.answersFor(prior, classBytes) ?: return compute()
    return answers.restructures ?: compute().also { answers.restructures = it }
  }

  private fun shareReloadAnalysisEnabled(): Boolean {
    val v = runCatching {
      val systemProperties = Class.forName("android.os.SystemProperties")
      val getMethod = systemProperties.getMethod("get", String::class.java, String::class.java)
      (getMethod.invoke(null, "debug.hotswan.shareReloadAnalysis", "true") as? String)?.lowercase() ?: "true"
    }.getOrDefault(System.getProperty("hotswan.shareReloadAnalysis", "true"))
    return v !in setOf("false", "0", "off", "no")
  }

  /**
   * The one place that decides what happens to a pushed `@Composable` body, so the preview and the
   * swap cannot drift apart.
   *
   * The deciding question is which body owns the composition's live slots: the installed APK's,
   * unless a reload in this session changed the method's slot walk, in which case that reload's
   * body. The push is compared against that body. On a divergence the group is replaced where
   * possible ([MethodAdmission.RebuildGroup]); otherwise the method is declined and keeps that
   * body. Reinstating the APK body over slots a later reload wrote would itself corrupt them.
   *
   * Reads `prior.methodTable[key]` (the body actually running, including after a decline), not
   * `findDeclaredMethod`, whose value-class fallback can answer with a different descriptor.
   *
   * Degrades to plain install-or-decline when the method has no group key ([ownGroupKeysOf]), when
   * there is no APK baseline, or with the kill switch off. A rebuild needs a source file to key it.
   * Pure for a given `(prior, baseline, pushed)`, so calling it to preview and again to swap is
   * safe.
   */
  internal fun admitMethod(
    prior: InterpretedClass?,
    internalName: String,
    node: ClassNode,
    method: MethodNode,
  ): MethodAdmission {
    val baselineM = comparedBaselineOf(internalName, method) ?: return MethodAdmission.Install
    val key = method.name + method.desc
    val keepRunning = declineKeepsRunningEnabled()
    val applied = if (keepRunning) prior?.methodTable?.get(key) else null
    // Most reloads (a literal, a colour) keep the slot walk identical, so the APK still describes
    // the live slots. Only a walk the analysis cannot prove `Aligned` means a session body owns
    // them. The fingerprint check is a cheap pre-filter for a first push of thousands of untouched
    // classes.
    val sessionOwnsSlots = applied != null &&
      methodBodyFingerprint(applied) != methodBodyFingerprint(baselineM) &&
      classifySlotWalk(baselineM, applied) !is SlotWalkVerdict.Aligned
    val live = if (sessionOwnsSlots) applied!! else baselineM
    return when (val verdict = classifySlotWalk(live, method)) {
      is SlotWalkVerdict.Reconciled -> MethodAdmission.Repaired(verdict.method, verdict.fixedSites)
      SlotWalkVerdict.Aligned, SlotWalkVerdict.NotComparable -> MethodAdmission.Install
      is SlotWalkVerdict.Divergent -> {
        // Prefer replacing the group over refusing: the new body then writes its own slots, so who
        // wrote the old ones stops mattering. A refusal can leave a whole rewrite inert behind a
        // success report. Requires proof that the key reaches the slots ([namesARecreatableGroup])
        // and a source file to key the rebuild; otherwise decline and keep the live body.
        val keys = groupReplaceKeysFor(method, live)
        if (keepRunning && !node.sourceFile.isNullOrBlank() && namesARecreatableGroup(node, method, keys)) {
          MethodAdmission.RebuildGroup(verdict.detail, keys)
        } else {
          MethodAdmission.Decline(live, sessionOwnsSlots, verdict.detail, verdict.remedy)
        }
      }
    }
  }

  /**
   * The installed build's body [admitMethod] compares [method] against, or null when it answers `Install` without
   * comparing anything: [method] opens no group of its own, or the installed build has no such method.
   */
  private fun comparedBaselineOf(internalName: String, method: MethodNode): MethodNode? =
    if (ownGroupKeysOf(method).isEmpty()) null else baselineMethods(internalName)[method.name + method.desc]

  /**
   * The source file of a pushed class that re-shapes groups or slots the running composition built
   * ([requiresGroupReplace], or a method needing [MethodAdmission.RebuildGroup]), else `null`. The
   * batch caller holds back whole files, not classes: one `.kt` compiles to several classes, and
   * holding back only some of them leaves the screen mixed. Read-only, apart from registering the
   * class's baseline ([registeredOrBaseline]).
   */
  internal fun previewRestructuredSourceFile(internalName: String, classBytes: ByteArray): String? {
    val node = previewNode(classBytes) ?: return null
    val prior = registeredOrBaseline(internalName, "preview")
    val renests = restructuresShared(prior, internalName, node, classBytes) ||
      // ...or a body whose own data slots must be rebuilt; see [admitMethod].
      node.methods.orEmpty().any { admitShared(prior, internalName, node, it, classBytes) is MethodAdmission.RebuildGroup }
    return if (renests) node.sourceFile?.takeIf { it.isNotBlank() } else null
  }

  /**
   * The group keys that must be replaced rather than patched: the scoped form of the rebuild.
   *
   * Disposing every root composition would also lose navigation state. Compose's
   * `invalidateGroupsWithKey` disposes and re-inserts only the matched groups, so the rest of the
   * app keeps its state. Keys come from:
   *  - each re-nesting method's own group key ([ownGroupKeysOf]), running and pushed;
   *  - groups such a body opens at top level that hold its whole re-shape ([enclosingGroupKeys]);
   *  - only for a re-nesting body that names no group at all (a trailing lambda keyed by its
   *    caller), every `composableLambda*` key of the class, running and pushed.
   *
   * A key destroys all state inside its group, silently, so keys are collected only against proof:
   * an unconditional whole-class scan would also reset every untouched composable in the file.
   * Empty when nothing re-nests or no key is available; the caller then rebuilds the whole
   * composition. Read-only, apart from registering the class's baseline ([registeredOrBaseline]).
   */
  internal fun previewRestructuredGroupKeys(internalName: String, classBytes: ByteArray): Set<Int> {
    val node = previewNode(classBytes) ?: return emptySet()
    val prior = registeredOrBaseline(internalName, "preview")
    val baseline = baselineMethods(internalName)
    val out = LinkedHashSet<Int>()
    var renests = false
    // A re-nesting body without its own key runs in a group its caller opened; unless it opens
    // groups holding its whole re-shape, only the whole-class scan below can reach that key.
    var unnamedRenest = false
    for ((running, cand) in runningCounterparts(prior, baseline, node)) {
      if (!requiresGroupReplace(running, cand)) continue
      renests = true
      // Both keys, in case a capture reorder made them diverge: the live group was opened by the
      // running body. [ownGroupKeysOf] also covers toolchains that emit no `@FunctionKeyMeta`.
      val own = ownGroupKeysOf(cand) + ownGroupKeysOf(running)
      if (own.isNotEmpty()) {
        out.addAll(own)
        continue
      }
      // No group of its own, but possibly groups it opens that hold the whole re-shape ([enclosingGroupKeys]): the
      // item lambda of an inlined `items {}`, whose own group is keyed by the library and shared app-wide.
      val enclosing = if (enclosingGroupKeysEnabled()) enclosingGroupKeys(running, cand, userSourceFiles(node)) else null
      if (enclosing == null) unnamedRenest = true else out.addAll(enclosing)
    }
    // Methods whose own data slots must be rebuilt; see [admitMethod]. These always name a group.
    for (m in node.methods.orEmpty()) {
      val admission = admitShared(prior, internalName, node, m, classBytes)
      if (admission is MethodAdmission.RebuildGroup) {
        renests = true
        out.addAll(admission.keys)
      }
    }
    if (!renests) return emptySet()
    if (!unnamedRenest) return out
    // The whole class, because the wrap and its lambda are compiled into different methods of the
    // same file. Both sides, because wrapping a composable lambda renames its key and the live
    // group still carries the old one. A key matching no live group is a no-op.
    for (m in node.methods.orEmpty()) {
      out.addAll(composableLambdaKeysOf(m))
      val running = prior?.findDeclaredMethod(m.name + m.desc) ?: baseline[m.name + m.desc]
      if (running != null) {
        out.addAll(composableLambdaKeysOf(running))
        out.addAll(functionKeyMetaKeysOf(running))
      }
    }
    return out
  }

  /**
   * What the server needs before a structural reload may re-run this class's other changes
   * alongside the group replace ([HotSwanV2Server.nothingLiveReplaced]). [keys] names every group
   * whose live slots a re-shaped body may have built; [provable] says each such body opens a group
   * of its own with that key on every running version (this session's and the installed build's),
   * so a slot snapshot can show the group is gone. A group-opening key is the `LDC k` before the
   * body's own `startRestartGroup` ([selfOpenedRestartGroupKey]), a lambda body's
   * `@FunctionKeyMeta` key passed to a `composableLambda*` factory, or a top-level replace group
   * holding the whole re-shape ([enclosingGroupKeys]).
   *
   * Not provable: a body whose slots sit in its caller's group, a groupless body
   * (`@NonRestartableComposable` or value-returning, matched through its callers' groups), a body
   * joined by key because its descriptor moved, and a body with no running version. Read before the
   * swap.
   */
  internal class RestructureProof(val keys: Set<Int>, val provable: Boolean)

  /** The [RestructureProof] for one pushed class. Read-only, apart from [registeredOrBaseline]. */
  internal fun previewRestructureProof(internalName: String, classBytes: ByteArray): RestructureProof {
    val node = previewNode(classBytes) ?: return RestructureProof(emptySet(), provable = false)
    val prior = registeredOrBaseline(internalName, "preview")
    val baseline = baselineMethods(internalName)
    val priorTable: Map<String, MethodNode> = prior?.methodTable.orEmpty()
    val priorFactory by lazy { priorTable.values.flatMapTo(HashSet()) { composableLambdaKeysOf(it) } }
    val baselineFactory by lazy { baseline.values.flatMapTo(HashSet()) { composableLambdaKeysOf(it) } }
    val keys = LinkedHashSet<Int>()
    var provable = true
    val userFiles by lazy { userSourceFiles(node) }
    fun prove(version: MethodNode, pushed: MethodNode, factoryKeys: () -> Set<Int>) {
      val meta = functionKeyMetaKeysOf(version)
      keys += meta
      val restart = selfOpenedRestartGroupKey(version)
      if (restart != null) {
        keys += restart
      } else if (meta.isEmpty()) {
        val enclosing = if (enclosingGroupKeysEnabled()) enclosingGroupKeys(version, pushed, userFiles) else null
        if (enclosing == null) provable = false else keys += enclosing
      } else if (!factoryKeys().containsAll(meta)) {
        provable = false
      }
    }
    fun proveEveryRunningVersion(pushed: MethodNode) {
      val member = pushed.name + pushed.desc
      val inPrior = priorTable[member]
      val inBaseline = baseline[member]
      if (inPrior == null && inBaseline == null) provable = false
      inPrior?.let { prove(it, pushed) { priorFactory } }
      inBaseline?.let { prove(it, pushed) { baselineFactory } }
    }
    for ((running, cand) in runningCounterparts(prior, baseline, node)) {
      if (!requiresGroupReplace(running, cand)) continue
      if (running.name + running.desc != cand.name + cand.desc) {
        provable = false
        continue
      }
      proveEveryRunningVersion(cand)
      keys += ownGroupKeysOf(cand)
    }
    for (m in node.methods.orEmpty()) {
      val admission = admitShared(prior, internalName, node, m, classBytes)
      if (admission !is MethodAdmission.RebuildGroup) continue
      proveEveryRunningVersion(m)
      keys += admission.keys
    }
    return RestructureProof(keys, provable)
  }

  /**
   * What [swapAndCollectComposableKeyDelta] would decline for these bytes, decided without changing
   * what runs ([registeredOrBaseline] may register the class's baseline): method `name + desc` to
   * remedy.
   *
   * A composable and the lambda classes compiled out of it are one unit, so if the parent is
   * declined its new lambdas must be withheld too; that has to be known before anything is
   * installed. Same [admitMethod] as the swap. Cheap when the class has no baseline.
   */
  internal fun previewDeclinedMethods(
    internalName: String,
    classBytes: ByteArray,
  ): Map<String, DeclineRemedy> {
    if (baselineMethods(internalName).isEmpty()) return emptyMap()
    val node = previewNode(classBytes) ?: return emptyMap()
    val prior = registeredOrBaseline(internalName, "preview")
    val out = LinkedHashMap<String, DeclineRemedy>()
    for (m in node.methods.orEmpty()) {
      val admission = admitShared(prior, internalName, node, m, classBytes)
      if (admission is MethodAdmission.Decline) out[m.name + m.desc] = admission.remedy
    }
    return out
  }

  /**
   * The subset of [previewDeclinedMethods] that keeps the installed build's body, and so the only
   * methods whose lambda classes must be reverted to the installed build too. A method that keeps a
   * body this session applied already has matching lambdas in the table.
   */
  internal fun previewMethodsRetainingBaseline(
    internalName: String,
    classBytes: ByteArray,
  ): Set<String> {
    if (baselineMethods(internalName).isEmpty()) return emptySet()
    val node = previewNode(classBytes) ?: return emptySet()
    val prior = registeredOrBaseline(internalName, "preview")
    val out = LinkedHashSet<String>()
    for (m in node.methods.orEmpty()) {
      val admission = admitShared(prior, internalName, node, m, classBytes)
      if (admission is MethodAdmission.Decline && !admission.retainedFromSession) out += m.name + m.desc
    }
    return out
  }

  /**
   * Puts this class back to exactly what the installed build holds: the class-level counterpart of
   * a decline restoring one method. Used for lambda classes whose parent was rolled back to the APK
   * body, which would otherwise construct them with mismatched captures.
   *
   * Uses `computeIfPresent`, so it never mints an identity that was not already registered. With no
   * baseline bytes (unwired probe, or a class only a reload added) the class is dropped.
   *
   * @return true when the table's view of [internalName] changed.
   */
  internal fun revertToBaseline(internalName: String): Boolean {
    // No longer running what a reload installed: fall back to the APK digest so the pusher
    // re-sends.
    appliedDigests.remove(internalName)
    // Whole again (the installed build's).
    declinedBodyClasses.remove(internalName)
    val bytes = runCatching { baselineBytesProbe?.invoke(internalName) }
      .onFailure { HotLog.w(TAG, "revertToBaseline($internalName): baseline read failed: ${it.message}") }
      .getOrNull()
    if (bytes == null) return classes.remove(internalName) != null
    val node = runCatching { parseClassNode(bytes) }.getOrNull() ?: return classes.remove(internalName) != null
    // Outside a map update ([applyShapeAndMethodTable]); only the reload thread removes or swaps classes.
    val prior = classes[internalName] ?: return false
    applyShapeAndMethodTable(prior, node)
    return true
  }

  public fun swapAndCollectComposableKeyDelta(classBytes: ByteArray): ComposableKeyDelta {
    val newNode = parseClassNode(classBytes)
    val structural = LinkedHashSet<Int>()
    val bodyChanged = LinkedHashSet<Int>()
    var shadowRegistered = false
    val changedCaches = LinkedHashMap<Any, MutableSet<Int>>()
    val staticInitChanged = LinkedHashSet<String>()
    val keylessBodyChanged = LinkedHashSet<String>()
    // Proof that this class's `<clinit>` is not the one ART ran, so the interpreted overlay owns
    // its statics ([InterpretedClass.staticInitReloaded]). Narrower than `staticInitChanged`, which
    // also carries "recompose to be safe" cases; a byte-identical ride-along must never set this.
    var clinitOverlayAuthoritative = false
    // A shadow-registered DEX class whose `<clinit>` is not proven to differ from the one ART ran.
    // See [InterpretedClass.clinitDeferredUntilArtMiss].
    var deferInterpretedClinit = false
    // Computed once; null only if hashing fails, in which case both consumers treat it as unknown.
    val pushedDigest = runCatching { sha256Hex(classBytes) }.getOrNull()
    // Refused and repaired methods. `overriddenBodies` holds what goes into the table instead of
    // the pushed body (the retained or the repaired one), keyed `name + desc`.
    val declinedMethods = LinkedHashSet<DeclinedMethod>()
    val reconciledMethods = LinkedHashSet<String>()
    // Groups to replace rather than patch; see [MethodAdmission.RebuildGroup].
    val groupReplaceKeys = LinkedHashSet<Int>()
    val overriddenBodies = LinkedHashMap<String, MethodNode>()
    // Whether any method body on this class moved; gates the lambda-class signal below.
    var anyBodyChangedOnThisClass = false
    // A baseline class nothing has used yet is not registered and would wrongly take the
    // brand-new-class path; see [registeredOrBaseline].
    val prior = registeredOrBaseline(newNode.name, "swap-diff")
    // A pushed class we never registered that ART can already load came from the install-time DEX.
    // Registering it would mint a second identity that ART `instanceof` checks reject, so it is
    // left to ART and an empty delta is returned. Exception: classes that can be shadow-registered
    // safely ([ShadowKind]), such as a file facade whose top-level `val`s live in a `<clinit>` ART
    // cannot re-run; without the shadow, editing such a `val` would never reach the screen.
    if (prior == null && artClassProbe?.invoke(newNode.name) == true) {
      // First ask what the process already holds: the first push of a session carries the whole
      // module, mostly byte-identical to what is installed. Only a proven difference counts as an
      // edit.
      val heldDigest = heldClassDigest(newNode.name)
      // Sameness may also be read off the install-time digest; difference may not (see
      // [heldOrInstalledDigest]), so `provenChanged` below keeps [heldDigest].
      val sameAs = heldOrInstalledDigest(newNode.name)
      val identical = pushedDigest != null && sameAs != null && pushedDigest == sameAs
      val debugOnly = !identical && heldDigest == null && runsInstalledCode(newNode.name, classBytes)
      val provenUnchanged = identical || debugOnly
      val provenChanged = pushedDigest != null && heldDigest != null && pushedDigest != heldDigest
      val shadowKind = when {
        // Identical to what already runs: nothing to carry across, so leave it to ART.
        provenUnchanged -> null
        isStaticContainerClass(newNode) -> ShadowKind.FACADE
        isStaticStateObjectClass(newNode) -> ShadowKind.OBJECT
        isInstanceShadowEligibleClass(newNode) -> ShadowKind.INSTANCE
        else -> null
      }
      if (shadowKind == null) {
        HotLog.i(
          TAG,
          if (debugOnly) {
            "swap skip register ${newNode.name} — differs from the installed class in debug information only " +
              "(line numbers); its code is what this app already runs"
          } else if (provenUnchanged) {
            "swap skip register ${newNode.name} — byte-identical to what this app already holds " +
              "(digest $sameAs); a ride-along is not an edit"
          } else {
            "swap skip register ${newNode.name} — already loadable on ART (DEX-resident)"
          },
        )
        return ComposableKeyDelta(
          structuralKeys = emptyList(),
          bodyChangedKeys = emptyList(),
          changedCacheOrdinals = emptyMap(),
          staticInitChangedClasses = emptySet(),
          keylessBodyChangedClasses = emptySet(),
          // Skipped on purpose; see [ComposableKeyDelta.installed].
          installed = false,
          heldAlready = provenUnchanged,
        )
      }
      // Shadow-register so a reload-added member resolves and `<init>` interception works.
      //
      // `staticInitChanged` only asks for a conservative recompose. Letting the interpreted overlay
      // own the statics ([InterpretedClass.staticInitReloaded]) needs proof the bytes differ: a
      // re-run `<clinit>` mints second instances of whatever it constructs (for example a second
      // `DataStore` over the same file, which androidx rejects).
      val hasClinit = newNode.methods?.any { it.name == "<clinit>" && it.desc == "()V" } == true
      if (hasClinit || shadowKind == ShadowKind.INSTANCE || shadowKind == ShadowKind.OBJECT) {
        staticInitChanged += newNode.name
        // ...but the overlay owns the statics only where the bytes are proven to differ.
        if (provenChanged) clinitOverlayAuthoritative = true
      }
      // Without proof of an edit, defer the interpreted `<clinit>` until an ART static read misses
      // (which proves a static ART lacks). Until then every static read goes through ART with one
      // identity, so DI and init code (`startKoin()`, `Room.databaseBuilder()`, ...) never runs
      // twice.
      if (hasClinit && !provenChanged) deferInterpretedClinit = true
      // Pin the self `INSTANCE` field to the real ART singleton so the interpreted `<clinit>` does
      // not create a second identity; this is what makes OBJECT shadows safe.
      if (shadowKind == ShadowKind.OBJECT) {
        // Non-null: isStaticStateObjectClass already required the field present.
        selfInstanceFieldName(newNode)?.let { shadowSelfInstanceField[newNode.name] = it }
      }
      shadowRegistered = true
      HotLog.i(
        TAG,
        "shadow-register ${newNode.name} — ${shadowKind.label}; " +
          (if (hasClinit) "clinit + " else "") +
          (if (shadowKind == ShadowKind.OBJECT) "self-INSTANCE pinned to ART; " else "") +
          "<init> intercept enabled",
      )
    }
    // A new or changed `<clinit>` means a static initializer changed: force a whole-tree recompose.
    // Noise-tolerant here so a pure group-key shift does not trigger one, while the `clinitGuard`
    // reset in [applyShapeAndMethodTable] stays exact so re-keyed lambda fields are repopulated.
    if (prior != null) {
      val oldClinit = prior.findDeclaredMethod("<clinit>()V")
      val newClinit = newNode.methods?.firstOrNull { it.name == "<clinit>" && it.desc == "()V" }
      if (newClinit != null && (oldClinit == null || composeNoiseTolerantFingerprint(oldClinit) != composeNoiseTolerantFingerprint(newClinit))) {
        staticInitChanged += newNode.name
        // A measured difference: the interpreted `<clinit>` holds the new values, so the overlay
        // wins.
        clinitOverlayAuthoritative = true
        HotLog.i(
          TAG,
          "swap-diff ${newNode.name}.<clinit>: " +
            (if (oldClinit == null) "ADDED" else "EDITED") +
            " → static-init changed (forces whole-tree restart-scope recompose post-reload)",
        )
      }
    }
    // ── A re-nesting edit applies; it just cannot be patched in ─────────────────────────────────
    //
    // Wrapping or unwrapping children leaves the live slot table shaped for the old nesting, and
    // re-running the new body against it mis-indexes the applier. Declining is no answer (a stale
    // screen looks like broken hot reload), so the swap always happens and the server, which saw
    // the same re-nesting via [previewRestructuredSourceFile], rebuilds instead of patching.
    val classRestructured = restructuresShared(prior, newNode.name, newNode, classBytes)
    if (classRestructured) {
      HotLog.w(
        TAG,
        "swap-diff ${newNode.name}: RE-SHAPES GROUPS/SLOTS — at least one body wraps or unwraps " +
          "children this composition already built, or now hands a callee a different \$changed " +
          "mask so the callee reads its own slots at shifted ordinals. The bodies still install; " +
          "the reload switches to " +
          "Compose's own structural path (save state -> dispose -> compose) so the new nesting is " +
          "BUILT FRESH rather than patched into a tree shaped for the old one.",
      )
    }
    // ── A memoised lambda whose body moved is a stale lambda ────────────────────────────────────
    //
    // Kotlin 2.0+ compiles a lambda to an `invokedynamic` targeting a private static method of this
    // class, and Compose memoises it in a `remember` slot keyed on the captures. Editing only the
    // body leaves the captures alone, so the slot hands back the same instance, and consumers keyed
    // on its identity (such as `LazyColumn`'s item provider) never see the edit. This set records
    // the methods whose body moved; [diffCacheInitializers] re-arms any slot that binds one,
    // minting a fresh lambda over the same captures. Noise-tolerant, so an edit elsewhere in the
    // file cannot fire it.
    //
    // First, restore the running bodies' group keys wherever only constants differ
    // ([keepGroupKeys]), so everything below compares what will actually run.
    if (prior != null && keepGroupKeysEnabled()) {
      for (m in newNode.methods) {
        if (m.name == "<clinit>") continue
        val running = prior.methodTable[m.name + m.desc] ?: continue
        val result = keepGroupKeys(running, m)
        if (result.kept > 0) {
          HotLog.i(
            TAG,
            "swap-diff ${newNode.name}.${m.name}: kept ${result.kept} Compose group key(s) of the running body " +
              "(the push differs from it only in constants, and a length change had moved them)",
          )
        } else if (result.moved > 0) {
          HotLog.i(
            TAG,
            "swap-diff ${newNode.name}.${m.name}: ${result.moved} Compose group key(s) moved and were NOT kept " +
              "(${result.refusal}); Compose replaces those groups and the state under them",
          )
        }
      }
    }
    val bodyMovedMethods: Set<String> = if (prior == null) {
      emptySet()
    } else {
      val moved = LinkedHashSet<String>()
      for (m in newNode.methods) {
        if (m.name == "<init>" || m.name == "<clinit>") continue
        val oldM = prior.findDeclaredMethod(m.name + m.desc) ?: continue
        if (composeNoiseTolerantFingerprint(oldM) != composeNoiseTolerantFingerprint(m)) {
          moved += m.name + m.desc
        }
      }
      moved
    }
    // Code-token change set ([ComposableKeyDelta.codeChangedMethods]): exact `methodTable` lookup,
    // not the mangle-tolerant one, because a token belongs to an exact name. `<clinit>` changes go
    // through [staticInitChanged] instead.
    val codeChanged: Set<String> = if (prior == null) {
      emptySet()
    } else {
      newNode.methods
        .filter { m ->
          m.name != "<clinit>" && prior.methodTable[m.name + m.desc]?.let { !sameCode(it, m) } == true
        }
        .mapTo(LinkedHashSet()) { it.name + it.desc }
    }
    // What the change set cannot carry: a method added (an override changes which body a call runs, with
    // no caller changed), a method removed (a native or generated caller may still call it), and new
    // supertypes. `HotSwanV2Server` sends such a reload through the whole-tree pass.
    val newMethodKeys = newNode.methods.mapTo(HashSet()) { it.name + it.desc }
    // Compare with what the running version declares, not the whole table: the table keeps methods
    // an earlier push dropped.
    val priorDeclared = prior?.declaredMethodKeys
    val codeAdded: Set<String> = if (priorDeclared == null) {
      emptySet()
    } else {
      newMethodKeys.filterTo(LinkedHashSet()) { it != "<clinit>()V" && it !in priorDeclared }
    }
    val codeRemoved: Set<String> = if (priorDeclared == null) {
      emptySet()
    } else {
      priorDeclared.filterTo(LinkedHashSet()) { it != "<clinit>()V" && it !in newMethodKeys }
    }
    val superTypesChanged = prior != null && InterpretedClass.effectiveShape(newNode).let { (superName, interfaces) ->
      superName != prior.superName || interfaces.toSet() != prior.interfaces.toSet()
    }
    for (m in newNode.methods) {
      val keys = functionKeyMetaKeysOf(m)
      val oldM = prior?.findDeclaredMethod(m.name + m.desc)
      // The admission runs for every body that opens its own group, with or without
      // `@FunctionKeyMeta`, so preview and swap stay in step. It compares against the body that
      // wrote the live slots; a divergent body would shift every later slot read and crash in
      // `rememberedValue()`. See [admitMethod] and [alignSlotWalkToBaseline].
      var declinedHere = false
      when (val admission = admitShared(prior, newNode.name, newNode, m, classBytes)) {
        is MethodAdmission.Repaired -> {
          reconciledMethods += "${newNode.name}.${m.name}"
          overriddenBodies[m.name + m.desc] = admission.method
          HotLog.i(
            TAG,
            "swap-diff ${newNode.name}.${m.name}: RECONCILED — ${admission.fixedSites} \$dirty " +
              "short-circuit(s) skipped a slot advance the installed APK always made. The skip " +
              "edge now runs the same Composer call with its result discarded, so the body " +
              "computes exactly what it compiled to and the cursor lands where the APK left it. " +
              "Re-analysed after the rewrite and proven to match the APK walk step for step; the " +
              "edit this method carries IS applied.",
          )
        }
        is MethodAdmission.RebuildGroup -> {
          groupReplaceKeys += admission.keys
          HotLog.w(
            TAG,
            "swap-diff ${newNode.name}.${m.name}: GROUP REPLACE — ${admission.detail}. The body that " +
              "wrote those slots is one THIS SESSION installed, not the installed build's, so " +
              "refusing would itself run a body against slots it never wrote. Installing the push " +
              "and replacing ${admission.keys.size} group key(s) instead — the group is disposed and " +
              "re-inserted, so its slots are BUILT by the new body rather than patched into a layout " +
              "meant for the old one, and the edit this method carries IS applied.",
          )
        }
        is MethodAdmission.Decline -> {
          declinedMethods += DeclinedMethod("${newNode.name}.${m.name}", admission.remedy)
          overriddenBodies[m.name + m.desc] = admission.retained
          HotLog.w(
            TAG,
            "swap-diff ${newNode.name}.${m.name}: DECLINED — ${admission.detail}. " +
              "retained=${if (admission.retainedFromSession) "session" else "apk"}; keeping the body " +
              "that wrote this composition's slots for this method; the edit it carries, if any, is " +
              "NOT applied. " + admission.remedy.deviceLog,
          )
          declinedHere = true
        }
        MethodAdmission.Install -> Unit
      }
      if (declinedHere) continue
      if (keys.isEmpty()) {
        // Not a restart-group composable, but it may hold `remember { }` slots (a composable
        // lambda's `invoke`); track their changed initializers under the class name.
        if (oldM != null) {
          val cacheDelta = diffCacheInitializers(oldM, m, newNode.name, bodyMovedMethods)
          if (cacheDelta.isNotEmpty()) {
            changedCaches.getOrPut(newNode.name) { LinkedHashSet() }.addAll(cacheDelta)
            HotLog.i(TAG, "swap-diff ${newNode.name}.${m.name}: (lambda/helper) cacheInitChanged=$cacheDelta")
          }
          // A keyless method (a `lambda$N$M` helper, an inner lambda's `invoke`) whose body changed
          // has no key to target, so flag the class for a whole-tree restart-scope recompose.
          if (m.name != "<init>" && m.name != "<clinit>") {
            // Noise-tolerant ([bodyMovedMethods]): source-information strings and lambda keys shift
            // on any earlier edit and must not flag untouched lambdas.
            if (m.name + m.desc in bodyMovedMethods) {
              keylessBodyChanged += newNode.name
              anyBodyChangedOnThisClass = true
              HotLog.i(
                TAG,
                "swap-diff ${newNode.name}.${m.name}: (keyless body) EDITED — " +
                  "forces whole-tree restart-scope recompose post-reload",
              )
            }
          }
        }
        continue
      }
      val oldStructFp = oldM?.let { composeStructureFingerprint(it) }
      val newStructFp = composeStructureFingerprint(m)
      val oldBodyFp = oldM?.let { methodBodyFingerprint(it) }
      val newBodyFp = methodBodyFingerprint(m)
      val structChanged = oldM == null || oldStructFp != newStructFp
      val bodyEdited = oldM == null || oldBodyFp != newBodyFp
      // Not gated on `bodyEdited`: an identical method can still memoise a lambda whose body moved.
      val cacheDelta: Set<Int> = if (oldM != null) {
        diffCacheInitializers(oldM, m, newNode.name, bodyMovedMethods)
      } else {
        emptySet()
      }
      HotLog.i(
        TAG,
        "swap-diff ${newNode.name}.${m.name}: keys=$keys " +
          "struct=${if (oldM == null) "absent" else oldStructFp.toString()}->$newStructFp " +
          "body=${if (bodyEdited) "EDITED" else "same"}" +
          (if (cacheDelta.isNotEmpty()) " cacheInitChanged=$cacheDelta" else "") +
          " → ${if (structChanged) "STRUCT" else if (bodyEdited) "BODY" else "same"}",
      )
      if (structChanged) structural += keys
      if (bodyEdited) bodyChanged += keys
      // Noise-tolerant, unlike `bodyEdited`: this restarts running effects, so an unrelated edit
      // elsewhere in the file must not fire it.
      if (bodyEdited &&
        (oldM == null || composeNoiseTolerantFingerprint(oldM) != composeNoiseTolerantFingerprint(m))
      ) {
        anyBodyChangedOnThisClass = true
      }
      if (cacheDelta.isNotEmpty()) {
        for (k in keys) changedCaches.getOrPut(k) { LinkedHashSet() }.addAll(cacheDelta)
      }
    }
    // A changed lambda class identifies an edited effect block; see
    // [ComposableKeyDelta.changedLambdaClasses].
    val changedLambda = if (anyBodyChangedOnThisClass && isKotlinLambdaClass(newNode)) {
      setOf(newNode.name)
    } else {
      emptySet()
    }
    // Proof-based, not `newNode.name in staticInitChanged`: see `clinitOverlayAuthoritative`. Lets
    // `StackInterpreter.getStatic` keep serving ART's identity for never-reloaded statics while an
    // edited one's overlay value wins. See [InterpretedClass.staticInitReloaded].
    val clinitReloaded = clinitOverlayAuthoritative
    var installedNew = false
    val target = classes.computeIfAbsent(newNode.name) {
      installedNew = true
      InterpretedClass(newNode).also { ic ->
        shadowSelfInstanceField.remove(newNode.name)?.let { ic.suppressedSelfInstanceField = it }
        if (clinitReloaded) ic.staticInitReloaded = true
        if (deferInterpretedClinit) ic.clinitDeferredUntilArtMiss = true
      }
    }
    if (!installedNew) {
      // Outside the map update: see [applyShapeAndMethodTable].
      applyShapeAndMethodTable(target, newNode, overriddenBodies)
      shadowSelfInstanceField.remove(newNode.name)?.let { target.suppressedSelfInstanceField = it }
      if (clinitReloaded) target.staticInitReloaded = true
    }
    analysis?.release(classBytes)
    // Record what the process now holds, so the next held-class query answers about the reload.
    // Only when nothing was declined: a declined method keeps another body, so the class is not
    // what arrived.
    if (declinedMethods.isEmpty()) {
      declinedBodyClasses.remove(newNode.name)
      pushedDigest?.let { appliedDigests[newNode.name] = it }
    } else {
      // Mixed body: matches neither artifact. See [declinedBodyClasses].
      appliedDigests.remove(newNode.name)
      declinedBodyClasses += newNode.name
    }
    return ComposableKeyDelta(
      structuralKeys = structural.toList(),
      bodyChangedKeys = bodyChanged.toList(),
      changedCacheOrdinals = changedCaches.mapValues { it.value.toSet() },
      staticInitChangedClasses = staticInitChanged.toSet(),
      keylessBodyChangedClasses = keylessBodyChanged.toSet(),
      declinedMethods = declinedMethods.toList(),
      reconciledMethods = reconciledMethods.toList(),
      groupReplaceKeys = groupReplaceKeys.toSet(),
      changedLambdaClasses = changedLambda,
      codeChangedMethods = codeChanged,
      codeAddedMethods = codeAdded,
      codeRemovedMethods = codeRemoved,
      superTypesChanged = superTypesChanged,
      firstInterpreted = shadowRegistered,
    )
  }

  /**
   * The registered class for [internalName], or null. Falls back to the lazy baseline probe, so a
   * baseline class nothing has run yet is registered on demand.
   */
  public fun findInterpretedClass(internalName: String): InterpretedClass? =
    classes[internalName] ?: lazyBaselineProbe?.invoke(internalName)

  /**
   * Snapshot of all currently registered internal names, for diagnostics only. A baseline class
   * nothing has used yet is not registered, so it is not listed.
   */
  public fun listInternalNames(): List<String> = classes.keys().toList()

  /**
   * True if this class is interpreter-resident: registered, or a baseline class, which this call
   * registers ([registeredOrBaseline]).
   */
  public fun isInterpreterResident(internalName: String): Boolean =
    registeredOrBaseline(internalName, "residency check") != null

  /**
   * [findInterpretedClass] for the readers that ask about the running class rather than run it: the
   * reload previews and swap, and [isInterpreterResident]. A baseline class nothing has used yet is
   * registered here, so each answers as it would with every baseline class registered, and a preview
   * sees the same running class as the swap after it. Registering one stays read-only in effect: it
   * holds the installed build's bytes, which the app already runs. An unreadable asset degrades to
   * null rather than aborting the request.
   */
  private fun registeredOrBaseline(internalName: String, purpose: String): InterpretedClass? =
    classes[internalName] ?: runCatching { lazyBaselineProbe?.invoke(internalName) }
      .onFailure { HotLog.w(TAG, "lazyRegisterBaseline($internalName) failed during $purpose: ${it.message}") }
      .getOrNull()

  /**
   * Drops a class, e.g. when the user removes a top-level declaration. A class the installed build
   * holds comes back from the baseline the next time something needs it ([findInterpretedClass]):
   * the code a rewritten method runs as compiled when its class is missing, and what
   * [heldClassDigest] reports.
   */
  public fun unregister(internalName: String) {
    classes.remove(internalName)
    // Not held at all any more, so no digest either.
    appliedDigests.remove(internalName)
    declinedBodyClasses.remove(internalName)
  }

  /** Number of registered classes. */
  public val size: Int get() = classes.size

  internal companion object {
    private const val TAG: String = "HotSwanV2"
    private const val ACC_STATIC = 0x0008

    /**
     * The digest both ends of the held-class query use. Must match the host's
     * `EmittedClassFingerprint.hash` exactly (SHA-256, lowercase hex, untruncated): a mismatch
     * fails silently, as every class then looks unheld.
     */
    internal fun sha256Hex(bytes: ByteArray): String {
      val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
      val out = StringBuilder(digest.size * 2)
      for (b in digest) {
        val v = b.toInt() and 0xFF
        out.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
      }
      return out.toString()
    }

    private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()
    private const val FUNCTION_KEY_META_DESC = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"

    private fun parseClassNode(classBytes: ByteArray): ClassNode = ClassNode().also {
      ClassReader(classBytes).accept(it, ClassReader.SKIP_FRAMES)
    }

    /**
     * How a DEX-resident class that is being re-pushed may be shadow-registered: facades reuse the
     * `<clinit>` + `staticFields` overlay; instance shadows get `<init>` intercepted so reloaded
     * field initializers land on the ART instance.
     */
    internal enum class ShadowKind(val label: String) {
      FACADE("facade (static container)"),
      INSTANCE("instance shadow"),

      /**
       * A Kotlin `object` whose state is entirely static and whose instance methods are trivial
       * static-field getters ([isStaticStateObjectClass]). Safe to shadow like a facade because its
       * self `INSTANCE` write is suppressed ([InterpretedClass.suppressedSelfInstanceField]), so
       * `INSTANCE` keeps resolving to the ART singleton. Needed so a reload-added `val` on such an
       * `object` resolves instead of throwing `NoSuchMethodError`.
       */
      OBJECT("static-state object shadow"),
    }

    /**
     * True for a plain instance class (`Object` superclass, not an `object` singleton, not a
     * facade) that is safe to shadow-register for `<init>` interception
     * ([StackInterpreter.invokeWithReceiver]). The intercept runs the interpreted `<init>` on an
     * Unsafe-allocated ART instance and treats `Object.<init>` as a no-op; a richer superclass
     * would need its whole `<init>` chain interpreted. Singletons are excluded because re-running
     * their `<clinit>` would create a second `INSTANCE`.
     */
    internal fun isInstanceShadowEligibleClass(node: ClassNode): Boolean {
      if (node.superName != "java/lang/Object") return false
      // Reject pure facades; the caller routes those through the FACADE branch.
      if (isStaticContainerClass(node)) return false
      // Reject Kotlin `object` singletons. The diagnostic shape: a static final field
      // named `INSTANCE` whose descriptor is `L<self>;`.
      val selfDesc = "L${node.name};"
      val isObjectSingleton = node.fields?.any {
        (it.access and ACC_STATIC) != 0 &&
          it.name == "INSTANCE" &&
          it.desc == selfDesc
      } == true
      if (isObjectSingleton) return false
      // Must declare at least one non-static `<init>` (i.e., be instance-creating).
      val hasInstanceCtor = node.methods?.any {
        it.name == "<init>" && (it.access and ACC_STATIC) == 0
      } == true
      return hasInstanceCtor
    }

    /**
     * True for a static container: no instance fields, and no instance methods besides the implicit
     * `<init>()V`. Typically a Kotlin file facade (`FooKt`), which is never instantiated or used in
     * `instanceof`, so shadow-registering it cannot disturb ART identity.
     */
    internal fun isStaticContainerClass(node: ClassNode): Boolean {
      val hasInstanceField = node.fields?.any { (it.access and ACC_STATIC) == 0 } == true
      if (hasInstanceField) return false
      val methods = node.methods ?: return true
      for (m in methods) {
        if ((m.access and ACC_STATIC) != 0) continue
        // The synthetic implicit `<init>()V` is the only allowed instance method.
        if (m.name == "<init>" && m.desc == "()V") continue
        return false
      }
      return true
    }

    /** The static field every Kotlin `object` carries: `INSTANCE: L<self>;`. */
    internal fun selfInstanceFieldName(node: ClassNode): String? {
      val selfDesc = "L${node.name};"
      return node.fields?.firstOrNull {
        (it.access and ACC_STATIC) != 0 && it.name == "INSTANCE" && it.desc == selfDesc
      }?.name
    }

    /**
     * True for a Kotlin `object` whose observable state is entirely static and whose every instance
     * method is a trivial static-field getter (or the no-op `<init>()V`), e.g. a theme-token
     * holder:
     * ```
     * object ThemeColors {
     *   val Violet = Color(0xFF7A3CFF)   // -> private static final long Violet
     * }
     * ```
     * The receiver is never observed, so it behaves like a facade and can be shadow-registered
     * provided the self `INSTANCE` write is suppressed. Rejects instance fields, any other instance
     * method, and classes without a self `INSTANCE` field.
     */
    internal fun isStaticStateObjectClass(node: ClassNode): Boolean {
      if (node.fields?.any { (it.access and ACC_STATIC) == 0 } == true) return false
      if (selfInstanceFieldName(node) == null) return false
      val methods = node.methods ?: return false
      for (m in methods) {
        if ((m.access and ACC_STATIC) != 0) continue
        if (m.name == "<init>" && m.desc == "()V" && isNoOpObjectCtor(m)) continue
        if (m.name == "<init>") return false
        if (!isTrivialStaticAccessor(m)) return false
      }
      return true
    }

    /** `ALOAD 0; INVOKESPECIAL java/lang/Object.<init>()V; RETURN` (metadata insns ignored). */
    private fun isNoOpObjectCtor(m: MethodNode): Boolean {
      var sawSuper = false
      var insn = m.instructions?.first
      while (insn != null) {
        when (insn) {
          is LabelNode, is LineNumberNode -> {}
          is VarInsnNode -> if (insn.opcode != Opcodes.ALOAD || insn.`var` != 0) return false
          is MethodInsnNode -> {
            if (sawSuper) return false
            if (insn.opcode != Opcodes.INVOKESPECIAL || insn.owner != "java/lang/Object" ||
              insn.name != "<init>" || insn.desc != "()V"
            ) {
              return false
            }
            sawSuper = true
          }
          is InsnNode -> if (insn.opcode != Opcodes.RETURN) return false
          else -> return false
        }
        insn = insn.next
      }
      return sawSuper
    }

    /**
     * True when [m] only reads static state and returns it: `GETSTATIC`s, constant pushes,
     * `DUP`/`POP`/`NOP` and one return. No `this` access, field writes, calls, allocation or
     * branches.
     */
    private fun isTrivialStaticAccessor(m: MethodNode): Boolean {
      var sawReturn = false
      var insn = m.instructions?.first
      while (insn != null) {
        when (insn) {
          is LabelNode, is LineNumberNode -> {}
          is FieldInsnNode -> if (insn.opcode != Opcodes.GETSTATIC) return false
          is MethodInsnNode -> return false
          is TypeInsnNode -> return false
          is VarInsnNode -> return false // no `this`/local access in a static-field accessor
          is InsnNode -> {
            when (insn.opcode) {
              Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN,
              Opcodes.DRETURN, Opcodes.ARETURN, Opcodes.RETURN,
              -> sawReturn = true
              Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1,
              Opcodes.ICONST_2, Opcodes.ICONST_3, Opcodes.ICONST_4,
              Opcodes.ICONST_5, Opcodes.LCONST_0, Opcodes.LCONST_1,
              Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2,
              Opcodes.DCONST_0, Opcodes.DCONST_1, Opcodes.ACONST_NULL,
              Opcodes.DUP, Opcodes.POP, Opcodes.NOP,
              -> {}
              else -> return false // any compute/array/throw/monitor op
            }
          }
          else -> return false // jump, ldc-via-other, frame with branch, etc.
        }
        insn = insn.next
      }
      return sawReturn
    }

    /**
     * The keys that name this body's own group: `@FunctionKeyMeta` if present, else the key it
     * passes to its own `startRestartGroup`. Compose 1.9.0+ no longer writes the annotation, and
     * without the bytecode fallback every keyed check (including the slot-walk guard in
     * [admitMethod]) would skip those bodies. The same `LDC` also proves to
     * [namesARecreatableGroup] that the group can be rebuilt.
     */
    private fun ownGroupKeysOf(m: MethodNode): List<Int> =
      functionKeyMetaKeysOf(m).ifEmpty { listOfNotNull(selfOpenedRestartGroupKey(m)) }

    /**
     * The `LDC k` that [m] passes to its own `startRestartGroup(k)`, or `null` when it opens none,
     * opens several, or the key is not an `LDC` (the shape [opensGroupWithKey] recognises). Restart
     * groups only: other group kinds are child groups this body does not own. Ambiguity answers
     * `null` because this key licenses disposing a live group.
     */
    private fun selfOpenedRestartGroupKey(m: MethodNode): Int? {
      val arr = m.instructions?.toArray() ?: return null
      var found: Int? = null
      for ((i, insn) in arr.withIndex()) {
        if (insn !is MethodInsnNode || insn.name != "startRestartGroup") continue
        if (insn.owner != COMPOSER_INTERNAL_NAME && !insn.owner.endsWith("/Composer")) continue
        val keyIdx = realInsnIndexBefore(arr, i - 1)
        val key = (arr.getOrNull(keyIdx) as? LdcInsnNode)?.cst as? Int ?: return null
        if (found != null && found != key) return null
        found = key
      }
      return found
    }

    /**
     * The groups a body with no key of its own opens at its top level, when they contain its whole
     * re-shape. Such a body is typically a lambda inlined into a library function
     * (`itemsIndexed { }`), running in a group keyed by the library and shared app-wide, so that
     * key must never be replaced.
     *
     * The keys are offered only when everything the body writes outside those groups (the
     * `$changed` prologue's slots and calls with their mask constants) is identical in both bodies,
     * so every difference lies inside the replaced groups. Null when a top-level group is not an
     * `LDC`-keyed replace group, when its `sourceInformation` names no file in [userFiles] (a
     * library's inline code opened it), when the groups cannot be balanced, or when neither body
     * opens one.
     */
    internal fun enclosingGroupKeys(running: MethodNode, pushed: MethodNode, userFiles: Set<String>): Set<Int>? {
      val a = topLevelLayout(running, userFiles) ?: return null
      val b = topLevelLayout(pushed, userFiles) ?: return null
      if (a.loose != b.loose) return null
      return LinkedHashSet(a.keys).apply { addAll(b.keys) }.takeIf { it.isNotEmpty() }
    }

    /**
     * The source files the user's code in [node] was written in: its `SourceFile`, except for a
     * class the inliner regenerated from a library's inline function (`...$$inlined$...`), whose
     * `SourceFile` is the library's; there the user's file is read from the SMAP. Empty when
     * neither can be read.
     */
    internal fun userSourceFiles(node: ClassNode): Set<String> {
      val top = node.name.substringBefore('$').removeSuffix("_INTERP")
      val out = LinkedHashSet<String>()
      val lines = node.sourceDebug?.lines().orEmpty()
      var i = lines.indexOf("*F") + 1
      while (i in 1 until lines.size && !lines[i].startsWith("*")) {
        val entry = lines[i]
        val withPath = entry.startsWith("+ ")
        val file = entry.removePrefix("+ ").substringAfter(' ', "")
        val path = if (withPath) lines.getOrNull(i + 1) else null
        if (file.isNotEmpty() && path != null && path.substringBefore('$').removeSuffix("_INTERP") == top) out += file
        i += if (withPath) 2 else 1
      }
      if (out.isEmpty() && "\$\$inlined\$" !in node.name) node.sourceFile?.takeIf { it.isNotBlank() }?.let { out += it }
      return out
    }

    /** The keys of the groups a body opens at its top level, and what it writes outside them ([loose]), in order. */
    private class TopLevelLayout(val keys: List<Int>, val loose: List<String>)

    /** The `sourceInformation` string the Compose compiler writes right after the group start at [start], or null. */
    private fun sourceInformationAfter(arr: Array<org.objectweb.asm.tree.AbstractInsnNode>, start: Int): String? {
      for (j in start + 1 until arr.size) {
        val insn = arr[j] as? MethodInsnNode ?: continue
        if (insn.name != "sourceInformation") return null
        return (arr.getOrNull(realInsnIndexBefore(arr, j - 1)) as? LdcInsnNode)?.cst as? String
      }
      return null
    }

    private fun topLevelLayout(m: MethodNode, userFiles: Set<String>): TopLevelLayout? {
      val arr = m.instructions?.toArray() ?: return null
      val keys = ArrayList<Int>()
      val loose = ArrayList<String>()
      var depth = 0
      for ((i, insn) in arr.withIndex()) {
        if (insn !is MethodInsnNode) continue
        val onComposer = insn.owner == COMPOSER_INTERNAL_NAME || insn.owner.endsWith("/Composer")
        when {
          onComposer && insn.name in GROUP_OPEN_CALLS -> {
            if (depth == 0) {
              if (insn.name != "startReplaceGroup" && insn.name != "startReplaceableGroup") return null
              keys += (arr.getOrNull(realInsnIndexBefore(arr, i - 1)) as? LdcInsnNode)?.cst as? Int ?: return null
              val info = sourceInformationAfter(arr, i) ?: return null
              if (userFiles.none { info.contains(":$it#") }) return null
            }
            depth++
          }
          onComposer && insn.name in GROUP_CLOSE_CALLS -> if (--depth < 0) return null
          depth > 0 -> Unit
          onComposer && insn.name in SLOT_CURSOR_CALLS -> loose += insn.name
          isComposerShapedDescriptor(insn.desc) ->
            loose += insn.owner + "." + insn.name + insn.desc + trailingIntMaskConstants(insn)
        }
      }
      return if (depth == 0) TopLevelLayout(keys, loose) else null
    }

    /** `@androidx.compose.runtime.internal.FunctionKeyMeta(key=…)` values on [m] (binary-retention → `invisibleAnnotations`; check both). */
    private fun functionKeyMetaKeysOf(m: MethodNode): List<Int> {
      val anns = (m.visibleAnnotations ?: emptyList()) + (m.invisibleAnnotations ?: emptyList())
      val out = ArrayList<Int>()
      for (a in anns) {
        if (a.desc != FUNCTION_KEY_META_DESC) continue
        val values = a.values ?: continue
        var i = 0
        while (i + 1 < values.size) {
          if (values[i] == "key") (values[i + 1] as? Int)?.let { out.add(it) }
          i += 2
        }
      }
      return out
    }

    /** Composer calls whose *count* in a method body tracks the group/slot structure of the @Composable. */
    private val STRUCTURE_MARKER_CALLS = setOf(
      "sourceInformationMarkerStart", "sourceInformationMarkerEnd", "sourceInformation",
      "startReplaceGroup", "startReplaceableGroup", "endReplaceGroup", "endReplaceableGroup",
      "startMovableGroup", "endMovableGroup", "startReusableGroup", "endReusableGroup",
      "startDefaults", "endDefaults", "cache", "rememberedValue", "updateRememberedValue",
      "skipToGroupEnd", "skipCurrentGroup", "deactivateToEndGroup",
    )

    /**
     * `Composer.changed*`: the `$changed`-bitmask prologue, not group structure. How many of these
     * the compiler emits depends on how parameter stability resolved in that compilation (an
     * incremental compile emits an extra `changed(Object)`), not on the source, so counting them
     * would mark untouched methods structurally changed and re-create their groups. Excluding them
     * cannot hide a real structural edit: they move no group, and a changed parameter list changes
     * the descriptor. [methodBodyFingerprint] still hashes them.
     */
    private val PARAM_COMPARISON_CALLS = setOf("changed", "changedInstance")

    /**
     * Every `Composer` call that moves the slot or group cursor (checked against Compose 1.11
     * `LinkComposer`): each `changed` overload, `changedInstance`, `rememberedValue` and
     * `updateRememberedValue` consume a slot; the `start*` calls, `buildContext` and
     * `insertMovableContent` move it too. `sourceInformation*`, `consume`, `joinKey` and
     * `shouldExecute` do not. `cache` is inline and appears as its `rememberedValue()`.
     */
    private val SLOT_CURSOR_CALLS = setOf(
      "changed", "changedInstance", "rememberedValue", "updateRememberedValue",
      "startRestartGroup", "startProvider", "startProviders", "buildContext", "insertMovableContent",
      "startReplaceGroup", "startReplaceableGroup", "startMovableGroup", "startReusableGroup",
      "startDefaults", "startNode",
    )

    /**
     * The ordered [SLOT_CURSOR_CALLS] a method makes, owner-guarded to `Composer` (a user function
     * may be called `changed`). Unlike the fingerprints, it reflects how far the body walks the
     * slot table.
     */
    internal fun slotCursorCallSequence(m: MethodNode): List<String> {
      val out = ArrayList<String>()
      val it = m.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn is org.objectweb.asm.tree.MethodInsnNode &&
          insn.name in SLOT_CURSOR_CALLS &&
          (insn.owner == COMPOSER_INTERNAL_NAME || insn.owner.endsWith("/Composer"))
        ) {
          out.add(insn.name)
        }
      }
      return out
    }

    /**
     * True when [baseline] and [pushed] differ only in the `$changed` prologue (the `changed` calls
     * right after `startRestartGroup`). That difference comes from the compile mode, never from a
     * source edit, which always changes the tail; so declining on it cannot withhold a real
     * structural edit.
     */
    internal fun isParamPrologueSkewOnly(baseline: List<String>, pushed: List<String>): Boolean {
      if (baseline == pushed) return false
      fun tail(seq: List<String>): List<String> {
        var i = 0
        if (i < seq.size && seq[i] == "startRestartGroup") i++
        while (i < seq.size && seq[i] in PARAM_COMPARISON_CALLS) i++
        return seq.subList(i, seq.size)
      }
      // A composable whose body never opens a restart group has no prologue to skew; requiring the
      // marker keeps the rule from silently swallowing an arbitrary leading-call difference.
      if (baseline.firstOrNull() != "startRestartGroup" || pushed.firstOrNull() != "startRestartGroup") return false
      return tail(baseline) == tail(pushed)
    }

    // ------------------------------------------------------------------------------------------
    // Slot-walk model: whether a slot-cursor call runs, not just whether it is written down.
    //
    // The compile-mode skew has two bytecode shapes:
    //  - Shape P (`$changed` prologue): `if (mask) changedInstance(p) else changed(p)`. Exactly one
    //    arm runs, so the cursor advances once, as in a full compile. Harmless.
    //  - Shape M (a `remember` key in the body): `dirtyFastPath || changedInstance(p)`. On the fast
    //    path the call is skipped and one slot fewer is consumed than the APK did, so the next
    //    `rememberedValue()` reads the wrong slot.
    // The flat call list sees shape P and misses shape M, hence this control-flow model.
    // ------------------------------------------------------------------------------------------

    /** Analysing a body this large is not worth a reload's latency; degrade to "not analysable". */
    private const val SLOT_WALK_MAX_INSNS = 20_000

    /**
     * One `Composer` slot-cursor call site, and whether control can get from the previous cursor
     * site to the next one without executing it.
     *
     * Anchored at the neighbouring site, not method entry: Compose's own
     * `if (shouldExecute(...)) ... else skipToGroupEnd()` would make every call look conditional.
     * Early exits and exception edges are not skips, since no later slot read happens after them;
     * the skip targets are later cursor sites and group-end calls only.
     */
    internal class SlotSite(val index: Int, val insn: MethodInsnNode, val unconditional: Boolean) {
      val name: String get() = insn.name
    }

    /**
     * Reaching one of these after a skipped cursor advance closes the group with the wrong slot
     * count, so they anchor the last walk step.
     */
    private val GROUP_END_CALLS = setOf(
      "endRestartGroup", "endReplaceGroup", "endReplaceableGroup", "endMovableGroup",
      "endReusableGroup", "endDefaults", "endNode", "endProvider", "endProviders", "endGroup",
    )

    /**
     * The instruction-index CFG of [m] over normal control flow, plus a reachability query. `null`
     * when the body cannot be analysed (empty, too large, or using `JSR`/`RET`); callers then
     * degrade.
     */
    private class SlotCfg(
      val arr: Array<org.objectweb.asm.tree.AbstractInsnNode>,
      val succ: Array<IntArray>,
      val indexOf: Map<org.objectweb.asm.tree.AbstractInsnNode, Int>,
    ) {
      /** Can control reach [to] from [from] without leaving the method? Used for mutual exclusion. */
      fun reaches(from: Int, to: Int): Boolean = reachesAny(from, intArrayOf(), setOf(to))

      /**
       * Starting after [from] (or at instruction 0 when negative), can control reach any of
       * [targets] without executing any of [avoid]? This is the skip test.
       */
      fun reachesAny(
        from: Int,
        avoid: IntArray,
        targets: Set<Int>,
        suppressedEdges: Set<Long> = emptySet(),
      ): Boolean {
        if (targets.isEmpty()) return false
        val seen = BooleanArray(arr.size)
        val stack = ArrayDeque<Int>()
        fun push(j: Int) {
          if (!seen[j] && j !in avoid.asIterable()) {
            seen[j] = true
            stack.addLast(j)
          }
        }
        fun expand(i: Int) {
          for (j in succ[i]) if (edge(i, j) !in suppressedEdges) push(j)
        }
        if (from < 0) push(0) else expand(from)
        while (stack.isNotEmpty()) {
          val i = stack.removeLast()
          if (i in targets) return true
          expand(i)
        }
        return false
      }

      companion object {
        fun edge(from: Int, to: Int): Long = (from.toLong() shl 32) or (to.toLong() and 0xFFFFFFFFL)
      }
    }

    private fun buildSlotCfg(m: MethodNode): SlotCfg? {
      val n = m.instructions.size()
      if (n == 0 || n > SLOT_WALK_MAX_INSNS) return null
      val arr = m.instructions.toArray()
      val idx = HashMap<org.objectweb.asm.tree.AbstractInsnNode, Int>(n * 2)
      for (i in 0 until n) idx[arr[i]] = i
      val succ = arrayOfNulls<IntArray>(n)
      var hasExit = false
      for (i in 0 until n) {
        val a = arr[i]
        val op = a.opcode
        succ[i] = when {
          op == Opcodes.JSR || op == Opcodes.RET -> return null
          op in Opcodes.IRETURN..Opcodes.RETURN || op == Opcodes.ATHROW -> {
            hasExit = true
            IntArray(0)
          }
          op == Opcodes.GOTO -> intArrayOf(idx[(a as org.objectweb.asm.tree.JumpInsnNode).label] ?: return null)
          a is org.objectweb.asm.tree.TableSwitchInsnNode ->
            (a.labels.map { idx[it] ?: return null } + (idx[a.dflt] ?: return null)).toIntArray()
          a is org.objectweb.asm.tree.LookupSwitchInsnNode ->
            (a.labels.map { idx[it] ?: return null } + (idx[a.dflt] ?: return null)).toIntArray()
          a is org.objectweb.asm.tree.JumpInsnNode ->
            intArrayOf(idx[a.label] ?: return null, if (i + 1 < n) i + 1 else return null)
          i + 1 < n -> intArrayOf(i + 1)
          else -> IntArray(0)
        }
      }
      if (!hasExit) return null
      @Suppress("UNCHECKED_CAST")
      return SlotCfg(arr, succ as Array<IntArray>, idx)
    }

    private fun isComposerSlotCall(a: org.objectweb.asm.tree.AbstractInsnNode): Boolean =
      a is MethodInsnNode && a.name in SLOT_CURSOR_CALLS &&
        (a.owner == COMPOSER_INTERNAL_NAME || a.owner.endsWith("/Composer"))

    /** Every [SLOT_CURSOR_CALLS] site in [m], in instruction order, each tagged unconditional-or-not. */
    internal fun slotCursorCallSites(m: MethodNode): List<SlotSite>? =
      buildSlotCfg(m)?.let { sitesOf(it) }

    private fun cursorCallIndices(cfg: SlotCfg): List<Int> =
      cfg.arr.indices.filter { isComposerSlotCall(cfg.arr[it]) }

    /** Later cursor sites plus every group-end call after [after]: the anchors a skip must miss. */
    private fun skipTargetsAfter(cfg: SlotCfg, after: Int): Set<Int> {
      val out = HashSet<Int>()
      for (i in (after + 1) until cfg.arr.size) {
        val a = cfg.arr[i]
        if (a !is MethodInsnNode) continue
        if (a.owner != COMPOSER_INTERNAL_NAME && !a.owner.endsWith("/Composer")) continue
        if (a.name in SLOT_CURSOR_CALLS || a.name in GROUP_END_CALLS) out.add(i)
      }
      return out
    }

    private fun sitesOf(cfg: SlotCfg): List<SlotSite> {
      val idxs = cursorCallIndices(cfg)
      return idxs.mapIndexed { k, i ->
        val prev = if (k == 0) -1 else idxs[k - 1]
        val skippable = cfg.reachesAny(prev, intArrayOf(i), skipTargetsAfter(cfg, i))
        SlotSite(i, cfg.arr[i] as MethodInsnNode, !skippable)
      }
    }

    /**
     * One cursor advance. [names] holds every call that can perform it: one name normally, or both
     * arms of a shape-P diamond. [unconditional] says whether every normal path advances here.
     */
    internal class WalkStep(
      val names: Set<String>,
      val unconditional: Boolean,
      val sites: List<SlotSite>,
    )

    /**
     * The slot walk of [m]: [slotCursorCallSites] with each shape-P diamond folded into one
     * advance. A pair folds only when both are `changed`/`changedInstance`, adjacent, mutually
     * unreachable, and load the same argument; the folded step is unconditional only if no path
     * avoids both arms.
     */
    internal fun slotWalk(m: MethodNode): List<WalkStep>? {
      val cfg = buildSlotCfg(m) ?: return null
      val sites = sitesOf(cfg)
      fun sameArgLoad(x: SlotSite, y: SlotSite): Boolean {
        val px = cfg.arr.getOrNull(x.index - 1)
        val py = cfg.arr.getOrNull(y.index - 1)
        if (px == null || py == null || px.opcode != py.opcode) return false
        return when {
          px is VarInsnNode && py is VarInsnNode -> px.`var` == py.`var`
          px is FieldInsnNode && py is FieldInsnNode -> px.owner == py.owner && px.name == py.name
          else -> false
        }
      }
      val out = ArrayList<WalkStep>()
      var i = 0
      while (i < sites.size) {
        val group = ArrayList<SlotSite>()
        group.add(sites[i])
        if (sites[i].name in PARAM_COMPARISON_CALLS && !sites[i].unconditional) {
          var j = i + 1
          while (j < sites.size) {
            val n = sites[j]
            val ok = n.name in PARAM_COMPARISON_CALLS && !n.unconditional &&
              group.all { !cfg.reaches(it.index, n.index) && !cfg.reaches(n.index, it.index) && sameArgLoad(it, n) }
            if (!ok) break
            group.add(n)
            j++
          }
        }
        if (group.size > 1) {
          val prev = if (i == 0) -1 else sites[i - 1].index
          val skippable = cfg.reachesAny(
            prev,
            group.map { it.index }.toIntArray(),
            skipTargetsAfter(cfg, group.maxOf { it.index }),
          )
          out.add(WalkStep(group.map { it.name }.toSet(), !skippable, group.toList()))
        } else {
          out.add(WalkStep(setOf(sites[i].name), sites[i].unconditional, listOf(sites[i])))
        }
        i += group.size
      }
      return out
    }

    /**
     * The calls that consume this group's own data slots. `start*` calls open child groups whose
     * slots live in the child's range (`SlotReader` restores the cursor at `endGroup()`, and
     * Compose reconciles child groups by key), so adding a child group is harmless. These four are
     * positional with no key: inserting one before a `rememberedValue()` shifts every later slot in
     * the group.
     */
    private val DATA_SLOT_CALLS = setOf("changed", "changedInstance", "rememberedValue", "updateRememberedValue")

    /**
     * Groupless `@Composable` callees that consume the caller's data slots, with their slot counts.
     *
     * A composable that opens no group of its own reads and writes slots of the group its caller is
     * in, and a call to one is invisible to the `Composer`-only scan. Without this table, inserting
     * a `LaunchedEffect` ahead of a composable-lambda argument displaces the lambda's slot
     * unnoticed.
     *
     * To add an entry, measure the shipped runtime artifact (`javap -p -c`):
     *  1. It must be a real `INVOKESTATIC` at the call site; inline composables (`remember`,
     *     `rememberCoroutineScope`) are already visible and must not be listed.
     *  2. Its body must open no group (`composableLambda` uses `startMovableGroup`, so it is
     *     excluded).
     *  3. Count slots, not calls: a `rememberedValue` + `updateRememberedValue` pair is one slot.
     *  4. It must be a leaf, or its count must include its groupless callees. `produceState` and
     *     `collectAsState` call `LaunchedEffect` and are left out until measured per overload.
     *  5. Key on the call site's owner class (a multifile class's facade, not its part).
     *
     * An imperfect table cannot invent a divergence: it applies to both bodies, so only a call
     * whose count differs between them, i.e. one the edit added or removed, can matter.
     */
    private val CALLER_SLOT_CONSUMERS: Map<String, Int> = mapOf(
      // Emitted at every non-inline composable-lambda argument: one slot, no group.
      "androidx/compose/runtime/internal/ComposableLambdaKt#rememberComposableLambda" +
        "(IZLjava/lang/Object;Landroidx/compose/runtime/Composer;I)" +
        "Landroidx/compose/runtime/internal/ComposableLambda;" to 1,
      "androidx/compose/runtime/internal/ComposableLambdaN_jvmKt#rememberComposableLambdaN" +
        "(IZILjava/lang/Object;Landroidx/compose/runtime/Composer;I)" +
        "Landroidx/compose/runtime/internal/ComposableLambdaN;" to 1,
      // `changed(key…)` once per key, then `remember { LaunchedEffectImpl(…) }`.
      "androidx/compose/runtime/EffectsKt#LaunchedEffect" +
        "(Ljava/lang/Object;Lkotlin/jvm/functions/Function2;Landroidx/compose/runtime/Composer;I)V" to 2,
      "androidx/compose/runtime/EffectsKt#LaunchedEffect" +
        "(Ljava/lang/Object;Ljava/lang/Object;Lkotlin/jvm/functions/Function2;" +
        "Landroidx/compose/runtime/Composer;I)V" to 3,
      "androidx/compose/runtime/EffectsKt#LaunchedEffect" +
        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Lkotlin/jvm/functions/Function2;" +
        "Landroidx/compose/runtime/Composer;I)V" to 4,
      // The vararg form compares the array with one `changed`, not one per element.
      "androidx/compose/runtime/EffectsKt#LaunchedEffect" +
        "([Ljava/lang/Object;Lkotlin/jvm/functions/Function2;Landroidx/compose/runtime/Composer;I)V" to 2,
      // `changed(key…)` once per key, then `remember { DisposableEffectImpl(…) }`.
      "androidx/compose/runtime/EffectsKt#DisposableEffect" +
        "(Ljava/lang/Object;Lkotlin/jvm/functions/Function1;Landroidx/compose/runtime/Composer;I)V" to 2,
      "androidx/compose/runtime/EffectsKt#DisposableEffect" +
        "(Ljava/lang/Object;Ljava/lang/Object;Lkotlin/jvm/functions/Function1;" +
        "Landroidx/compose/runtime/Composer;I)V" to 3,
      "androidx/compose/runtime/EffectsKt#DisposableEffect" +
        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Lkotlin/jvm/functions/Function1;" +
        "Landroidx/compose/runtime/Composer;I)V" to 4,
      "androidx/compose/runtime/EffectsKt#DisposableEffect" +
        "([Ljava/lang/Object;Lkotlin/jvm/functions/Function1;Landroidx/compose/runtime/Composer;I)V" to 2,
      // `remember { mutableStateOf(newValue) }`: one slot.
      "androidx/compose/runtime/SnapshotStateKt#rememberUpdatedState" +
        "(Ljava/lang/Object;Landroidx/compose/runtime/Composer;I)Landroidx/compose/runtime/State;" to 1,
    )

    /** How many of the current group's data slots [insn] consumes, or 0. See [CALLER_SLOT_CONSUMERS]. */
    private fun callerSlotsConsumedBy(insn: org.objectweb.asm.tree.AbstractInsnNode): Int {
      if (insn !is MethodInsnNode || insn.opcode != Opcodes.INVOKESTATIC) return 0
      return CALLER_SLOT_CONSUMERS[insn.owner + "#" + insn.name + insn.desc] ?: 0
    }

    /**
     * Kill switch for caller-slot accounting (detection here and the resulting `RebuildGroup`):
     * `adb shell setprop debug.hotswan.callerSlotAccounting false`, or
     * `-Dhotswan.callerSlotAccounting=false` on a desktop JVM. Read at every admission.
     */
    private fun callerSlotAccountingEnabled(): Boolean {
      val v = runCatching {
        val systemProperties = Class.forName("android.os.SystemProperties")
        val getMethod = systemProperties.getMethod("get", String::class.java, String::class.java)
        (getMethod.invoke(null, "debug.hotswan.callerSlotAccounting", "true") as? String)?.lowercase() ?: "true"
      }.getOrDefault(System.getProperty("hotswan.callerSlotAccounting", "true"))
      return v !in setOf("false", "0", "off", "no")
    }

    /**
     * [slotWalk]'s own data-slot steps merged in instruction order with the slots
     * [CALLER_SLOT_CONSUMERS] callees consume. Each consumer step is named after its callee, so a
     * slot the APK wrote via `rememberComposableLambda` and one the push reads via
     * `rememberedValue` show up as a mismatch.
     */
    private fun dataSlotWalk(m: MethodNode, walk: List<WalkStep>): List<Set<String>> {
      val steps = ArrayList<Pair<Int, Set<String>>>()
      for (step in walk) {
        if (step.names.all { it in DATA_SLOT_CALLS }) {
          steps += (step.sites.minOfOrNull { it.index } ?: 0) to step.names
        }
      }
      if (callerSlotAccountingEnabled()) {
        val arr = m.instructions?.toArray().orEmpty()
        for ((i, insn) in arr.withIndex()) {
          val slots = callerSlotsConsumedBy(insn)
          if (slots <= 0) continue
          val name = (insn as MethodInsnNode).name
          repeat(slots) { steps += i to setOf(name) }
        }
      }
      // Stable, so the repeated steps of one consumer keep their order among themselves and land
      // between the `Composer` sites that bracket the call.
      return steps.sortedBy { it.first }.map { it.second }
    }

    /**
     * The first shared ordinal where the two data-slot walks name different calls, or `-1`. A pure
     * prefix is safe: extra trailing reads get `Composer.Empty` (as on a first composition) and
     * missing ones are never read.
     */
    private fun firstDataSlotMismatch(baseline: List<Set<String>>, pushed: List<Set<String>>): Int {
      for (i in 0 until minOf(baseline.size, pushed.size)) {
        if (baseline[i].intersect(pushed[i]).isEmpty()) return i
      }
      return -1
    }

    /** The outcome of comparing a pushed body's slot walk against the installed APK's. */
    internal sealed class SlotWalkVerdict {
      /**
       * The bodies advance the cursor identically (a shape-P diamond counts as one advance). Apply
       * the pushed body unchanged.
       */
      object Aligned : SlotWalkVerdict()

      /** The walks are not comparable (unanalysable body, or a genuinely different shape). */
      object NotComparable : SlotWalkVerdict()

      /** [method] is a repaired copy of the pushed body, re-analysed and proven to walk like the APK's. */
      class Reconciled(val method: MethodNode, val fixedSites: Int) : SlotWalkVerdict()

      /**
       * A divergence this cannot repair; the caller declines the method. [remedy] is per cause: a
       * real change to the method's own data slots cannot be fixed by recompiling. See
       * [DeclineRemedy].
       */
      class Divergent(
        val detail: String,
        val remedy: DeclineRemedy = DeclineRemedy.COMPILE_MODE_SKEW,
      ) : SlotWalkVerdict()
    }

    /** Deep copy, so a reconciliation that fails verification can simply be dropped. */
    private fun copyMethod(m: MethodNode): MethodNode {
      val c = MethodNode(
        Opcodes.ASM9,
        m.access,
        m.name,
        m.desc,
        m.signature,
        m.exceptions?.toTypedArray(),
      )
      m.accept(c)
      return c
    }

    /** Index of the nearest real opcode at or before [from], skipping labels / line numbers / frames. */
    private fun realInsnIndexBefore(arr: Array<org.objectweb.asm.tree.AbstractInsnNode>, from: Int): Int {
      var i = from
      while (i >= 0) {
        if (arr[i].opcode >= 0) return i
        i--
      }
      return -1
    }

    /** A load with no side effect and no dependence on the operand stack, so it is safe to replay. */
    private fun isReplayableLoad(a: org.objectweb.asm.tree.AbstractInsnNode?): Boolean = when {
      a == null -> false
      a is VarInsnNode -> a.opcode in Opcodes.ILOAD..Opcodes.ALOAD
      a is FieldInsnNode -> a.opcode == Opcodes.GETSTATIC
      a.opcode == Opcodes.ACONST_NULL -> true
      else -> false
    }

    /**
     * Reconciles a pushed body's slot walk to the APK's, or refuses.
     *
     * A pushed body may only run against slots whose cursor it advances exactly as the body that
     * wrote them did. Matching walks are applied untouched. When the only difference is shape-M
     * short circuits, each skipping branch is routed through a copy of the same call with its
     * result discarded: the body computes the same values and the cursor now always advances, as in
     * the APK. The repair is applied to a copy and re-analysed, and must match the APK step for
     * step or the method is declined. Anything else is declined.
     */
    internal fun alignSlotWalkToBaseline(baseline: MethodNode, pushed: MethodNode): SlotWalkVerdict {
      val bw = slotWalk(baseline) ?: return SlotWalkVerdict.NotComparable
      val pw = slotWalk(pushed) ?: return SlotWalkVerdict.NotComparable
      // Checked first because it is the only check that proves harm: both walks analysed cleanly
      // and the push will read a slot the APK wrote for a different call. Reporting it as
      // NotComparable would hand it to the prologue fallback, which never fires on a tail
      // difference.
      val bd = dataSlotWalk(baseline, bw)
      val pd = dataSlotWalk(pushed, pw)
      val dataMismatch = firstDataSlotMismatch(bd, pd)
      if (dataMismatch >= 0) {
        val b = bd[dataMismatch].joinToString("/")
        val p = pd[dataMismatch].joinToString("/")
        return SlotWalkVerdict.Divergent(
          "the pushed body's own data-slot walk diverges from the installed APK's at slot " +
            "$dataMismatch (APK: $b, push: $p). A group's own data slots are purely positional — " +
            "Compose cannot re-key them — so every later rememberedValue() in this body would read " +
            "a slot the APK wrote for a different call and the CHECKCAST on it would throw",
          DeclineRemedy.SLOT_SHAPE_CHANGE,
        )
      }
      if (bw.size != pw.size) return SlotWalkVerdict.NotComparable
      for (k in bw.indices) {
        if (bw[k].names.intersect(pw[k].names).isEmpty()) return SlotWalkVerdict.NotComparable
      }
      val toFix = ArrayList<Int>()
      for (k in bw.indices) {
        val b = bw[k]
        val p = pw[k]
        if (b.unconditional == p.unconditional) continue
        if (!b.unconditional) {
          return SlotWalkVerdict.Divergent(
            "step $k (${p.names.joinToString("/")}) advances the cursor on every path in the push but " +
              "not in the APK — the push would consume a slot the APK did not",
          )
        }
        val site = p.sites.singleOrNull()
        if (site == null || site.name !in PARAM_COMPARISON_CALLS || site.insn.desc != OBJECT_PREDICATE_DESC) {
          return SlotWalkVerdict.Divergent(
            "step $k (${p.names.joinToString("/")}) is unconditional in the APK and guarded in the " +
              "push, and is not a repairable \$dirty short circuit",
          )
        }
        toFix.add(k)
      }
      if (toFix.isEmpty()) return SlotWalkVerdict.Aligned

      val copy = copyMethod(pushed)
      var repaired = 0
      for (k in toFix) {
        // Re-derive the walk on the copy each round: an earlier repair shifts instruction indices.
        val cw = slotWalk(copy) ?: return SlotWalkVerdict.Divergent("the repaired body stopped being analysable")
        if (cw.size != bw.size) return SlotWalkVerdict.Divergent("a repair changed the number of slot-walk steps")
        val site = cw[k].sites.singleOrNull()
          ?: return SlotWalkVerdict.Divergent("step $k is no longer a single site after an earlier repair")
        if (site.unconditional) continue
        if (!repairShortCircuitedSlotCall(copy, site)) {
          return SlotWalkVerdict.Divergent(
            "step $k (${site.name}) is guarded by no single identifiable branch, so the cursor advance " +
              "cannot be restored without changing what the body computes",
          )
        }
        repaired++
      }
      // Verify: the rewritten body must now match the APK's walk step for step.
      val fw = slotWalk(copy) ?: return SlotWalkVerdict.Divergent("the repaired body stopped being analysable")
      if (fw.size != bw.size) return SlotWalkVerdict.Divergent("the repaired walk has a different number of steps")
      for (k in bw.indices) {
        if (fw[k].unconditional != bw[k].unconditional || fw[k].names.intersect(bw[k].names).isEmpty()) {
          return SlotWalkVerdict.Divergent("the repaired walk still diverges from the APK at step $k")
        }
      }
      return SlotWalkVerdict.Reconciled(copy, repaired)
    }

    /**
     * Kill switch for [enclosingGroupKeys]:
     * `adb shell setprop debug.hotswan.enclosingGroupKeys false` (or
     * `-Dhotswan.enclosingGroupKeys=false` on a desktop JVM), read per reload.
     */
    internal fun enclosingGroupKeysEnabled(): Boolean {
      val v = runCatching {
        val systemProperties = Class.forName("android.os.SystemProperties")
        val getMethod = systemProperties.getMethod("get", String::class.java, String::class.java)
        (getMethod.invoke(null, "debug.hotswan.enclosingGroupKeys", "true") as? String)?.lowercase() ?: "true"
      }.getOrDefault(System.getProperty("hotswan.enclosingGroupKeys", "true"))
      return v !in setOf("false", "0", "off", "no")
    }

    /**
     * Kill switch for "a decline keeps what is running":
     * `adb shell setprop debug.hotswan.declineKeepsRunning false` (or
     * `-Dhotswan.declineKeepsRunning=false`). Off, the APK is always the comparand, a divergence is
     * always declined and the APK body is kept. Read at every admission.
     */
    private fun declineKeepsRunningEnabled(): Boolean {
      val v = runCatching {
        val systemProperties = Class.forName("android.os.SystemProperties")
        val getMethod = systemProperties.getMethod("get", String::class.java, String::class.java)
        (getMethod.invoke(null, "debug.hotswan.declineKeepsRunning", "true") as? String)?.lowercase() ?: "true"
      }.getOrDefault(System.getProperty("hotswan.declineKeepsRunning", "true"))
      return v !in setOf("false", "0", "off", "no")
    }

    /** The `Composer` calls that open a group, i.e. the ones whose `key` argument names one. */
    private val GROUP_START_CALLS = setOf(
      "startRestartGroup",
      "startReplaceGroup",
      "startReplaceableGroup",
      "startMovableGroup",
      "startReusableGroup",
    )

    /**
     * Whether [keys] name a group that a rebuild would re-create, so replacing it makes the new
     * body write its own data slots from scratch. True when the body opens the group itself
     * (`LDC k` into a [GROUP_START_CALLS] call) or the class passes `k` to a `composableLambda*`
     * factory, whose `invoke` opens it. A `@NonRestartableComposable` body opens no group, so its
     * slots belong to its caller and replacing its key would reach nothing; it is declined instead.
     */
    private fun namesARecreatableGroup(node: ClassNode, method: MethodNode, keys: Set<Int>): Boolean {
      if (keys.isEmpty()) return false
      if (opensGroupWithKey(method, keys)) return true
      return node.methods.orEmpty().any { m -> composableLambdaKeysOf(m).any { it in keys } }
    }

    /** True when [m] itself pushes one of [keys] straight into a [GROUP_START_CALLS] call. */
    private fun opensGroupWithKey(m: MethodNode, keys: Set<Int>): Boolean {
      val arr = m.instructions?.toArray() ?: return false
      for ((i, insn) in arr.withIndex()) {
        val cst = (insn as? LdcInsnNode)?.cst
        if (cst !is Int || cst !in keys) continue
        // The call follows its key argument; anything in between is a `startMovableGroup` data key.
        var j = i + 1
        var budget = 8
        while (j < arr.size && budget-- > 0) {
          val a = arr[j]
          if (a is MethodInsnNode) {
            if (a.name in GROUP_START_CALLS &&
              (a.owner == COMPOSER_INTERNAL_NAME || a.owner.endsWith("/Composer"))
            ) {
              return true
            }
            break
          }
          j++
        }
      }
      return false
    }

    /**
     * Group keys identifying the live groups [pushed] re-shapes. Both sides, because a composable
     * lambda's key follows its source shape and the live group may still carry the old one.
     */
    private fun groupReplaceKeysFor(pushed: MethodNode, running: MethodNode): Set<Int> {
      val out = LinkedHashSet<Int>()
      out.addAll(ownGroupKeysOf(pushed))
      out.addAll(ownGroupKeysOf(running))
      out.addAll(composableLambdaKeysOf(pushed))
      out.addAll(composableLambdaKeysOf(running))
      return out
    }

    /**
     * What this push does with one method, produced only by [ClassTable.admitMethod] and shared by
     * every preview and the swap, so they cannot disagree.
     */
    internal sealed class MethodAdmission {
      /** Nothing to say: install the pushed body unchanged. */
      object Install : MethodAdmission()

      /** The slot-walk repair fixed the body; install [method] in place of the pushed one. */
      class Repaired(val method: MethodNode, val fixedSites: Int) : MethodAdmission()

      /**
       * Refuse. [retained] is the body that owns the live slots: the APK's ([retainedFromSession]
       * false) or the body a reload in this session applied ([retainedFromSession] true).
       */
      class Decline(
        val retained: MethodNode,
        val retainedFromSession: Boolean,
        val detail: String,
        val remedy: DeclineRemedy,
      ) : MethodAdmission()

      /**
       * Install the push and replace [keys]: the groups are re-inserted and the new body builds its
       * own slots, so the edit reaches the screen. See [namesARecreatableGroup].
       */
      class RebuildGroup(val detail: String, val keys: Set<Int>) : MethodAdmission()
    }

    /**
     * The decline decision: [alignSlotWalkToBaseline], falling back to the `$changed`-prologue rule
     * ([isParamPrologueSkewOnly]) when the walks are not comparable. Pure, so the preview and the
     * swap get the same answer.
     */
    internal fun classifySlotWalk(baseline: MethodNode, pushed: MethodNode): SlotWalkVerdict =
      when (val verdict = alignSlotWalkToBaseline(baseline, pushed)) {
        SlotWalkVerdict.NotComparable -> {
          val b = slotCursorCallSequence(baseline)
          val p = slotCursorCallSequence(pushed)
          if (isParamPrologueSkewOnly(b, p)) {
            SlotWalkVerdict.Divergent(
              "the pushed body's \$changed prologue walks the slot table differently from the " +
                "installed APK's (${b.size} → ${p.size} slot-cursor calls, same tail)",
              DeclineRemedy.COMPILE_MODE_SKEW,
            )
          } else {
            SlotWalkVerdict.NotComparable
          }
        }
        else -> verdict
      }

    /** Group-opening Composer calls: one `(` each in [groupShape]. */
    private val GROUP_OPEN_CALLS = setOf(
      "startRestartGroup", "startReplaceGroup", "startReplaceableGroup", "startMovableGroup",
      "startReusableGroup", "startDefaults", "startProvider", "startProviders", "startNode",
      "startReusableNode",
    )

    /** Group-closing Composer calls: one `)` each in [groupShape]. */
    private val GROUP_CLOSE_CALLS = setOf(
      "endRestartGroup", "endReplaceGroup", "endReplaceableGroup", "endMovableGroup",
      "endReusableGroup", "endDefaults", "endProvider", "endProviders", "endNode", "endGroup",
    )

    /**
     * The depth each `Composer` group is opened at: `[0,1]` is a group inside another, `[0,0]` two
     * siblings. Flat call lists cannot tell `(())` from `()()`, and the applier's insert indices
     * come from nesting, so nesting is what [requiresGroupReplace] compares.
     */
    internal fun groupShape(m: MethodNode): List<Int> {
      val out = ArrayList<Int>()
      var depth = 0
      val it = m.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn !is org.objectweb.asm.tree.MethodInsnNode) continue
        if (insn.owner != COMPOSER_INTERNAL_NAME && !insn.owner.endsWith("/Composer")) continue
        when (insn.name) {
          in GROUP_OPEN_CALLS -> {
            out.add(depth)
            depth++
          }
          in GROUP_CLOSE_CALLS -> depth--
        }
      }
      return out
    }

    /**
     * True when [running]'s group shape is an order-preserving subsequence of [pushed]'s: the edit
     * only added groups (siblings or children), which Compose inserts around. False when existing
     * groups were re-nested (for example wrapped in a new container); the live node tree still has
     * them under the old parent, so the applier's insert index would land past its end. Pure.
     */
    internal fun isGroupShapeSupersequence(running: List<Int>, pushed: List<Int>): Boolean {
      var i = 0
      for (d in pushed) {
        if (i < running.size && running[i] == d) i++
      }
      return i == running.size
    }

    /**
     * Per `@Composable` call site (`owner.name+desc`), the integer constants that build the
     * trailing `$changed` / `$default` arguments.
     *
     * A callee's `$changed` prologue skips a `changed` call (and its slot) for each parameter the
     * caller's mask claims to know, so a caller edit can move a callee's slot cursor without
     * touching the callee. Wrapping a `Scaffold` content argument in a lambda, for example, flips
     * the content bits of the mask from "unknown" to "static", `Scaffold` skips one slot, and a
     * later `rememberComposableLambda` read gets a value of the wrong type.
     *
     * The compiler emits the mask as one contiguous run of int arithmetic right before the call, so
     * the run is walked backwards collecting constants, except shift counts. Any other opcode ends
     * the run. Only `Composer`-shaped callees (descriptor ending `Composer;I)` or `;II)`) are
     * scanned.
     */
    internal fun composeCallSiteChangedMasks(m: MethodNode): Map<String, List<List<Int>>> {
      var out: LinkedHashMap<String, MutableList<List<Int>>>? = null
      val it = m.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn !is org.objectweb.asm.tree.MethodInsnNode) continue
        if (!isComposerShapedDescriptor(insn.desc)) continue
        val masks = trailingIntMaskConstants(insn)
        (out ?: LinkedHashMap<String, MutableList<List<Int>>>().also { out = it })
          .getOrPut(insn.owner + "." + insn.name + insn.desc) { ArrayList() }
          .add(masks)
      }
      return out ?: emptyMap()
    }

    /** `(...Landroidx/compose/runtime/Composer;I)` or `;II)`: a Compose-lowered `@Composable` call. */
    private fun isComposerShapedDescriptor(desc: String): Boolean {
      val close = desc.indexOf(')')
      if (close < 0) return false
      val at = desc.lastIndexOf(COMPOSER_PARAM_DESC, close)
      if (at < 0) return false
      val tail = desc.substring(at + COMPOSER_PARAM_DESC.length, close)
      return tail.isNotEmpty() && tail.all { it == 'I' }
    }

    /** Opcodes the `$changed`/`$default` computation is built from; anything else ends the run. */
    private val INT_MASK_OPCODES = setOf(
      Opcodes.LDC, Opcodes.BIPUSH, Opcodes.SIPUSH, Opcodes.ILOAD,
      Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
      Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
      Opcodes.ISHR, Opcodes.IUSHR, Opcodes.ISHL, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR,
    )

    private val SHIFT_OPCODES = setOf(Opcodes.ISHR, Opcodes.IUSHR, Opcodes.ISHL)

    /**
     * The int constants in the contiguous mask-arithmetic run ending at [call], in source order,
     * minus shift counts. See [composeCallSiteChangedMasks] for why this is the right window.
     */
    private fun trailingIntMaskConstants(call: org.objectweb.asm.tree.MethodInsnNode): List<Int> {
      val out = ArrayList<Int>()
      var p: org.objectweb.asm.tree.AbstractInsnNode? = realInsnBefore(call)
      while (p != null && p.opcode in INT_MASK_OPCODES) {
        val cst = intConstantOf(p)
        // A shift count is not part of any parameter's field: `iload $dirty; bipush 12; ishr`.
        val consumer = realInsnAfter(p)
        if (cst != null && (consumer == null || consumer.opcode !in SHIFT_OPCODES)) out.add(cst)
        p = realInsnBefore(p)
      }
      out.reverse()
      return out
    }

    private fun intConstantOf(insn: org.objectweb.asm.tree.AbstractInsnNode): Int? = when (insn.opcode) {
      Opcodes.LDC -> (insn as org.objectweb.asm.tree.LdcInsnNode).cst as? Int
      Opcodes.BIPUSH, Opcodes.SIPUSH -> (insn as org.objectweb.asm.tree.IntInsnNode).operand
      Opcodes.ICONST_M1 -> -1
      Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
      Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
      -> insn.opcode - Opcodes.ICONST_0
      else -> null
    }

    private fun realInsnBefore(insn: org.objectweb.asm.tree.AbstractInsnNode): org.objectweb.asm.tree.AbstractInsnNode? {
      var n = insn.previous
      while (n != null && n.opcode == -1) n = n.previous
      return n
    }

    private fun realInsnAfter(insn: org.objectweb.asm.tree.AbstractInsnNode): org.objectweb.asm.tree.AbstractInsnNode? {
      var n = insn.next
      while (n != null && n.opcode == -1) n = n.next
      return n
    }

    /**
     * Whether this edit moved a slot cursor inside a callee it did not push: a call site present in
     * both bodies lost a mask value the running composition used and gained a new one (see
     * [composeCallSiteChangedMasks]). Two-sided on purpose, so adding or deleting a sibling call
     * (only gains or only losses) stays a cheap patch. A compile-mode skew can also move a mask;
     * firing then costs a scoped group replace, which is the safe direction. Pure.
     */
    internal fun shiftsCalleeSlotCursor(running: MethodNode, pushed: MethodNode): Boolean {
      val before = composeCallSiteChangedMasks(running)
      if (before.isEmpty()) return false
      val after = composeCallSiteChangedMasks(pushed)
      if (after.isEmpty()) return false
      for ((callee, wasMasks) in before) {
        val nowMasks = after[callee] ?: continue
        val was = wasMasks.groupingBy { it }.eachCount()
        val now = nowMasks.groupingBy { it }.eachCount()
        val vanished = was.any { (mask, n) -> n > (now[mask] ?: 0) }
        val appeared = now.any { (mask, n) -> n > (was[mask] ?: 0) }
        if (vanished && appeared) return true
      }
      return false
    }

    /**
     * The running body that owns [cand]'s group key, for a body whose descriptor moved (see
     * [runningCounterparts]). Only when the key is the single key on [cand] and appears on exactly
     * one pushed and one running body; a wrong pairing could replace an unrelated live group.
     */
    internal fun runningCounterpartByKey(
      cand: MethodNode,
      pushedMethods: Collection<MethodNode>,
      runningMethods: Collection<MethodNode>,
    ): MethodNode? {
      val key = functionKeyMetaKeysOf(cand).singleOrNull() ?: return null
      if (pushedMethods.count { key in functionKeyMetaKeysOf(it) } != 1) return null
      return runningMethods.singleOrNull { key in functionKeyMetaKeysOf(it) }
    }

    /**
     * Whether [pushed] must replace the groups it owns instead of being patched into the slot table
     * the running body built: it re-nests existing groups ([isGroupShapeSupersequence] fails), or
     * it hands a callee a different `$changed` mask ([shiftsCalleeSlotCursor]). Either way the
     * server replaces the groups ([previewRestructuredGroupKeys]) rather than withholding the edit.
     */
    internal fun requiresGroupReplace(running: MethodNode, pushed: MethodNode): Boolean {
      val a = groupShape(running)
      val b = groupShape(pushed)
      if (a != b && !isGroupShapeSupersequence(a, b)) return true
      return shiftsCalleeSlotCursor(running, pushed)
    }

    /** `Composer.changed(Object)Z` / `changedInstance(Object)Z`: the only shape the slot-walk repair handles. */
    private const val OBJECT_PREDICATE_DESC = "(Ljava/lang/Object;)Z"

    /**
     * Compose's `$dirty` short circuit skips a call from at most a couple of branches; needing more
     * than this means unfamiliar control flow, and the repair refuses.
     */
    private const val MAX_REPAIR_BRANCHES = 4

    /**
     * Route the branches that skip [site] through a discarded copy of the same call.
     *
     * ```
     *      <guard>                            <guard>
     *      IFxx  T           ────────▶        IFxx  LNEW
     *      recv; arg                          recv; arg
     *      INVOKE changedInstance             INVOKE changedInstance
     *      IFNE  …                            IFNE  …
     *   T: …                                  GOTO  T          ← the old fall-through, preserved
     *                                    LNEW: recv; arg
     *                                          INVOKE changedInstance
     *                                          POP              ← value discarded: the cursor is the point
     *                                       T: …
     * ```
     *
     * Returns false, leaving [m] untouched, unless the bypassing branches can be pinned down (at
     * most [MAX_REPAIR_BRANCHES]) and the call's receiver and argument are both replayable loads.
     */
    private fun repairShortCircuitedSlotCall(m: MethodNode, site: SlotSite): Boolean {
      val cfg = buildSlotCfg(m) ?: return false
      val arr = cfg.arr
      val si = site.index
      val argIdx = realInsnIndexBefore(arr, si - 1)
      if (argIdx < 0) return false
      val recvIdx = realInsnIndexBefore(arr, argIdx - 1)
      if (recvIdx < 0) return false
      val argLoad = arr[argIdx]
      val recvLoad = arr[recvIdx]
      if (!isReplayableLoad(argLoad) || !isReplayableLoad(recvLoad)) return false

      // Same anchor as `sitesOf`, so this asks the same question the walk asked.
      val idxs = cursorCallIndices(cfg)
      val here = idxs.indexOf(si)
      if (here < 0) return false
      val prev = if (here == 0) -1 else idxs[here - 1]
      val targets = skipTargetsAfter(cfg, si)

      // Every forward conditional branch before the call is a candidate. If suppressing them all
      // still leaves the call skippable, this is not the `$dirty` short circuit: refuse. Otherwise
      // keep only the branches that are needed.
      val candidates = ArrayList<org.objectweb.asm.tree.JumpInsnNode>()
      val edgeOf = HashMap<org.objectweb.asm.tree.JumpInsnNode, Long>()
      for (i in 0 until si) {
        val a = arr[i]
        if (a !is org.objectweb.asm.tree.JumpInsnNode || a.opcode == Opcodes.GOTO) continue
        val t = cfg.indexOf[a.label] ?: continue
        if (t <= si) continue
        candidates.add(a)
        edgeOf[a] = SlotCfg.edge(i, t)
      }
      if (candidates.isEmpty() || candidates.size > MAX_REPAIR_BRANCHES) return false
      fun skippableWith(set: Collection<org.objectweb.asm.tree.JumpInsnNode>): Boolean =
        cfg.reachesAny(prev, intArrayOf(si), targets, set.map { edgeOf[it]!! }.toSet())
      if (skippableWith(candidates)) return false
      val minimal = ArrayList(candidates)
      for (c in candidates) {
        val trial = minimal.filter { it !== c }
        if (!skippableWith(trial)) minimal.remove(c)
      }
      if (minimal.isEmpty() || minimal.size > MAX_REPAIR_BRANCHES) return false

      for (g in minimal) {
        val target = g.label
        val lNew = LabelNode()
        val inject = org.objectweb.asm.tree.InsnList().apply {
          add(org.objectweb.asm.tree.JumpInsnNode(Opcodes.GOTO, target))
          add(lNew)
          add(recvLoad.clone(emptyMap()))
          add(argLoad.clone(emptyMap()))
          add(site.insn.clone(emptyMap()))
          add(InsnNode(Opcodes.POP))
        }
        m.instructions.insertBefore(target, inject)
        g.label = lNew
      }
      // +2 on top of the existing depth: the block pushes a receiver and an argument at a merge
      // point that may already carry values, and the interpreter sizes its operand stack from this
      // field.
      m.maxStack += 2
      return true
    }

    /**
     * A fingerprint of a `@Composable` method's call structure: an ordered hash of its call sites
     * plus the count of `Composer` group, marker and `cache` calls. A literal edit (`290.dp` to
     * `440.dp`) leaves it unchanged, so state is preserved; adding or removing a call changes it,
     * so the group is re-created. The `$changed` prologue is excluded ([PARAM_COMPARISON_CALLS]).
     */
    private fun composeStructureFingerprint(m: MethodNode): Long {
      var markerCount = 0L
      var h = 1125899906842597L // FNV-ish ordered rolling hash over call sites
      fun mix(v: Long) { h = h * 1099511628211L + v }
      fun mix(s: String) = mix(s.hashCode().toLong())
      val it = m.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        when (insn) {
          is org.objectweb.asm.tree.MethodInsnNode -> {
            // Same owner test as elsewhere, so a shaded `Composer` matches but a user `changed`
            // does not.
            if (insn.name in PARAM_COMPARISON_CALLS &&
              (insn.owner == COMPOSER_INTERNAL_NAME || insn.owner.endsWith("/Composer"))
            ) {
              continue
            }
            if (insn.name in STRUCTURE_MARKER_CALLS) markerCount += 1
            mix(insn.opcode.toLong())
            mix(insn.owner)
            mix(insn.name)
            mix(insn.desc)
          }
          is org.objectweb.asm.tree.InvokeDynamicInsnNode -> {
            mix(insn.name)
            mix(insn.desc)
            mix(insn.bsm?.name ?: "")
          }
          else -> { /* literals, vars, jumps, type checks: not part of the *structure* */ }
        }
      }
      return h xor (markerCount * 1_000_003L)
    }

    /**
     * A fingerprint of a method's entire body (every instruction and its salient operand). Any
     * change to the compiled body shifts it; a whitespace or comment edit does not. Decides the
     * mild "re-run the body, keep the slots" path.
     */
    private fun methodBodyFingerprint(m: MethodNode): Long =
      bodyFingerprint(m, noisyInsns = emptySet(), normalizeLambdaKeyFieldNames = false)

    /**
     * Whether two bodies run the same code: [methodBodyFingerprint]'s question answered exactly,
     * since the code-token reload only re-runs scopes whose methods changed and the fingerprint
     * misses method-handle arguments, the try/catch table and hash collisions.
     *
     * Ignores line numbers, frames, and the trailing `String` argument of Compose's
     * `sourceInformation*` and `traceEventStart` calls (tooling metadata that shifts with every
     * edit above). HotSwan's own literal keys (`Interpreter.literalXxx("File.kt:2469", default)`)
     * are not ignored: a method whose key moved must re-run so its scope subscribes to the new key.
     */
    internal fun sameCode(a: MethodNode, b: MethodNode): Boolean {
      if (a === b) return true
      if (a.access != b.access) return false
      val xs = codeInsns(a)
      val ys = codeInsns(b)
      if (xs.size != ys.size) return false
      val xLabels = labelOrdinals(xs)
      val yLabels = labelOrdinals(ys)
      for (i in xs.indices) {
        if (!sameInsn(xs[i], ys[i], xLabels, yLabels)) return false
      }
      val xt = a.tryCatchBlocks.orEmpty()
      val yt = b.tryCatchBlocks.orEmpty()
      if (xt.size != yt.size) return false
      for (i in xt.indices) {
        val x = xt[i]
        val y = yt[i]
        if (x.type != y.type ||
          xLabels[x.start] != yLabels[y.start] ||
          xLabels[x.end] != yLabels[y.end] ||
          xLabels[x.handler] != yLabels[y.handler]
        ) {
          return false
        }
      }
      return true
    }

    private fun codeInsns(m: MethodNode): List<org.objectweb.asm.tree.AbstractInsnNode> =
      m.instructions.toArray().filter { it !is LineNumberNode && it !is org.objectweb.asm.tree.FrameNode }

    private fun labelOrdinals(insns: List<org.objectweb.asm.tree.AbstractInsnNode>): Map<LabelNode, Int> {
      val out = HashMap<LabelNode, Int>()
      insns.forEachIndexed { i, insn -> if (insn is LabelNode) out[insn] = i }
      return out
    }

    private fun sameInsn(
      x: org.objectweb.asm.tree.AbstractInsnNode,
      y: org.objectweb.asm.tree.AbstractInsnNode,
      xLabels: Map<LabelNode, Int>,
      yLabels: Map<LabelNode, Int>,
    ): Boolean {
      if (x.opcode != y.opcode || x.javaClass != y.javaClass) return false
      fun sameLabel(l: LabelNode?, r: LabelNode?) = xLabels[l] == yLabels[r]
      return when (x) {
        is LabelNode, is InsnNode -> true
        is org.objectweb.asm.tree.IntInsnNode -> x.operand == (y as org.objectweb.asm.tree.IntInsnNode).operand
        is VarInsnNode -> x.`var` == (y as VarInsnNode).`var`
        is TypeInsnNode -> x.desc == (y as TypeInsnNode).desc
        is FieldInsnNode -> {
          y as FieldInsnNode
          x.owner == y.owner && x.name == y.name && x.desc == y.desc
        }
        is MethodInsnNode -> {
          y as MethodInsnNode
          x.owner == y.owner && x.name == y.name && x.desc == y.desc && x.itf == y.itf
        }
        is org.objectweb.asm.tree.InvokeDynamicInsnNode -> {
          y as org.objectweb.asm.tree.InvokeDynamicInsnNode
          x.name == y.name && x.desc == y.desc && x.bsm == y.bsm && x.bsmArgs.contentEquals(y.bsmArgs)
        }
        is LdcInsnNode -> {
          y as LdcInsnNode
          x.cst == y.cst || (isToolingStringArg(x) && isToolingStringArg(y))
        }
        is org.objectweb.asm.tree.JumpInsnNode -> sameLabel(x.label, (y as org.objectweb.asm.tree.JumpInsnNode).label)
        is org.objectweb.asm.tree.IincInsnNode -> {
          y as org.objectweb.asm.tree.IincInsnNode
          x.`var` == y.`var` && x.incr == y.incr
        }
        is org.objectweb.asm.tree.TableSwitchInsnNode -> {
          y as org.objectweb.asm.tree.TableSwitchInsnNode
          x.min == y.min && x.max == y.max && sameLabel(x.dflt, y.dflt) &&
            x.labels.size == y.labels.size && x.labels.indices.all { sameLabel(x.labels[it], y.labels[it]) }
        }
        is org.objectweb.asm.tree.LookupSwitchInsnNode -> {
          y as org.objectweb.asm.tree.LookupSwitchInsnNode
          sameLabel(x.dflt, y.dflt) && x.keys == y.keys &&
            x.labels.size == y.labels.size && x.labels.indices.all { sameLabel(x.labels[it], y.labels[it]) }
        }
        is org.objectweb.asm.tree.MultiANewArrayInsnNode -> {
          y as org.objectweb.asm.tree.MultiANewArrayInsnNode
          x.desc == y.desc && x.dims == y.dims
        }
        // A node kind this does not know is a change: the safe answer re-runs a scope.
        else -> false
      }
    }

    /**
     * Gives [pushed] the group keys of [running] when the two differ only in constants.
     *
     * Compose keys a group by its source offsets, so an edit that changes the text's length moves
     * the keys of the groups after it, and Compose disposes them with their state (for example
     * every visible `LazyColumn` item when `8.dp` becomes `20.dp`). When nothing but constant
     * operands differ ([sameShapeExceptConstants]) and every call passes the same `$changed` /
     * `$default` masks, each group in [pushed] is the group at the same position in [running], so
     * keeping the old keys is what a same-length edit would give. Otherwise the compiler's keys
     * stay and the moved groups are replaced.
     *
     * Keys are the constant `int` arguments of `startReplaceGroup` / `startReplaceableGroup`,
     * `sourceInformationMarkerStart` and `startMovableGroup` ([groupKeySites]).
     */
    internal fun keepGroupKeys(running: MethodNode, pushed: MethodNode): KeptGroupKeys {
      val runningKeys = groupKeyConstantsOf(running)
      val pushedKeys = groupKeyConstantsOf(pushed)
      val moved = if (runningKeys.size == pushedKeys.size) {
        runningKeys.indices.count { runningKeys[it] != pushedKeys[it] }
      } else {
        0
      }
      if (moved == 0) return KeptGroupKeys(0, 0, null)
      if (!sameShapeExceptConstants(running, pushed)) {
        return KeptGroupKeys(0, moved, "the code differs beyond constants")
      }
      // Masks decide which `changed` calls the callee makes (`Foo()` to `Foo(count = 3)` changes
      // them), so differing masks mean differing slot walks under a kept key.
      if (composeCallSiteChangedMasks(running) != composeCallSiteChangedMasks(pushed)) {
        return KeptGroupKeys(0, moved, "a call passes different \$changed or \$default masks")
      }
      val xs = codeInsns(running)
      val ys = codeInsns(pushed)
      val restore = ArrayList<Pair<org.objectweb.asm.tree.AbstractInsnNode, org.objectweb.asm.tree.AbstractInsnNode>>()
      // Same shape, so a key's index in the push is its index in the running body too.
      for (at in groupKeySites(ys)) {
        if (at == null) continue
        val old = intConstantOf(xs[at]) ?: continue
        val new = intConstantOf(ys[at]) ?: continue
        // The running body's own instruction, so an unchanged key compares equal by opcode too.
        if (old != new) restore += ys[at] to xs[at].clone(emptyMap())
      }
      for ((insn, key) in restore) pushed.instructions.set(insn, key)
      return KeptGroupKeys(restore.size, moved, null)
    }

    /** What [keepGroupKeys] did: keys [kept], keys that differed ([moved]), and why none was kept. */
    internal class KeptGroupKeys(val kept: Int, val moved: Int, val refusal: String?)

    /** The group-key constants of [m]'s key sites, in order; null where a key is not a constant. */
    private fun groupKeyConstantsOf(m: MethodNode): List<Int?> {
      val insns = codeInsns(m)
      return groupKeySites(insns).map { at -> at?.let { intConstantOf(insns[it]) } }
    }

    /**
     * For each call in [insns] that takes a group key, in order, the index of the instruction that pushes
     * the key; null where that cannot be told.
     */
    private fun groupKeySites(insns: List<org.objectweb.asm.tree.AbstractInsnNode>): List<Int?> {
      val out = ArrayList<Int?>()
      for (i in insns.indices) {
        val call = insns[i] as? MethodInsnNode ?: continue
        val composerCall = call.owner == COMPOSER_INTERNAL_NAME || call.owner.endsWith("/Composer")
        out += when {
          (call.name == "startReplaceGroup" || call.name == "startReplaceableGroup") && call.desc == "(I)V" &&
            composerCall -> previousCodeIndex(insns, i, 1)
          call.name == "sourceInformationMarkerStart" && call.owner == "androidx/compose/runtime/ComposerKt" &&
            call.desc == "(L$COMPOSER_INTERNAL_NAME;ILjava/lang/String;)V" -> previousCodeIndex(insns, i, 2)
          call.name == "startMovableGroup" && call.desc == "(ILjava/lang/Object;)V" && composerCall ->
            movableGroupKeyIndex(insns, i)
          else -> continue
        }
      }
      return out
    }

    /**
     * The index of the instruction that pushes the `int` key of the
     * `startMovableGroup(key, dataKey)` call at [index], or null when that cannot be told. The data
     * key may be any expression, so the walk goes back over it counting stack values, stopping at
     * control flow and at instructions whose stack effect depends on operand size. Labels are
     * passed: with no jump in between, the found value can only reach the key argument.
     */
    private fun movableGroupKeyIndex(insns: List<org.objectweb.asm.tree.AbstractInsnNode>, index: Int): Int? {
      // The key's depth from the top of the stack after the instruction at `i` ran; the data key is above it.
      var depth = 1
      var i = index - 1
      while (i >= 0) {
        val insn = insns[i]
        if (insn !is LabelNode) {
          val effect = stackEffectOf(insn) ?: return null
          val pops = effect shr 8
          val pushes = effect and 0xFF
          if (depth < pushes) return if (pushes == 1) i else null
          depth += pops - pushes
        }
        i -= 1
      }
      return null
    }

    /**
     * How many stack values [insn] pops and pushes, packed as `pops shl 8 or pushes` (a `long` is one
     * value), or null for control flow and for the `dup2` / `pop2` family, whose effect depends on the
     * size of what is on the stack.
     */
    private fun stackEffectOf(insn: org.objectweb.asm.tree.AbstractInsnNode): Int? {
      fun effect(pops: Int, pushes: Int) = pops shl 8 or pushes
      return when (val op = insn.opcode) {
        Opcodes.NOP, Opcodes.IINC -> effect(0, 0)
        in Opcodes.ACONST_NULL..Opcodes.LDC, in Opcodes.ILOAD..Opcodes.ALOAD,
        Opcodes.GETSTATIC, Opcodes.NEW,
        -> effect(0, 1)
        in Opcodes.IALOAD..Opcodes.SALOAD -> effect(2, 1)
        in Opcodes.ISTORE..Opcodes.ASTORE, Opcodes.POP, Opcodes.PUTSTATIC,
        Opcodes.MONITORENTER, Opcodes.MONITOREXIT,
        -> effect(1, 0)
        in Opcodes.IASTORE..Opcodes.SASTORE -> effect(3, 0)
        Opcodes.DUP -> effect(1, 2)
        Opcodes.DUP_X1 -> effect(2, 3)
        Opcodes.SWAP -> effect(2, 2)
        in Opcodes.IADD..Opcodes.DREM, in Opcodes.ISHL..Opcodes.LXOR, in Opcodes.LCMP..Opcodes.DCMPG -> effect(2, 1)
        in Opcodes.INEG..Opcodes.DNEG, in Opcodes.I2L..Opcodes.I2S,
        Opcodes.GETFIELD, Opcodes.NEWARRAY, Opcodes.ANEWARRAY, Opcodes.ARRAYLENGTH,
        Opcodes.CHECKCAST, Opcodes.INSTANCEOF,
        -> effect(1, 1)
        Opcodes.PUTFIELD -> effect(2, 0)
        Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKEINTERFACE, Opcodes.INVOKESTATIC -> {
          val desc = (insn as MethodInsnNode).desc
          val receiver = if (op == Opcodes.INVOKESTATIC) 0 else 1
          effect(Type.getArgumentTypes(desc).size + receiver, if (Type.getReturnType(desc) == Type.VOID_TYPE) 0 else 1)
        }
        Opcodes.INVOKEDYNAMIC -> {
          val desc = (insn as org.objectweb.asm.tree.InvokeDynamicInsnNode).desc
          effect(Type.getArgumentTypes(desc).size, if (Type.getReturnType(desc) == Type.VOID_TYPE) 0 else 1)
        }
        Opcodes.MULTIANEWARRAY -> effect((insn as org.objectweb.asm.tree.MultiANewArrayInsnNode).dims, 1)
        else -> null
      }
    }

    /** The index [back] real instructions before [index] in [insns], skipping labels. */
    private fun previousCodeIndex(insns: List<org.objectweb.asm.tree.AbstractInsnNode>, index: Int, back: Int): Int? {
      var i = index
      var left = back
      while (left > 0) {
        i -= 1
        if (i < 0) return null
        if (insns[i] !is LabelNode) left -= 1
      }
      return i
    }

    /**
     * [sameCode] with constant operands allowed to differ: an
     * `int`/`long`/`float`/`double`/`String` push matches any push of the same kind (`bipush 8`
     * matches `sipush 300`), and so do such arguments of an `invokedynamic` (a string template's
     * text). Everything else must be identical.
     *
     * Except a numeric constant that feeds a bit operation, a comparison or a switch: Compose tests
     * its `$changed` / `$dirty` masks that way, and a different mask can mean a different slot walk
     * inside a group whose key would be kept. A user's `if (count > 8)` edited to `20` therefore
     * keeps the compiler's keys.
     */
    internal fun sameShapeExceptConstants(a: MethodNode, b: MethodNode): Boolean = sameShape(a, b, constantsAreEdits = false)

    /**
     * Whether [b] is the same coroutine state machine as [a] with other constants: the check a
     * running coroutine's `invokeSuspend` must pass before following a push
     * ([StackInterpreter.coroutineBodyFor]). Everything but constants and `iinc` steps must match,
     * because a parked label only means something in the machine that wrote it. Unlike
     * [sameShapeExceptConstants], constants may differ anywhere, since in a coroutine body they are
     * the user's edit, not a Compose slot walk.
     */
    internal fun sameStateMachine(a: MethodNode, b: MethodNode): Boolean = sameShape(a, b, constantsAreEdits = true)

    /** [sameShapeExceptConstants] and [sameStateMachine]; [constantsAreEdits] says which of the two rules applies. */
    private fun sameShape(a: MethodNode, b: MethodNode, constantsAreEdits: Boolean): Boolean {
      if (a.access != b.access) return false
      val xs = codeInsns(a)
      val ys = codeInsns(b)
      if (xs.size != ys.size) return false
      val xLabels = labelOrdinals(xs)
      val yLabels = labelOrdinals(ys)
      for (i in xs.indices) {
        val x = xs[i]
        val y = ys[i]
        val kind = constantKindOf(x)
        if (kind != null) {
          if (kind != constantKindOf(y)) return false
          if (!constantsAreEdits && kind != 'S' && !sameConstantValue(x, y)) {
            val consumer = xs.subList(i + 1, xs.size).firstOrNull { it !is LabelNode }
            if (consumer != null && consumer.opcode in MASK_OR_BRANCH_CONSUMERS) return false
          }
          continue
        }
        if (constantsAreEdits && x is org.objectweb.asm.tree.IincInsnNode) {
          if (y !is org.objectweb.asm.tree.IincInsnNode || x.`var` != y.`var`) return false
          continue
        }
        if (x is org.objectweb.asm.tree.InvokeDynamicInsnNode) {
          if (y !is org.objectweb.asm.tree.InvokeDynamicInsnNode) return false
          if (x.name != y.name || x.desc != y.desc || x.bsm != y.bsm || x.bsmArgs.size != y.bsmArgs.size) return false
          for (k in x.bsmArgs.indices) {
            val xk = constantKindOfValue(x.bsmArgs[k])
            if (xk != null) {
              if (xk != constantKindOfValue(y.bsmArgs[k])) return false
            } else if (x.bsmArgs[k] != y.bsmArgs[k]) {
              return false
            }
          }
          continue
        }
        if (!sameInsn(x, y, xLabels, yLabels)) return false
      }
      val xt = a.tryCatchBlocks.orEmpty()
      val yt = b.tryCatchBlocks.orEmpty()
      if (xt.size != yt.size) return false
      for (i in xt.indices) {
        val x = xt[i]
        val y = yt[i]
        if (x.type != y.type ||
          xLabels[x.start] != yLabels[y.start] ||
          xLabels[x.end] != yLabels[y.end] ||
          xLabels[x.handler] != yLabels[y.handler]
        ) {
          return false
        }
      }
      return true
    }

    /** The kind of constant [insn] pushes (`I`, `J`, `F`, `D`, `S` for String), or null if it is not one. */
    private fun constantKindOf(insn: org.objectweb.asm.tree.AbstractInsnNode): Char? = when (insn.opcode) {
      in Opcodes.ICONST_M1..Opcodes.ICONST_5, Opcodes.BIPUSH, Opcodes.SIPUSH -> 'I'
      Opcodes.LCONST_0, Opcodes.LCONST_1 -> 'J'
      Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 -> 'F'
      Opcodes.DCONST_0, Opcodes.DCONST_1 -> 'D'
      Opcodes.LDC -> constantKindOfValue((insn as LdcInsnNode).cst)
      else -> null
    }

    /** Whether two numeric constant pushes of one kind push the same value (`iconst_5` equals `bipush 5`). */
    private fun sameConstantValue(x: org.objectweb.asm.tree.AbstractInsnNode, y: org.objectweb.asm.tree.AbstractInsnNode): Boolean =
      numericValueOf(x) == numericValueOf(y)

    private fun numericValueOf(insn: org.objectweb.asm.tree.AbstractInsnNode): Any? = when (insn.opcode) {
      Opcodes.LCONST_0 -> 0L
      Opcodes.LCONST_1 -> 1L
      Opcodes.FCONST_0 -> 0f
      Opcodes.FCONST_1 -> 1f
      Opcodes.FCONST_2 -> 2f
      Opcodes.DCONST_0 -> 0.0
      Opcodes.DCONST_1 -> 1.0
      Opcodes.LDC -> (insn as LdcInsnNode).cst
      else -> intConstantOf(insn)
    }

    /** Opcodes that make a numeric constant part of a mask test or a branch rather than a value. */
    private val MASK_OR_BRANCH_CONSUMERS: Set<Int> = setOf(
      Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR,
      Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR,
      Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG,
      Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
      Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE, Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE,
      Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH,
    )

    private fun constantKindOfValue(v: Any?): Char? = when (v) {
      is Int -> 'I'
      is Long -> 'J'
      is Float -> 'F'
      is Double -> 'D'
      is String -> 'S'
      else -> null
    }

    /**
     * Kill switch for [keepGroupKeys]: `adb shell setprop debug.hotswan.keepGroupKeys false`, or
     * `-Dhotswan.keepGroupKeys=false` on a desktop JVM. Read at every swap.
     */
    private fun keepGroupKeysEnabled(): Boolean {
      val v = runCatching {
        val systemProperties = Class.forName("android.os.SystemProperties")
        val getMethod = systemProperties.getMethod("get", String::class.java, String::class.java)
        (getMethod.invoke(null, "debug.hotswan.keepGroupKeys", "true") as? String)?.lowercase() ?: "true"
      }.getOrDefault(System.getProperty("hotswan.keepGroupKeys", "true"))
      return v !in setOf("false", "0", "off", "no")
    }

    /** `ldc "<info>"` as the trailing `String` argument of Compose's `sourceInformation*` or `traceEventStart`. */
    private fun isToolingStringArg(ldc: LdcInsnNode): Boolean {
      if (ldc.cst !is String) return false
      var next = ldc.next
      while (next is LabelNode || next is LineNumberNode || next is org.objectweb.asm.tree.FrameNode) next = next.next
      return next is MethodInsnNode &&
        next.opcode == Opcodes.INVOKESTATIC &&
        next.owner.startsWith("androidx/compose/runtime/") &&
        (next.name.startsWith("sourceInformation") || next.name == "traceEventStart") &&
        next.desc.endsWith("Ljava/lang/String;)V")
    }

    /**
     * [methodBodyFingerprint] without Compose noise that shifts on unrelated edits. Used only where
     * a shift triggers a whole-tree recompose (the `<clinit>` and keyless-body diffs). Ignores the
     * `composableLambda*` key constants and the `lambda$<key>` field names they produce
     * (source-position derived), and the `sourceInformation*` strings (source offsets). A real
     * constant or user literal change still shifts it.
     */
    private fun composeNoiseTolerantFingerprint(m: MethodNode): Long {
      // Key masking and field-name normalization only in `<clinit>`, whose ComposableSingletons
      // shape is capture-free; in ordinary bodies a user constant could sit next to a key.
      val isClinit = m.name == "<clinit>"
      return bodyFingerprint(m, noisyInsns = collectComposeNoiseInsns(m, maskLambdaKeys = isClinit), normalizeLambdaKeyFieldNames = isClinit)
    }

    /** `lambda$156606884` (androidx, key-named) / `lambda-12` (JB, index-named) cache fields. */
    private val LAMBDA_KEY_FIELD_NAME = Regex("^lambda[\$-]-?\\d+$")

    /**
     * The noisy `LDC` operands: for each `composableLambda*` / `sourceInformation*` call, the
     * nearest preceding `LDC` of the expected type within a small window.
     */
    private fun collectComposeNoiseInsns(
      m: MethodNode,
      maskLambdaKeys: Boolean,
    ): Set<org.objectweb.asm.tree.AbstractInsnNode> {
      var noisy: HashSet<org.objectweb.asm.tree.AbstractInsnNode>? = null
      val it = m.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn !is org.objectweb.asm.tree.MethodInsnNode) continue
        val isLambdaKey = maskLambdaKeys &&
          insn.owner == "androidx/compose/runtime/internal/ComposableLambdaKt" &&
          insn.name.startsWith("composableLambda")
        val isSourceInfo = insn.owner.startsWith("androidx/compose/runtime/") &&
          insn.name.startsWith("sourceInformation")
        if (!isLambdaKey && !isSourceInfo) continue
        var p: org.objectweb.asm.tree.AbstractInsnNode? = insn.previous
        var budget = 8
        while (p != null && budget-- > 0) {
          if (p is org.objectweb.asm.tree.LdcInsnNode &&
            (
              (isSourceInfo && p.cst is String) ||
                // The key LDC is followed by the `tracked` boolean (`iconst_0/1`), which rules out
                // an unrelated Int constant.
                (isLambdaKey && p.cst is Int && isIconst01(p.next))
              )
          ) {
            (noisy ?: HashSet<org.objectweb.asm.tree.AbstractInsnNode>().also { noisy = it }) += p
            break
          }
          p = p.previous
        }
      }
      return noisy ?: emptySet()
    }

    /**
     * Every `ComposableLambdaKt` factory that carries a group key. `rememberComposableLambda`,
     * which a `startsWith("composableLambda")` test would miss, is the form emitted for capturing
     * lambdas, i.e. most of them.
     */
    private val COMPOSABLE_LAMBDA_FACTORIES =
      setOf("composableLambda", "composableLambdaInstance", "rememberComposableLambda")

    /**
     * The `key` operands of this method's composable-lambda factory calls, identified like
     * [collectComposeNoiseInsns] (the key `LDC` followed by the `tracked` flag). The backward walk
     * must clear the whole capture list, so it stops at the previous factory call rather than after
     * a fixed budget.
     */
    internal fun composableLambdaKeysOf(m: MethodNode): Set<Int> {
      var out: LinkedHashSet<Int>? = null
      val it = m.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        if (insn !is org.objectweb.asm.tree.MethodInsnNode) continue
        if (insn.owner != "androidx/compose/runtime/internal/ComposableLambdaKt") continue
        if (insn.name !in COMPOSABLE_LAMBDA_FACTORIES) continue
        var p: org.objectweb.asm.tree.AbstractInsnNode? = insn.previous
        var budget = 64
        while (p != null && budget-- > 0) {
          if (p is org.objectweb.asm.tree.MethodInsnNode &&
            p.owner == "androidx/compose/runtime/internal/ComposableLambdaKt" &&
            p.name in COMPOSABLE_LAMBDA_FACTORIES
          ) {
            break // the previous lambda's own push; its key is not this call's key
          }
          val cst = (p as? org.objectweb.asm.tree.LdcInsnNode)?.cst
          if (cst is Int && isTrackedFlagAfterKey(p.next)) {
            (out ?: LinkedHashSet<Int>().also { out = it }) += cst
            break
          }
          p = p.previous
        }
      }
      return out ?: emptySet()
    }

    private fun isIconst01(insn: org.objectweb.asm.tree.AbstractInsnNode?): Boolean {
      var n = insn
      // skip pseudo-instructions (labels/line numbers/frames have opcode -1)
      while (n != null && n.opcode == -1) n = n.next
      return n != null && (n.opcode == Opcodes.ICONST_0 || n.opcode == Opcodes.ICONST_1)
    }

    /**
     * Whether this is the `tracked` flag after a composable-lambda key, also when HotSwan's
     * compiler plugin has wrapped the key in a literal probe
     * (`LDC "<file>:<offset>"; LDC <key>; INVOKESTATIC Interpreter.literalInt; ICONST_1`). Without
     * stepping over the probe, the backward scan could latch an unrelated `LDC <int>; iconst_0/1`
     * pair.
     */
    private fun isTrackedFlagAfterKey(insn: org.objectweb.asm.tree.AbstractInsnNode?): Boolean {
      var n = insn
      while (n != null && n.opcode == -1) n = n.next
      if (n is org.objectweb.asm.tree.MethodInsnNode &&
        n.opcode == Opcodes.INVOKESTATIC &&
        n.owner.endsWith("/Interpreter") &&
        n.name.startsWith("literal")
      ) {
        n = n.next
      }
      return isIconst01(n)
    }

    /**
     * The constant bootstrap arguments of an `invokedynamic`: a string template's recipe (the only
     * place its literal text lives) and other String and number constants. Without them an edit to
     * template text would look like no change. Method handles are left out; a lambda target's
     * synthetic name moves with every lambda added before it ([cacheOrdinalsBindingMovedLambdaBody]
     * handles those).
     */
    private fun bootstrapConstants(insn: org.objectweb.asm.tree.InvokeDynamicInsnNode): List<String> =
      insn.bsmArgs.orEmpty().mapNotNull { a ->
        when (a) {
          is String -> "s:$a"
          is Int, is Long, is Float, is Double -> "n:$a"
          else -> null
        }
      }

    private fun bodyFingerprint(
      m: MethodNode,
      noisyInsns: Set<org.objectweb.asm.tree.AbstractInsnNode>,
      normalizeLambdaKeyFieldNames: Boolean,
    ): Long {
      var h = -3750763034362895579L // FNV-ish
      fun mix(v: Long) { h = h * 1099511628211L + v }
      fun mix(s: String?) = mix((s ?: "").hashCode().toLong())
      // Index labels so a jump's target contributes a stable ordinal (not an identity hash).
      val labelOrd = HashMap<org.objectweb.asm.tree.LabelNode, Int>()
      run {
        val it = m.instructions.iterator()
        var i = 0
        while (it.hasNext()) {
          val insn = it.next()
          if (insn is org.objectweb.asm.tree.LabelNode) labelOrd[insn] = i++
        }
      }
      fun lbl(l: org.objectweb.asm.tree.LabelNode?) = mix((l?.let { labelOrd[it] } ?: -1).toLong())
      val it = m.instructions.iterator()
      while (it.hasNext()) {
        val insn = it.next()
        mix(insn.opcode.toLong())
        when (insn) {
          is org.objectweb.asm.tree.MethodInsnNode -> {
            mix(insn.owner)
            mix(insn.name)
            mix(insn.desc)
          }
          is org.objectweb.asm.tree.FieldInsnNode -> {
            mix(insn.owner)
            mix(
              if (normalizeLambdaKeyFieldNames && LAMBDA_KEY_FIELD_NAME.matches(insn.name)) {
                "lambda\$<KEY>"
              } else {
                insn.name
              },
            )
            mix(insn.desc)
          }
          is org.objectweb.asm.tree.InvokeDynamicInsnNode -> {
            mix(insn.name)
            mix(insn.desc)
            mix(insn.bsm?.name)
            bootstrapConstants(insn).forEach { mix(it) }
          }
          is org.objectweb.asm.tree.VarInsnNode -> mix(insn.`var`.toLong())
          is org.objectweb.asm.tree.IincInsnNode -> {
            mix(insn.`var`.toLong())
            mix(insn.incr.toLong())
          }
          is org.objectweb.asm.tree.IntInsnNode -> mix(insn.operand.toLong())
          is org.objectweb.asm.tree.LdcInsnNode ->
            // Keep `\u0000` escaped: a literal NUL makes search tools treat the file as binary.
            // Pinned by `SourceSearchabilityTest`.
            mix(if (insn in noisyInsns) "\u0000COMPOSE_NOISE\u0000" else insn.cst?.toString())
          is org.objectweb.asm.tree.TypeInsnNode -> mix(insn.desc)
          is org.objectweb.asm.tree.MultiANewArrayInsnNode -> {
            mix(insn.desc)
            mix(insn.dims.toLong())
          }
          is org.objectweb.asm.tree.JumpInsnNode -> lbl(insn.label)
          is org.objectweb.asm.tree.TableSwitchInsnNode -> {
            mix(insn.min.toLong())
            mix(insn.max.toLong())
            lbl(insn.dflt)
            insn.labels.forEach { lbl(it) }
          }
          is org.objectweb.asm.tree.LookupSwitchInsnNode -> {
            lbl(insn.dflt)
            insn.keys.forEach { mix(it.toLong()) }
            insn.labels.forEach { lbl(it) }
          }
          is org.objectweb.asm.tree.LabelNode -> lbl(insn)
          else -> { /* InsnNode (no operand), LineNumberNode, FrameNode: opcode/-1 already mixed */ }
        }
      }
      return h
    }

    /**
     * The `Composer.cache` lowering reads the slot via one of these (the inline `cache(invalid){…}`
     * expands to `rememberedValue() === Empty → init(); updateRememberedValue(v)`), so we anchor each
     * "cache call" at its `updateRememberedValue` invocation (every filled cache slot has exactly one).
     */
    private const val COMPOSER_INTERNAL_NAME = "androidx/compose/runtime/Composer"
    private const val UPDATE_REMEMBERED = "updateRememberedValue"
    private const val REMEMBERED_VALUE = "rememberedValue"

    /**
     * The 0-based ordinals of the `remember { }` slots whose initializer changed between [oldM] and
     * [newM]; the caller re-initializes those and preserves the rest.
     *
     * Each slot is written by one `updateRememberedValue`; its initializer is the window from the
     * preceding `rememberedValue` to it, hashed by [cacheInitializerSignatures]. Biased to preserve
     * (losing state is worse than a stale value): if the number of slots changed, or a window
     * cannot be delimited, nothing is flagged.
     *
     * Cascade: when a non-lambda slot is re-initialized, later lambda-producing slots are too,
     * since their lambdas captured the old value (an effect would otherwise read stale state). A
     * re-instantiated lambda with the same captures is equivalent, so over-cascading is safe.
     */
    private fun diffCacheInitializers(
      oldM: MethodNode,
      newM: MethodNode,
      owner: String,
      bodyMovedMethods: Set<String>,
    ): Set<Int> {
      val oldSigs = cacheInitializerSignatures(oldM) ?: return emptySet()
      val newSigs = cacheInitializerSignatures(newM) ?: return emptySet()
      if (oldSigs.size != newSigs.size) return emptySet() // structural; handled by group re-create.
      val changed = LinkedHashSet<Int>()
      for (i in newSigs.indices) {
        if (oldSigs[i] != newSigs[i]) changed += i
      }
      // Cascade; opt out with `setprop debug.hotswan.b5cascade false`.
      if (changed.isNotEmpty() && isB5CascadeEnabled()) {
        val lambdaProducers = cacheLambdaProducerOrdinals(newM)
        val triggeredByNonLambda = changed.any { it !in lambdaProducers }
        if (triggeredByNonLambda) {
          val minTrigger = changed.first { it !in lambdaProducers }
          for (ord in lambdaProducers) {
            if (ord > minTrigger) changed += ord
          }
        }
      }
      // Stale-lambda re-arm; see [cacheOrdinalsBindingMovedLambdaBody]. Opt out with
      // `setprop debug.hotswan.stalelambda false`.
      if (isStaleLambdaReinitEnabled()) {
        if (bodyMovedMethods.isNotEmpty()) changed += cacheOrdinalsBindingMovedLambdaBody(newM, owner, bodyMovedMethods)
        changed += cacheOrdinalsRebindingLambda(oldM, newM)
      }
      return changed
    }

    /**
     * The slot ordinals of [m] whose initializer builds a lambda whose own body moved in this push
     * (an `invokedynamic` whose implementation handle names a method in [bodyMovedMethods]).
     *
     * The initializer hash never includes the implementation handle, so editing only a lambda's
     * body leaves its `remember` window identical and the old instance is handed back. Consumers
     * keyed on identity (`LazyColumn`'s item provider goes through
     * `derivedStateOf(referentialEqualityPolicy())`) then never see the edit. Re-arming is safe: a
     * lambda holds only its captures, which the call site supplies again. Covers indy lambdas only;
     * `-Xlambdas=class` bodies live in another class.
     */
    private fun cacheOrdinalsBindingMovedLambdaBody(
      m: MethodNode,
      owner: String,
      bodyMovedMethods: Set<String>,
    ): Set<Int> {
      val out = LinkedHashSet<Int>()
      lambdaHandlesByWindow(m).forEachIndexed { ordinal, handles ->
        if (handles.any { it.owner == owner && (it.name + it.desc) in bodyMovedMethods }) out += ordinal
      }
      return out
    }

    /**
     * The slot ordinals whose window binds a different lambda method than in [oldM]. A lambda
     * resolves its method by name and descriptor when called
     * (`StackInterpreter.lambdaImplDispatcher`), so a kept instance would keep running the old
     * handle: for example an init edited from `mutableStateOf("abc")` to `mutableIntStateOf(7)`
     * keeps its name but changes its descriptor, and a lambda renumbered by an insertion may now
     * name another body.
     */
    private fun cacheOrdinalsRebindingLambda(oldM: MethodNode, newM: MethodNode): Set<Int> {
      val before = lambdaHandlesByWindow(oldM)
      val after = lambdaHandlesByWindow(newM)
      val out = LinkedHashSet<Int>()
      for (ordinal in 0 until minOf(before.size, after.size)) {
        if (before[ordinal] != after[ordinal]) out += ordinal
      }
      return out
    }

    /**
     * Per cache ordinal of [m], the implementation handles of the `LambdaMetafactory` indys in its window, in order (the
     * windows of [cacheInitializerSignatures]). Stops at a window it cannot delimit, so a caller sees only the ordinals
     * before it.
     */
    private fun lambdaHandlesByWindow(m: MethodNode): List<List<org.objectweb.asm.Handle>> {
      data class Mark(val idx: Int, val isUpdate: Boolean)
      val marks = ArrayList<Mark>()
      val insns = ArrayList<org.objectweb.asm.tree.AbstractInsnNode>(m.instructions.size())
      run {
        val it = m.instructions.iterator()
        var i = 0
        while (it.hasNext()) {
          val insn = it.next()
          insns.add(insn)
          if (insn is MethodInsnNode &&
            (insn.owner == COMPOSER_INTERNAL_NAME || insn.owner.endsWith("/Composer"))
          ) {
            when (insn.name) {
              REMEMBERED_VALUE -> marks.add(Mark(i, isUpdate = false))
              UPDATE_REMEMBERED -> marks.add(Mark(i, isUpdate = true))
            }
          }
          i++
        }
      }
      val out = ArrayList<List<org.objectweb.asm.Handle>>()
      var prevWindowStart = -1
      for (updMark in marks.filter { it.isUpdate }) {
        val start = marks.lastOrNull { !it.isUpdate && it.idx < updMark.idx && it.idx > prevWindowStart }?.idx
          ?: return out
        prevWindowStart = updMark.idx
        val handles = ArrayList<org.objectweb.asm.Handle>()
        for (k in (start + 1) until updMark.idx) {
          val n = insns[k] as? org.objectweb.asm.tree.InvokeDynamicInsnNode ?: continue
          val bsm = n.bsm ?: continue
          if (bsm.owner != "java/lang/invoke/LambdaMetafactory") continue
          if (bsm.name != "metafactory" && bsm.name != "altMetafactory") continue
          n.bsmArgs.orEmpty().filterIsInstanceTo(handles, org.objectweb.asm.Handle::class.java)
        }
        out += handles
      }
      return out
    }

    /**
     * Kill switch for the stale-lambda re-arm: `adb shell setprop debug.hotswan.stalelambda false`
     * (or `-Dhotswan.stalelambda=false`). Case-insensitive `false`/`0`/`off`/`no` disable.
     */
    private fun isStaleLambdaReinitEnabled(): Boolean {
      val v = runCatching {
        val systemProperties = Class.forName("android.os.SystemProperties")
        val getMethod = systemProperties.getMethod("get", String::class.java, String::class.java)
        (getMethod.invoke(null, "debug.hotswan.stalelambda", "true") as? String)?.lowercase() ?: "true"
      }.getOrDefault(System.getProperty("hotswan.stalelambda", "true"))
      return v !in setOf("false", "0", "off", "no")
    }

    /**
     * Kill switch for the cascade in [diffCacheInitializers]:
     * `adb shell setprop debug.hotswan.b5cascade false` (or `-Dhotswan.b5cascade=false`). Read at
     * every diff.
     */
    private fun isB5CascadeEnabled(): Boolean {
      val v = runCatching {
        val systemProperties = Class.forName("android.os.SystemProperties")
        val getMethod = systemProperties.getMethod("get", String::class.java, String::class.java)
        (getMethod.invoke(null, "debug.hotswan.b5cascade", "true") as? String)?.lowercase() ?: "true"
      }.getOrDefault(System.getProperty("hotswan.b5cascade", "true"))
      return v !in setOf("false", "0", "off", "no")
    }

    /**
     * One initializer hash per `updateRememberedValue` in [m], in body order; null if a window has
     * no preceding `rememberedValue` (the caller then flags nothing).
     *
     * Labels and locals are numbered by first appearance within the window, not method-wide:
     * method-wide numbers shift with any edit earlier in the composable (or with the compile mode),
     * which would re-initialize every `remember` on an unrelated edit. The accepted cost is that
     * swapping one same-typed captured local for another (`remember { a }` to `remember { b }`) is
     * not detected.
     */
    private fun cacheInitializerSignatures(m: MethodNode): List<Long>? {
      // First pass: record the index of each `rememberedValue` and `updateRememberedValue` call.
      data class Mark(val idx: Int, val isUpdate: Boolean)
      val marks = ArrayList<Mark>()
      run {
        val it = m.instructions.iterator()
        var i = 0
        while (it.hasNext()) {
          val insn = it.next()
          if (insn is org.objectweb.asm.tree.MethodInsnNode &&
            (insn.owner == COMPOSER_INTERNAL_NAME || insn.owner.endsWith("/Composer"))
          ) {
            when (insn.name) {
              REMEMBERED_VALUE -> marks.add(Mark(i, isUpdate = false))
              UPDATE_REMEMBERED -> marks.add(Mark(i, isUpdate = true))
            }
          }
          i++
        }
      }
      val updates = marks.withIndex().filter { it.value.isUpdate }
      if (updates.isEmpty()) return emptyList()
      // Snapshot the instruction list once into an indexable array for window hashing.
      val insns = ArrayList<org.objectweb.asm.tree.AbstractInsnNode>(m.instructions.size())
      run {
        val it = m.instructions.iterator()
        while (it.hasNext()) insns.add(it.next())
      }
      val sigs = ArrayList<Long>(updates.size)
      var prevWindowStart = -1
      for ((_, updMark) in updates) {
        // Window start = the nearest preceding `rememberedValue` mark *after* the previous window.
        val start = marks.lastOrNull { !it.isUpdate && it.idx < updMark.idx && it.idx > prevWindowStart }?.idx
          ?: return null
        prevWindowStart = updMark.idx
        var h = 1469598103934665603L
        fun mix(v: Long) { h = h * 1099511628211L + v }
        fun mix(s: String?) = mix((s ?: "").hashCode().toLong())
        // Window-local numbering; see the KDoc. A jump target outside the window still gets its own
        // first-seen number, so different outside targets stay distinguishable.
        val labelOrd = HashMap<org.objectweb.asm.tree.LabelNode, Int>()
        val slotOrd = HashMap<Int, Int>()
        fun lbl(l: org.objectweb.asm.tree.LabelNode?): Long =
          if (l == null) -1L else labelOrd.getOrPut(l) { labelOrd.size }.toLong()
        fun slot(v: Int): Long = slotOrd.getOrPut(v) { slotOrd.size }.toLong()
        for (k in (start + 1) until updMark.idx) {
          val n = insns[k]
          mix(n.opcode.toLong())
          when (n) {
            is org.objectweb.asm.tree.MethodInsnNode -> {
              mix(n.owner)
              mix(n.name)
              mix(n.desc)
            }
            is org.objectweb.asm.tree.FieldInsnNode -> {
              mix(n.owner)
              mix(n.name)
              mix(n.desc)
            }
            is org.objectweb.asm.tree.InvokeDynamicInsnNode -> {
              mix(n.name)
              mix(n.desc)
              mix(n.bsm?.name)
              bootstrapConstants(n).forEach { mix(it) }
            }
            is org.objectweb.asm.tree.LdcInsnNode -> mix(n.cst?.toString())
            is org.objectweb.asm.tree.IntInsnNode -> mix(n.operand.toLong())
            is org.objectweb.asm.tree.TypeInsnNode -> mix(n.desc)
            is org.objectweb.asm.tree.VarInsnNode -> mix(slot(n.`var`))
            is org.objectweb.asm.tree.IincInsnNode -> {
              mix(slot(n.`var`))
              mix(n.incr.toLong())
            }
            is org.objectweb.asm.tree.JumpInsnNode -> mix(lbl(n.label))
            is org.objectweb.asm.tree.LabelNode -> mix(lbl(n))
            else -> { /* InsnNode / LineNumberNode / FrameNode: opcode already mixed */ }
          }
        }
        sigs.add(h)
      }
      return sigs
    }

    /**
     * Slot ordinals (aligned with [cacheInitializerSignatures]) whose initializer creates a
     * capturing lambda: a `LambdaMetafactory` indy with captures, or a `<init>` with parameters on
     * an inner class (`$` in its name). Capture-free lambdas cannot hold stale values and are
     * excluded.
     */
    private fun cacheLambdaProducerOrdinals(m: MethodNode): Set<Int> {
      val out = LinkedHashSet<Int>()

      // First pass: record marks (same as [cacheInitializerSignatures]).
      data class Mark(val idx: Int, val isUpdate: Boolean)
      val marks = ArrayList<Mark>()
      val insns = ArrayList<org.objectweb.asm.tree.AbstractInsnNode>(m.instructions.size())
      run {
        val it = m.instructions.iterator()
        var i = 0
        while (it.hasNext()) {
          val insn = it.next()
          insns.add(insn)
          if (insn is org.objectweb.asm.tree.MethodInsnNode &&
            (insn.owner == COMPOSER_INTERNAL_NAME || insn.owner.endsWith("/Composer"))
          ) {
            when (insn.name) {
              REMEMBERED_VALUE -> marks.add(Mark(i, isUpdate = false))
              UPDATE_REMEMBERED -> marks.add(Mark(i, isUpdate = true))
            }
          }
          i++
        }
      }
      val updates = marks.withIndex().filter { it.value.isUpdate }
      if (updates.isEmpty()) return emptySet()
      var prevWindowStart = -1
      var ordinal = 0
      for ((_, updMark) in updates) {
        val start = marks.lastOrNull { !it.isUpdate && it.idx < updMark.idx && it.idx > prevWindowStart }?.idx
          ?: return out
        prevWindowStart = updMark.idx
        for (k in (start + 1) until updMark.idx) {
          val n = insns[k]
          val matchedLambda = when (n) {
            is org.objectweb.asm.tree.InvokeDynamicInsnNode -> {
              val bsm = n.bsm
              val isLmf = bsm != null && bsm.owner == "java/lang/invoke/LambdaMetafactory" &&
                (bsm.name == "metafactory" || bsm.name == "altMetafactory")
              // Non-empty `node.desc` params == lambda captures.
              isLmf && n.desc != null && n.desc.startsWith("(") && !n.desc.startsWith("()")
            }
            is org.objectweb.asm.tree.MethodInsnNode -> {
              // `<init>` with parameters on an inner class; one match per window is enough.
              n.opcode == org.objectweb.asm.Opcodes.INVOKESPECIAL && n.name == "<init>" &&
                n.owner.contains('$') && n.desc != null && !n.desc.startsWith("()")
            }
            else -> false
          }
          if (matchedLambda) {
            out += ordinal
            break // one match per window is enough
          }
        }
        ordinal++
      }
      return out
    }

    /**
     * Kotlin lambda supertypes. Such a class holds only what its constructor received, so
     * re-running the site that built it mints an equivalent instance; that is what makes dropping
     * its `remember {}` slot safe.
     */
    private val KOTLIN_LAMBDA_SUPERTYPES: Set<String> = setOf(
      "kotlin/jvm/internal/Lambda",
      "kotlin/jvm/internal/FunctionReference",
      "kotlin/jvm/internal/FunctionReferenceImpl",
      "kotlin/jvm/internal/AdaptedFunctionReference",
      // `LaunchedEffect { }` / `launch { }` bodies, reloadable through the suspend-lambda shim, so
      // re-running one runs the new body.
      "kotlin/coroutines/jvm/internal/SuspendLambda",
      "kotlin/coroutines/jvm/internal/RestrictedSuspendLambda",
      "kotlin/coroutines/jvm/internal/ContinuationImpl",
    )

    /** See [KOTLIN_LAMBDA_SUPERTYPES]. The interface arm covers a lambda kotlinc emits without the base class. */
    internal fun isKotlinLambdaClass(node: ClassNode): Boolean {
      if (node.superName in KOTLIN_LAMBDA_SUPERTYPES) return true
      val ifaces = node.interfaces ?: return false
      return node.name.contains('$') && ifaces.any { it.startsWith("kotlin/jvm/functions/Function") }
    }

    /**
     * Applies a swap to an existing [InterpretedClass]: updates its shape, merges the method table
     * and adds new static fields with default values. A supertype or interface change is only
     * logged; no policy is enforced for it yet.
     *
     * Never call it inside an update of the class map (`compute` and kin): when `<clinit>` changed
     * it waits for another thread's in-flight initialization ([ClinitGuard.resetAround]), and that
     * thread may be registering a class in the same map bin, which blocks on the bin lock the update
     * holds. Each class is registered on first use, so that can happen at any point of a session.
     */
    private fun applyShapeAndMethodTable(
      existing: InterpretedClass,
      newNode: ClassNode,
      /**
       * `name + desc` to the body installed instead of the pushed one (a retained or repaired
       * body). Empty on an ordinary push.
       */
      overriddenBodies: Map<String, MethodNode> = emptyMap(),
    ) {
      // Use the effective shape (`$hotswanOriginalShape` when stamped): an `_INTERP` class's raw
      // superclass is always `java/lang/Object`, and the constructor decodes the same way.
      val (newSuperName, newInterfaces) = InterpretedClass.effectiveShape(newNode)
      val diff = ShapeDiff.between(
        oldSuper = existing.superName,
        newSuper = newSuperName,
        oldInterfaces = existing.interfaces,
        newInterfaces = newInterfaces,
      )
      if (diff.isNotEmpty()) {
        HotLog.w(TAG, "ClassTable swap: ${newNode.name} shape changed — $diff (informational: the new shape is installed)")
      }
      existing.replaceShape(newSuperName = newSuperName, newInterfaces = newInterfaces)
      // Merge rather than rebuild: entries missing from the new ClassNode are kept for callers
      // still using the old descriptor and for in-flight frames. Stale entries are never dropped.
      val mergedMethodTable = ConcurrentHashMap<String, MethodNode>()
      existing.methodTable.forEach { (k, v) -> mergedMethodTable[k] = v }
      newNode.methods?.forEach { m -> mergedMethodTable[m.name + m.desc] = m }
      // Decided bodies go in after the merge, overriding whatever an earlier push left.
      overriddenBodies.forEach { (k, decided) -> mergedMethodTable[k] = decided }
      // A new or changed `<clinit>` must re-run: the guard already ran the old one, so new static
      // fields would otherwise keep JVM defaults (a value-class `Color` reads as transparent).
      //
      // The reset and the publish are one critical section on the guard's lock
      // ([ClinitGuard.resetAround]), new statics before the table. Resetting first and publishing
      // after leaves a window where another thread runs the old `<clinit>` and marks the class
      // done.
      val oldClinit = existing.methodTable["<clinit>()V"]
      val newClinit = newNode.methods?.firstOrNull { it.name == "<clinit>" && it.desc == "()V" }
      val clinitChanged =
        newClinit != null && (oldClinit == null || methodBodyFingerprint(oldClinit) != methodBodyFingerprint(newClinit))
      val declared = newNode.methods.orEmpty().mapTo(HashSet()) { it.name + it.desc }
      if (!atomicClinitSwapEnabled()) {
        // The non-atomic order, for the A/B: reset, publish, then the new statics.
        if (clinitChanged) {
          existing.clinitGuard.reset()
          clinitSwapDelay()
          existing.clinitDeferredUntilArtMiss = false
        }
        existing.replaceMethodTable(mergedMethodTable, declared)
        addNewStaticFieldsWithDefaults(existing, newNode)
        existing.replaceFinalFieldLayout(newNode)
        return
      }
      val publish = {
        addNewStaticFieldsWithDefaults(existing, newNode)
        existing.replaceMethodTable(mergedMethodTable, declared)
        // After the table: an instance built between the two then records the old layout and is refused, not misread.
        existing.replaceFinalFieldLayout(newNode)
      }
      if (clinitChanged) {
        existing.clinitGuard.resetAround {
          clinitSwapDelay()
          // A measured difference voids the deferral's premise; see
          // [InterpretedClass.clinitDeferredUntilArtMiss].
          existing.clinitDeferredUntilArtMiss = false
          publish()
        }
      } else {
        publish()
      }
    }

    /**
     * Kill switch for the critical section above:
     * `adb shell setprop debug.hotswan.atomicClinitSwap false` (`-Dhotswan.atomicClinitSwap=false`
     * on a JVM), read per swap.
     */
    private fun atomicClinitSwapEnabled(): Boolean {
      val raw = ArtBridgePlatform.readSystemProperty("debug.hotswan.atomicClinitSwap")?.takeIf { it.isNotBlank() }
        ?: System.getProperty("hotswan.atomicClinitSwap", "true")
      return raw.lowercase() !in setOf("false", "0", "off", "no")
    }

    /**
     * Repro knob for the window [ClinitGuard.resetAround] closes: `adb shell setprop debug.hotswan.clinitSwapDelayMs 100`
     * (`-Dhotswan.clinitSwapDelayMs=100` on a JVM) holds a swap that re-runs a class's `<clinit>` that long between
     * resetting its guard and publishing the new table. Unset or 0 does nothing.
     */
    private fun clinitSwapDelay() {
      val raw = ArtBridgePlatform.readSystemProperty("debug.hotswan.clinitSwapDelayMs")?.takeIf { it.isNotBlank() }
        ?: System.getProperty("hotswan.clinitSwapDelayMs")
      val ms = raw?.toLongOrNull() ?: return
      if (ms > 0) Thread.sleep(ms)
    }

    private fun addNewStaticFieldsWithDefaults(existing: InterpretedClass, newNode: ClassNode) {
      newNode.fields?.forEach { f ->
        if ((f.access and ACC_STATIC) != 0 && !existing.staticFields.containsKey(f.name)) {
          existing.staticFields[f.name] = defaultStaticFieldValue(f.desc)
        }
      }
    }

    private fun defaultStaticFieldValue(desc: String): Any? = when (desc[0]) {
      'B', 'S', 'I', 'C' -> 0
      'Z' -> false
      'J' -> 0L
      'F' -> 0f
      'D' -> 0.0
      else -> null
    }
  }
}

/**
 * Diff between an [InterpretedClass]'s prior shape and an incoming [ClassNode]'s; empty when
 * unchanged.
 */
internal data class ShapeDiff(
  val superFrom: String?,
  val superTo: String?,
  val addedInterfaces: List<String>,
  val removedInterfaces: List<String>,
) {
  val superChanged: Boolean get() = superFrom != superTo
  val interfacesChanged: Boolean get() = addedInterfaces.isNotEmpty() || removedInterfaces.isNotEmpty()
  fun isEmpty(): Boolean = !superChanged && !interfacesChanged
  fun isNotEmpty(): Boolean = !isEmpty()

  override fun toString(): String = buildString {
    if (superChanged) append("super: $superFrom -> $superTo")
    if (superChanged && interfacesChanged) append("; ")
    if (addedInterfaces.isNotEmpty()) append("+interfaces=$addedInterfaces")
    if (addedInterfaces.isNotEmpty() && removedInterfaces.isNotEmpty()) append(" ")
    if (removedInterfaces.isNotEmpty()) append("-interfaces=$removedInterfaces")
  }

  companion object {
    fun between(
      oldSuper: String?,
      newSuper: String?,
      oldInterfaces: List<String>,
      newInterfaces: List<String>,
    ): ShapeDiff {
      val oldSet = oldInterfaces.toSet()
      val newSet = newInterfaces.toSet()
      return ShapeDiff(
        superFrom = oldSuper,
        superTo = newSuper,
        addedInterfaces = (newSet - oldSet).toList(),
        removedInterfaces = (oldSet - newSet).toList(),
      )
    }
  }
}
