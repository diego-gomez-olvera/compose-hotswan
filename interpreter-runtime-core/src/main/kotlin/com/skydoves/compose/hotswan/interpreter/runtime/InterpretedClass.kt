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

import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodNode
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Interpreter-resident class: the parsed [ClassNode], a method table keyed by `name + descriptor`, a
 * static-field bag and a `<clinit>` guard.
 *
 * A hot reload replaces [methodTable] atomically. In-flight frames keep running on the [MethodNode]
 * they captured at entry; later invocations resolve through the new table. Static field defaults
 * follow JVMS 2.3 (0 / 0.0 / null / false), and a long or double static takes a single map entry
 * (the two-slot rule applies only to operand stack and locals).
 */
@InternalHotSwanApi
public class InterpretedClass(
  public val node: ClassNode,
) {
  /** Fully qualified internal name, e.g. `com/skydoves/Foo`. */
  public val internalName: String = node.name

  /**
   * Internal name of the direct superclass, or null only for `java/lang/Object`. Updated by
   * [replaceShape] so a reload that changes `extends` is visible to readers such as the exception
   * table's supertype walk.
   */
  public val superName: String? get() = _superName

  @Volatile
  private var _superName: String? = effectiveShape(node).first

  /** Internal names of declared interfaces (empty when none). Updated by [replaceShape]. */
  public val interfaces: List<String> get() = _interfaces

  @Volatile
  private var _interfaces: List<String> = effectiveShape(node).second

  /**
   * Method id to [MethodNode], keyed by `name + desc` (for example
   * `invoke(Landroidx/compose/runtime/Composer;I)V`). Read-only externally; a `@Volatile` reference
   * to a `ConcurrentHashMap`, replaced only through [replaceMethodTable] so every swap is safely
   * published.
   */
  public val methodTable: Map<String, MethodNode> get() = _methodTable

  @Volatile
  private var _methodTable: MutableMap<String, MethodNode> = buildInitialMethodTable(node)

  /**
   * The `name + desc` of every method the latest version of this class declares. A swap keeps methods
   * a push dropped in [methodTable] for callers that were not re-pushed, so the tolerant lookups try
   * these first: a dropped method must not answer for its successor (for example, `fun tint(): Color`
   * edited to return `DpSize` keeps both mangled copies, and the call site's spelling fits either).
   */
  @Volatile
  private var declaredKeys: Set<String> = _methodTable.keys.toHashSet()

  /** [declaredKeys]: what the latest version declares, without the methods earlier pushes dropped. */
  internal val declaredMethodKeys: Set<String> get() = declaredKeys

  /**
   * Every final instance field the latest version declares ([layoutEntry]), i.e. what its
   * constructor fills (for a Kotlin lambda, its captures). Each [InterpreterInstance] keeps the layout
   * it was built under ([InterpreterInstance.builtFinalFields]), so [EffectRestarter] can tell whether
   * a swapped body reads a field a held instance never had, or has with another type.
   */
  @Volatile
  internal var finalFieldLayout: Set<String> = finalFieldLayoutOf(node)
    private set

  /** Publishes [finalFieldLayout] for a swapped-in version; the same set stays when the layout did not change. */
  internal fun replaceFinalFieldLayout(newNode: ClassNode) {
    val layout = finalFieldLayoutOf(newNode)
    if (layout != finalFieldLayout) finalFieldLayout = layout
  }

  /**
   * Memoises [findMangleSuffixToleratedMethod]'s table scan, hits and misses alike. The repair can sit
   * on a hot path (for example inside a draw scope) and the scan is linear in the method count.
   * Bounded by the distinct keys ever asked of this class. Cleared by [replaceMethodTable]: a reload
   * may add the exact spelling or move the aliased body.
   */
  private val mangleAliasCache = ConcurrentHashMap<String, MethodNode>()

  /**
   * Memoises [findValueClassToleratedMethod], hits and misses alike: every dispatch of a stub whose
   * signature carries a value class takes that scan, and a tie also hashes. Cleared by
   * [replaceMethodTable], like [mangleAliasCache].
   */
  private val valueClassAliasCache = ConcurrentHashMap<String, MethodNode>()

  // A synchronized HashMap, not ConcurrentHashMap: a reference-typed static field defaults to `null`,
  // and ConcurrentHashMap rejects null values, so registering a class with any object static would
  // throw on `put`. `getstatic`/`putstatic` and the swap path also read and write `null`. Nothing
  // iterates this map, so the coarser locking is harmless.
  public val staticFields: MutableMap<String, Any?> = Collections.synchronizedMap(HashMap<String, Any?>()).also { fields ->
    node.fields?.forEach { f ->
      if ((f.access and ACC_STATIC) != 0) {
        fields[f.name] = defaultStaticFieldValue(f.desc)
      }
    }
  }

  internal val clinitGuard: ClinitGuard = ClinitGuard()

  /**
   * `true` once this class is known to have no ART (DEX-loaded) counterpart: it exists only in the
   * interpreter baseline (for example Compose composable-lambda classes, which the build strips from
   * the DEX), so `NEW` must allocate an [InterpreterInstance] instead of calling
   * `Constructor.newInstance`. Cached because probing an absent class throws on every attempt and
   * `NEW` of a Compose lambda runs on every recomposition. `null` means not probed yet; a class that
   * is in the DEX stays `false`.
   */
  @Volatile public var absentFromArt: Boolean? = null

  /**
   * Static fields of this class that the ART-resident twin does not declare, or cannot hold a value
   * interpreted code wrote (`StackInterpreter.putStatic`), memoised on first miss.
   * A DEX-resident class can carry a static the installed DEX never had. The usual producer is
   * Compose's `ComposableSingletons$<File>Kt`, whose hoisted-lambda field is named
   * `"lambda$" + <durable key>`: an edit that re-parents a `@Composable` lambda (wrapping its call in
   * a `Column {}`, extracting it into a function) moves the key, so the reloaded class reads
   * `lambda$<newkey>` while ART only has `lambda$<oldkey>`.
   *
   * The interpreted `<clinit>` has already put the right value in [staticFields], so
   * `StackInterpreter.getStatic` reads that overlay instead of letting [ReflectionArtBridge] raise
   * `NoSuchFieldError`. Memoised because each miss costs a hierarchy walk and an exception, and a
   * hoisted lambda is read on every recomposition.
   */
  internal val artAbsentStatics: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

  /**
   * Non-null only for a [ClassTable.ShadowKind.OBJECT] shadow: the name of the Kotlin `object`'s
   * `INSTANCE: L<self>;` static field. `StackInterpreter.getStatic`/`putStatic` then bypass
   * [staticFields] for exactly this field and defer to ART's singleton. The interpreted `<clinit>`
   * still runs (so other static fields land in [staticFields] and a reload-added getter resolves),
   * but its `putstatic INSTANCE` cannot mint a second identity, so `getstatic INSTANCE`, `instanceof`
   * and `===` keep seeing ART's one instance.
   */
  @Volatile public var suppressedSelfInstanceField: String? = null

  /**
   * Name of this class's Kotlin-`object` `INSTANCE: L<self>;` static field (per
   * [ClassTable.selfInstanceFieldName]), or `null` when the class is not object-shaped. Computed once
   * so `StackInterpreter.getStatic`/`putStatic` can pin the `INSTANCE` read to ART's singleton (and
   * swallow the interpreted `<clinit>`'s `putstatic INSTANCE`) on every registration path: baseline
   * install, reload swap and OBJECT shadow (which also sets [suppressedSelfInstanceField]). The pin
   * applies regardless of [staticInitReloaded], since a second `INSTANCE` identity must never be
   * served. It is still gated on ART residency: a new object that is absent from the DEX has no ART
   * home and keeps its overlay `INSTANCE` (see `StackInterpreter.selfInstancePinnedToArt`).
   */
  public val selfInstanceFieldName: String? = ClassTable.selfInstanceFieldName(node)

  /**
   * `true` once a reload swap has re-run (or will re-run) this class's `<clinit>` because its static
   * initializer changed, making the interpreted values authoritative.
   *
   * For a baseline, never-reloaded static of an ART-resident class, [StackInterpreter.getStatic]
   * resolves ART's value: an interpreted `<clinit>` would mint a second identity (a second
   * `compositionLocalOf` instance misses the native `CompositionLocalProvider` map and throws). When
   * the user edits a static initializer (a theme `Color` token), the overlay must win instead. Only
   * the reload swap ([ClassTable.swapAndCollectComposableKeyDelta]) sets this, only when the
   * `<clinit>` body changed, and it stays set.
   */
  @Volatile public var staticInitReloaded: Boolean = false

  /**
   * `true` while this class's interpreted `<clinit>` must not run, because nothing has shown it
   * differs from the one ART already ran.
   *
   * The first push of a session can register many byte-identical, DEX-resident classes, and re-running
   * their `<clinit>` re-initializes what nobody asked for: a second
   * `by preferencesDataStore(name = "settings")` delegate builds a second androidx `DataStore` over the
   * same file and androidx refuses; `startKoin { }`, `WorkManager.initialize` or a top-level Room
   * database break the same way.
   *
   * Deferred, not skipped: an interpreted `<clinit>` can compute a static ART does not declare (a
   * moved `ComposableSingletons$<File>Kt.lambda$<durable key>`), so `StackInterpreter.getStatic`
   * lifts the deferral when an ART static read raises `NoSuchFieldError`. The swap path clears it
   * when the `<clinit>` body changes (`ClassTable.applyShapeAndMethodTable`).
   */
  @Volatile public var clinitDeferredUntilArtMiss: Boolean = false

  /**
   * Claims the right to run the deferred `<clinit>`, exactly once across threads: returns `true` only
   * to the caller that cleared [clinitDeferredUntilArtMiss]. Two recompositions can reach the same
   * missing static concurrently, and a plain read-then-write would let both run the initializer.
   */
  internal fun claimDeferredClinitRun(): Boolean = synchronized(this) {
    if (!clinitDeferredUntilArtMiss) return false
    clinitDeferredUntilArtMiss = false
    return true
  }

  /**
   * Finds a declared method, or null if absent. The caller walks the supertype chain.
   *
   * Exact `name + desc` match first. Then two fallbacks for `@JvmInline value class` mangling:
   *  - [findValueClassToleratedMethod]: an instrumented stub's key uses the pre-lowering signature
   *    (`foo(LColor;…)V`) while `InlineClassLowering` renamed the real method to `foo-<hash>(J…)V`.
   *    Matches the same base name and arity with each parameter (and the return) either equal or a
   *    value class paired with its underlying type; overloads that lower alike are told apart by
   *    their mangle hash.
   *  - [findMangleSuffixToleratedMethod]: the same mangled method spelled with two different hashes.
   */
  public fun findDeclaredMethod(nameAndDesc: String): MethodNode? {
    val exact = _methodTable[nameAndDesc]
    if (exact == null) return findValueClassToleratedMethod(nameAndDesc) ?: findMangleSuffixToleratedMethod(nameAndDesc)
    if (nameAndDesc in declaredKeys) return exact
    // The exact key names a method the latest push dropped (`fun elevation(): Float` edited to return
    // `Dp` leaves call sites spelling the dropped `elevation()F`): a declared tolerant fit answers
    // first, and the dropped body only when nothing current fits.
    return findValueClassToleratedMethod(nameAndDesc, declaredOnly = true)
      ?: findMangleSuffixToleratedMethod(nameAndDesc, declaredOnly = true)
      ?: exact
  }

  /**
   * Resolves a top-level function whose value-class mangle hash differs between the original and its
   * `_INTERP` copy.
   *
   * Kotlin folds a function's return type into its `-<hash>` mangle suffix only for a class member
   * (`LanguageFeature.MangleClassMembersReturningInlineClasses`); a top-level function hashes its
   * parameters alone. `ClassSplitter` copies top-level functions into the `_INTERP` sibling class,
   * so for every top-level function returning a `@JvmInline value class` the copy and the original
   * get different JVM names:
   *
   * ```
   *   private fun oceanAnchorFor(seed: Color): Color                  // top-level
   *   user class : private static long oceanAnchorFor-8_81llA(long)   // params only
   *   sibling    : public  static long oceanAnchorFor-l2rxGTc(long)   // params + return
   * ```
   *
   * Call sites and K2's `access$…` accessors keep the original name, so the interpreted body asks for
   * a name the registered class does not declare. For a method added by the edit that is a
   * `NoSuchMethodError` and a restart; for an existing one, the call silently falls through to the
   * stale installed body. Members of user classes are unaffected (class members on both sides).
   * [findValueClassToleratedMethod] covers the unmangled-to-mangled direction; this covers
   * mangled-to-differently-mangled (`ValueClassReturnMangleResolutionTest`).
   *
   * Deliberately narrow: the JVM descriptor must be identical (mangling only changes the name), only a
   * suffix of Kotlin's `InlineClassAbi` hash shape counts as a mangle (so `box-impl` and friends never
   * match), and a base name with more than one candidate is refused rather than guessed
   * (`fun f(c: Color)` and `fun f(u: ULong)` both erase to `f-<hash>(J)V`).
   *
   * Kill switch: `adb shell setprop debug.hotswan.mangleTolerance false` (or
   * `-Dhotswan.mangleTolerance=false` off-device) disables this fallback.
   */
  private fun findMangleSuffixToleratedMethod(nameAndDesc: String, declaredOnly: Boolean = false): MethodNode? {
    if (!mangleToleranceEnabled) return null
    if (!declaredOnly) mangleAliasCache[nameAndDesc]?.let { return if (it === NO_MANGLE_ALIAS) null else it }
    val parenIdx = nameAndDesc.indexOf('(')
    if (parenIdx <= 0) return null
    val wantName = nameAndDesc.substring(0, parenIdx)
    if (wantName.startsWith("<")) return null
    val wantBase = mangleBaseOf(wantName)
    val wantDesc = nameAndDesc.substring(parenIdx)
    val scanned = _methodTable
    val declared = declaredKeys
    // A method the latest version declares answers first; one a push dropped only when nothing current fits.
    var hit: MethodNode? = null
    var tied = false
    var staleHit: MethodNode? = null
    var staleTied = false
    for ((key, node) in scanned) {
      val p = key.indexOf('(')
      if (p <= 0) continue
      // Descriptor identity, not tolerance: both spellings are post-`InlineClassLowering`.
      if (key.substring(p) != wantDesc) continue
      val gotName = key.substring(0, p)
      if (gotName == wantName) return node
      if (mangleBaseOf(gotName) != wantBase) continue
      // Two entries share the base name and descriptor, so only the hash told them apart: refuse
      // rather than guess.
      if (key in declared) {
        if (hit != null) tied = true else hit = node
      } else {
        if (staleHit != null) staleTied = true else staleHit = node
      }
    }
    hit = if (hit != null) hit.takeUnless { tied } else staleHit.takeUnless { staleTied || declaredOnly }
    // The declared-only answer is a different question, so it is not the alias this key caches.
    if (declaredOnly) return hit
    // Publish only if the scanned table is still live; a concurrent [replaceMethodTable] has
    // already cleared the cache and its answer must win.
    if (scanned === _methodTable) {
      if (mangleAliasCache.put(nameAndDesc, hit ?: NO_MANGLE_ALIAS) == null && hit != null) {
        HotLog.w(
          TAG,
          "mangle-split repair: $internalName.$nameAndDesc resolved to ${hit.name} — the " +
            "`_INTERP` copy of a top-level fn with a @JvmInline value-class return is named by a " +
            "different InlineClassAbi hash than its original. Interpreting it instead of ART.",
        )
      }
    }
    return hit
  }

  private fun findValueClassToleratedMethod(nameAndDesc: String, declaredOnly: Boolean = false): MethodNode? {
    val parenIdx = nameAndDesc.indexOf('(')
    if (parenIdx <= 0) return null
    val wantName = nameAndDesc.substring(0, parenIdx)
    // Only the base-name form; an already-mangled key is handled by
    // [findMangleSuffixToleratedMethod]. Skip constructors and `<clinit>`.
    if (wantName.startsWith("<") || wantName.contains('-')) return null
    val descIdx = nameAndDesc.indexOf(')', parenIdx)
    if (descIdx < 0) return null
    if (!declaredOnly) valueClassAliasCache[nameAndDesc]?.let { return if (it === NO_MANGLE_ALIAS) null else it }
    val wantParams = parseParamDescriptors(nameAndDesc.substring(parenIdx + 1, descIdx))
    val wantRet = nameAndDesc.substring(descIdx + 1)
    val scanned = _methodTable
    val declared = declaredKeys
    // Fits the latest version declares answer first, then fits a push dropped (see [declaredKeys]).
    val fits = ArrayList<MethodNode>(1)
    val staleFits = ArrayList<MethodNode>(1)
    for ((key, node) in scanned) {
      val p = key.indexOf('(')
      if (p <= 0) continue
      val name = key.substring(0, p)
      if (name != wantName && !name.startsWith("$wantName-")) continue
      val d = key.indexOf(')', p)
      if (d < 0) continue
      val gotParams = parseParamDescriptors(key.substring(p + 1, d))
      if (gotParams.size != wantParams.size) continue
      if (!descMatchesValueClassTolerant(wantRet, key.substring(d + 1))) continue
      if (!wantParams.indices.all { descMatchesValueClassTolerant(wantParams[it], gotParams[it]) }) continue
      if (key in declared) fits += node else staleFits += node
    }
    val hit = pickOverload(nameAndDesc, wantName, wantParams, wantRet, fits)
      ?: if (declaredOnly) null else pickOverload(nameAndDesc, wantName, wantParams, wantRet, staleFits)
    // The declared-only answer is a different question, so it is not the alias this key caches.
    if (!declaredOnly && scanned === _methodTable) valueClassAliasCache.putIfAbsent(nameAndDesc, hit ?: NO_MANGLE_ALIAS)
    return hit
  }

  /**
   * One of [fits], the methods that all lower to the key's descriptor. Several fit when overloads
   * differ only in value classes over the same type (`load(UserId)` and `load(PostId)` over `String`
   * are `load-<h1>(String)` and `load-<h2>(String)`); the key names the value classes, so the one whose
   * mangle hash [mangleSuffixesFor] derives from them is the overload the stub was built for. The
   * plain `f(J)` beside `f-<hash>(J)` carries no hash, so it loses that tie, yet still answers alone
   * (a reload that edited `f(id: ItemId)` into `f(id: String)`). When the hash cannot settle it,
   * keeps the first fit, as before, and says so.
   */
  private fun pickOverload(
    nameAndDesc: String,
    wantName: String,
    wantParams: List<String>,
    wantRet: String,
    fits: List<MethodNode>,
  ): MethodNode? {
    if (fits.size <= 1) return fits.firstOrNull()
    val suffixes = mangleSuffixesFor(wantParams, wantRet)
    // `take`: an `internal` member also carries `$<module>` after the hash.
    val byHash = fits.filter { it.name.removePrefix("$wantName-").take(MANGLE_HASH_LENGTH) in suffixes }
    if (byHash.size == 1) return byHash[0]
    HotLog.w(
      TAG,
      "ambiguous value-class overload: $internalName.$nameAndDesc fits ${fits.joinToString { it.name + it.desc }} " +
        "and the mangle hash matched ${byHash.size}; running ${fits[0].name}. Overloads that differ only in the " +
        "nullability of one value class share a dispatch key.",
    )
    return fits[0]
  }

  /**
   * Every `-<hash>` suffix Kotlin's `InlineClassAbi.hashSuffix` could have given a method keyed
   * [wantParams] + [wantRet]: each value-class parameter signs `L<fqName>[?];` and any other `_`, a
   * member's value-class return appends `:` and its own sign, and the hash is the URL-safe base64 of
   * the MD5's first five bytes. The key drops nullability and whether the return was signed, so every
   * combination is tried; distinct value classes still give distinct hashes.
   */
  private fun mangleSuffixesFor(wantParams: List<String>, wantRet: String): Set<String> {
    val fqNames = wantParams.map { valueClassFqNameOf(it) }
    val valueSlots = fqNames.count { it != null }
    if (valueSlots > MAX_MANGLE_NULLABILITY_SLOTS) return emptySet()
    val returnFqName = valueClassFqNameOf(wantRet)
    val out = HashSet<String>()
    for (nullableMask in 0 until (1 shl valueSlots)) {
      var slot = 0
      val signature = buildString {
        for (fq in fqNames) {
          if (fq == null) {
            append('_')
          } else {
            append('L').append(fq)
            if ((nullableMask shr slot++) and 1 == 1) append('?')
            append(';')
          }
        }
      }
      if (valueSlots > 0) out += md5Base64(signature)
      if (returnFqName != null) {
        out += md5Base64("$signature:L$returnFqName;")
        out += md5Base64("$signature:L$returnFqName?;")
      }
    }
    return out
  }

  /** The Kotlin FQ name (`Outer.Inner`) of the value class [desc] names, or null for any other type. */
  private fun valueClassFqNameOf(desc: String): String? {
    if (!desc.startsWith("L") || !desc.endsWith(";")) return null
    val cls = runCatching {
      Class.forName(desc.substring(1, desc.length - 1).replace('/', '.'), false, javaClass.classLoader)
    }.getOrNull() ?: return null
    if (!isJvmInlineValueClass(cls)) return null
    return cls.canonicalName ?: cls.name
  }

  private fun md5Base64(signature: String): String {
    val digest = MessageDigest.getInstance("MD5").digest(signature.toByteArray(Charsets.UTF_8)).copyOfRange(0, 5)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
  }

  private fun parseParamDescriptors(params: String): List<String> {
    val out = ArrayList<String>()
    var i = 0
    while (i < params.length) {
      val start = i
      while (params[i] == '[') i++
      when (params[i]) {
        'L' -> i = params.indexOf(';', i) + 1
        else -> i++
      }
      out.add(params.substring(start, i))
    }
    return out
  }

  private fun descMatchesValueClassTolerant(a: String, b: String): Boolean {
    if (a == b) return true
    return underlyingOf(a) == b || underlyingOf(b) == a
  }

  // One side is a value-class descriptor, the other its (recursively) underlying type. Only classes
  // annotated `@kotlin.jvm.JvmInline` count: a plain class with a single instance field is not a
  // value class (on Android `java.lang.String` shows a lone `count: int` field via reflection, which
  // would otherwise make `(LSessionId;)V` fail to match `(Ljava/lang/String;)V`).
  private fun underlyingOf(desc: String): String? {
    if (!desc.startsWith("L") || !desc.endsWith(";")) return null
    val internal = desc.substring(1, desc.length - 1)
    val cls = runCatching {
      Class.forName(internal.replace('/', '.'), false, javaClass.classLoader)
    }.getOrNull() ?: return null
    if (!isJvmInlineValueClass(cls)) return null
    val fields = cls.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
    if (fields.size != 1) return null
    val ft = org.objectweb.asm.Type.getDescriptor(fields[0].type)
    return underlyingOf(ft) ?: ft
  }

  /**
   * True if [cls] is a Kotlin `@JvmInline value class`: carries `@kotlin.jvm.JvmInline`, or, when that
   * annotation class cannot be loaded (for example after minification), a static `box-impl` factory
   * returning the class itself. A non-value class carries neither.
   */
  private fun isJvmInlineValueClass(cls: Class<*>): Boolean {
    val annotationLoaded = runCatching {
      @Suppress("UNCHECKED_CAST")
      Class.forName("kotlin.jvm.JvmInline", false, javaClass.classLoader) as Class<out Annotation>
    }.getOrNull()
    if (annotationLoaded != null && cls.isAnnotationPresent(annotationLoaded)) return true
    // Fallback: a value class always has a public static `box-impl` returning the class itself.
    return cls.declaredMethods.any { m ->
      m.name == "box-impl" &&
        java.lang.reflect.Modifier.isStatic(m.modifiers) &&
        m.returnType == cls
    }
  }

  /**
   * Replaces the method table atomically (volatile publication). In-flight frames keep the
   * [MethodNode] they captured at entry.
   */
  public fun replaceMethodTable(newTable: MutableMap<String, MethodNode>) {
    replaceMethodTable(newTable, newTable.keys.toHashSet())
  }

  /** [replaceMethodTable], naming the methods the new version declares ([declaredKeys]); the rest are kept stale. */
  internal fun replaceMethodTable(newTable: MutableMap<String, MethodNode>, declared: Set<String>) {
    // Always a new map: reload analysis tells a changed class from an unchanged one by this table's
    // identity (ClassTable.ReloadAnalysis).
    check(newTable !== _methodTable) { "replaceMethodTable($internalName): pass a new map, not the current table" }
    // Before the table: a lookup reads the table first, so one that sees the new table sees these keys.
    this.declaredKeys = declared
    this._methodTable = newTable
    // After publication, so a reader that repopulates the cache between the two lines reads the new
    // table. See [mangleAliasCache].
    mangleAliasCache.clear()
    valueClassAliasCache.clear()
  }

  /**
   * Replaces the supertype and interface shape atomically (volatile publication), paired with
   * [ClassTable.swapExistingFromBytecode] when a swap changes `extends` or `implements`. Policy for
   * such changes (instance handling, restart on interface removal) lives in the callers; this only
   * updates what `superName` and `interfaces` report.
   */
  public fun replaceShape(newSuperName: String?, newInterfaces: List<String>) {
    this._superName = newSuperName
    this._interfaces = newInterfaces
  }

  internal companion object {
    private const val ACC_STATIC = 0x0008

    private const val TAG = "HotSwanV2"

    /** Identity-compared "this key has no mangle-split alias" marker for [mangleAliasCache]. */
    private val NO_MANGLE_ALIAS = MethodNode(Opcodes.ASM9, 0, "\u0000noAlias", "()V", null, null)

    /** Length of Kotlin `InlineClassAbi`'s mangle suffix: `md5base64(signature).substring(0, 7)`. */
    private const val MANGLE_HASH_LENGTH = 7

    /** Value-class parameters past which [mangleSuffixesFor] stops trying every nullability (2^n hashes). */
    private const val MAX_MANGLE_NULLABILITY_SLOTS = 6

    /** See [finalFieldLayout]. */
    internal fun finalFieldLayoutOf(node: ClassNode): Set<String> =
      node.fields.orEmpty()
        .filter { it.access and ACC_STATIC == 0 && it.access and Opcodes.ACC_FINAL != 0 }
        .mapTo(HashSet()) { layoutEntry(it.name, it.desc, it.signature) }

    /**
     * One [finalFieldLayout] entry, `name:desc` or `name:desc:signature`. The generic signature is
     * included because a descriptor erases `MutableState<String>` and `MutableState<Int>` alike, and
     * the new body's getter would cast what the old one stored.
     */
    internal fun layoutEntry(name: String, desc: String, signature: String?): String =
      if (signature == null) "$name:$desc" else "$name:$desc:$signature"

    /**
     * The part of a JVM method name that survives `@JvmInline` mangling: everything before the `-` that
     * introduces an `InlineClassAbi` hash suffix, or the whole name when there is none.
     *
     * The separator is the first `-`: the suffix is URL-safe base64, which can itself contain `-`. Only
     * an exactly [MANGLE_HASH_LENGTH]-character base64url tail counts, which keeps `box-impl`,
     * `unbox-impl`, `constructor-impl`, `equals-impl0`, `hashCode-impl` and `toString-impl` out. If a
     * future Kotlin changes the suffix shape, this stops recognising it and the lookup degrades to an
     * exact match rather than mis-resolving.
     */
    internal fun mangleBaseOf(name: String): String {
      val dash = name.indexOf('-')
      if (dash <= 0 || name.length - dash - 1 != MANGLE_HASH_LENGTH) return name
      for (i in dash + 1 until name.length) {
        val c = name[i]
        val isBase64Url = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'
        if (!isBase64Url) return name
      }
      return name.substring(0, dash)
    }

    /**
     * Kill switch for [findMangleSuffixToleratedMethod], on by default. Turning it off brings back
     * reloads that report success while the edited body never runs.
     *
     * `adb shell setprop debug.hotswan.mangleTolerance false` on a device (relaunch the app; Android
     * system properties are read once), `-Dhotswan.mangleTolerance=false` elsewhere.
     */
    @Volatile
    internal var mangleToleranceEnabled: Boolean = readMangleToleranceFlag()

    /**
     * Read once at class init, like [ArtBridgePolicy.ignoreUnknownArt]. A `var` only so tests can flip
     * the kill switch; production never writes it.
     */
    private fun readMangleToleranceFlag(): Boolean {
      val raw = ArtBridgePlatform.readSystemProperty("debug.hotswan.mangleTolerance")
        ?.takeIf { it.isNotBlank() }
        ?: System.getProperty("hotswan.mangleTolerance", "true")
      return raw.lowercase() !in setOf("false", "0", "off", "no")
    }

    /**
     * Must stay identical to `ClassSplitter.ORIGINAL_SHAPE_FIELD_NAME`. The `_INTERP` shell extends
     * `Any`, erasing the user class's real `superName` and interfaces, so when they differ the compiler
     * stamps them as a `private static final String` under this name
     * (`"<superInternal>|<i1>,<i2>,…"`). Reading it back restores the real hierarchy so `CHECKCAST` and
     * `INSTANCEOF` on a new, DEX-absent subclass resolve through the registered super chain.
     */
    private const val ORIGINAL_SHAPE_FIELD_NAME = "\$hotswanOriginalShape"

    /**
     * Decodes the stamped `$hotswanOriginalShape` constant on [node], or null when absent (the compiler
     * omits it when the real shape already matches the shell). A class-level `private static final
     * String` gets no `ConstantValue` attribute (only `const val` does), so the literal is read from the
     * `<clinit>` `LDC` / `PUTSTATIC <field>` pair. An empty super segment decodes to
     * `java/lang/Object`, an empty interface segment to no interfaces.
     */
    private fun originalShape(node: ClassNode): Pair<String?, List<String>>? {
      val hasField = node.fields?.any {
        it.name == ORIGINAL_SHAPE_FIELD_NAME && (it.access and ACC_STATIC) != 0
      } == true
      if (!hasField) return null
      val clinit = node.methods?.firstOrNull { it.name == "<clinit>" && it.desc == "()V" }
        ?: return null
      var pendingLdc: String? = null
      var raw: String? = null
      var insn = clinit.instructions?.first
      while (insn != null) {
        when (insn) {
          is LdcInsnNode -> pendingLdc = insn.cst as? String
          is FieldInsnNode ->
            if (insn.opcode == Opcodes.PUTSTATIC &&
              insn.name == ORIGINAL_SHAPE_FIELD_NAME &&
              insn.owner == node.name
            ) {
              raw = pendingLdc
            }
        }
        if (raw != null) break
        insn = insn.next
      }
      val encoded = raw ?: return null
      val sep = encoded.indexOf('|')
      if (sep < 0) return null
      val superSeg = encoded.substring(0, sep)
      val ifaceSeg = encoded.substring(sep + 1)
      val sup = if (superSeg.isEmpty()) "java/lang/Object" else superSeg
      val ifaces = if (ifaceSeg.isEmpty()) emptyList() else ifaceSeg.split(',')
      return sup to ifaces
    }

    /**
     * The effective `(superName, interfaces)` for [node]: the decoded `$hotswanOriginalShape` if
     * stamped, else the raw JVM shape. Both the constructor and the swap path
     * ([ClassTable.applyShapeAndMethodTable]) must use this, because an `_INTERP`-derived class's raw
     * `node.superName` is always `java/lang/Object`; using it on a swap would erase the interpreted
     * super chain.
     */
    internal fun effectiveShape(node: ClassNode): Pair<String?, List<String>> {
      val decoded = originalShape(node)
      return (decoded?.first ?: node.superName) to
        (decoded?.second ?: node.interfaces ?: emptyList())
    }

    private fun buildInitialMethodTable(node: ClassNode): MutableMap<String, MethodNode> {
      val table = ConcurrentHashMap<String, MethodNode>()
      node.methods?.forEach { m -> table[m.name + m.desc] = m }
      return table
    }

    /** JVMS 2.3 default values for static fields, keyed by the descriptor's first character. */
    private fun defaultStaticFieldValue(desc: String): Any? = when (desc[0]) {
      'B', 'S', 'I', 'C' -> 0
      'Z' -> false
      'J' -> 0L
      'F' -> 0f
      'D' -> 0.0
      else -> null // L (object) or [ (array)
    }
  }
}
