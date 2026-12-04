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

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetObjectValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Replaces literal constants in `@Composable` bodies with
 * `Interpreter.literalXxx("file:offset", <constant>)` lookups, so a literal-only edit can be pushed
 * as a `LITERAL_PATCH` (`0x0F`) frame and applied by recomposition, without a build. Runs before
 * [ClassSplitter.rewriteUserClassBodies], so the `_INTERP` siblings get the wrappers too.
 *
 * Literals inside `remember` / `cache` and similar calls are skipped (a cached value would never
 * re-read them), as are `0`, `1`, booleans, chars, annotation arguments and synthetic offsets. The
 * key names the file whose text holds the literal ([reanchorToDeclaringFile]), as the IDE's
 * `LiteralDiffAnalyzer` derives it. Gated by `literalPatching` (default off).
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class LiteralWrapTransformer(
  private val pluginContext: IrPluginContext,
  /**
   * For a resident unit, the installed build's frozen table (`literalFrozenFrom`). A property it
   * names (by FQN and declaring file) that has a reader outside the files compiled here stays
   * frozen: the unit cannot see that reader, but the module compile did.
   */
  installedFrozen: List<LiteralFrozenTable.Entry> = emptyList(),
) : IrElementTransformerVoid() {

  /** Keyed by FQN and declaring file, because private top-level names repeat across a package. */
  private val installedFrozen: Map<Pair<String?, String?>, LiteralFrozenTable.Entry> =
    installedFrozen.associateBy { it.fqName to it.declaringFile }

  // ── Resolved `Interpreter` runtime symbols (the pass is skipped when they are absent) ──

  private val interpreterObject: IrClassSymbol? =
    pluginContext.referenceClass(INTERPRETER_OBJECT_CLASS_ID)

  private val literalString: IrSimpleFunctionSymbol? = resolveLiteral("literalString")
  private val literalInt: IrSimpleFunctionSymbol? = resolveLiteral("literalInt")
  private val literalLong: IrSimpleFunctionSymbol? = resolveLiteral("literalLong")
  private val literalFloat: IrSimpleFunctionSymbol? = resolveLiteral("literalFloat")
  private val literalDouble: IrSimpleFunctionSymbol? = resolveLiteral("literalDouble")

  private val available: Boolean =
    interpreterObject != null && literalString != null && literalInt != null

  private fun resolveLiteral(name: String): IrSimpleFunctionSymbol? = pluginContext
    .referenceFunctions(CallableId(INTERPRETER_RUNTIME_PKG, FqName("Interpreter"), Name.identifier(name)))
    .firstOrNull()

  // ── Per-file / per-function / nesting state ──

  private var currentFileName: String = ""

  /**
   * The `IrFile.fileEntry.name` of the file whose text the constants being wrapped come from: the
   * visited file, or, while an inlined constant `val` read is rewritten, the file that declares
   * that `val`. See [reanchorToDeclaringFile].
   */
  private var currentFilePath: String = ""

  /** Every source path in the module fragment, filled in [transform]. */
  private var moduleFilePaths: Set<String> = emptySet()

  /**
   * The manifest payload: source path to the complete set of keys wrapped there.
   *
   * Populated in [visitFile], so a visited file with no wrappers maps to an empty set ("visited
   * with no wrappers" must stay distinguishable from "never visited"), and appended to in
   * [visitConst] at the one site that stamps a key. See [LiteralKeyManifest] for what consumers may
   * conclude.
   */
  private val keysByFilePath: LinkedHashMap<String, MutableSet<String>> = LinkedHashMap()

  val wrappedKeysByFile: Map<String, Set<String>> get() = keysByFilePath

  /** Whether the traversal is inside a `@Composable` function or lambda body. */
  private var insideComposable: Boolean = false

  /**
   * Non-zero while visiting an argument of a `remember` / `cache` / `rememberSaveable` /
   * `mutableStateOf` / `key` / ... call. Literals there are not wrapped: a literal patch never
   * invalidates the cached slot, so the old value would be returned forever. Leaving them unwrapped
   * makes such edits take a full reload, which re-initialises the slot.
   */
  private var insideRememberInit: Int = 0

  /** Non-zero inside annotation constructor arguments, whose literals must stay constant. */
  private var insideAnnotation: Int = 0

  /**
   * Non-zero while rewriting an inlined copy of a top-level constant `val`'s initialiser at a read
   * site. [visitConst] honours this like [insideComposable]: inlining without wrapping would not be
   * stale (the field held the same value), but the read could never be patched.
   */
  private var inliningConstValRead: Int = 0

  /**
   * Non-zero inside a field initialiser, which runs once, so nothing there may be inlined and
   * wrapped.
   */
  private var insideFieldInitializer: Int = 0

  /** How many top-level constant-`val` reads were inlined, for the info log line. */
  var constValReadsInlined: Int = 0
    private set

  // ── Stats (for the info log line) ──

  var wrappedLiterals: Int = 0
    private set
  var seenComposableFns: Int = 0
    private set

  fun transform(moduleFragment: IrModuleFragment) {
    if (!available) return
    // The files this compilation owns. A key may only be re-anchored onto one of them
    // ([reanchorToDeclaringFile]); a path outside the fragment names a source no manifest of ours
    // describes.
    moduleFilePaths = moduleFragment.files.mapTo(HashSet()) { it.fileEntry.name }
    // Module-wide, and first: the wrap pass stamps a key as soon as it rewrites a read, so by the
    // time it reaches a field initialiser reading the same property it is too late to take the key
    // back. See [frozenByInitializer].
    val collector = FrozenReadCollector()
    moduleFragment.transform(collector, null)
    frozenTable = collector.table()
    frozenByInitializer = collector.frozen + collector.topLevel.filter { property ->
      val key = property.fqNameWhenAvailable?.asString() to (property.parent as? IrFile)?.fileEntry?.name
      installedFrozen[key]?.readers?.any { it !in moduleFilePaths } == true
    }
    moduleFragment.transform(this, null)
  }

  /**
   * What this compile's collector saw, for the [LiteralFrozenTable] sidecar: every top-level
   * property read from a field initializer, with its declaring file and readers. The installed
   * entries [transform] considers are left for the merge to combine.
   */
  var frozenTable: List<LiteralFrozenTable.Entry> = emptyList()
    private set

  /**
   * Every property read inside a field initialiser in the module. Such a read is evaluated once and
   * frozen in the field, so a later patch would update every other read but not values derived
   * there (`val Divider = Accent.copy(0.5f)` would keep the old accent). Such properties are not
   * wrapped at all, so `LiteralDiffAnalyzer` refuses their edits and the full reload re-runs
   * `<clinit>`. Derived properties in other modules are not visible here.
   */
  private var frozenByInitializer: Set<IrProperty> = emptySet()

  /** Read-only walk that records [frozenByInitializer] without rewriting anything. */
  private class FrozenReadCollector : IrElementTransformerVoid() {
    val frozen: MutableSet<IrProperty> = mutableSetOf()

    /** Every top-level property of the compiled files, which an installed entry may freeze. */
    val topLevel: MutableList<IrProperty> = mutableListOf()
    private val readers = LinkedHashMap<IrProperty, MutableSet<String>>()
    private var insideFieldInitializer = 0
    private var currentFile = ""

    override fun visitFile(declaration: IrFile): IrFile {
      currentFile = declaration.fileEntry.name
      return super.visitFile(declaration)
    }

    override fun visitProperty(declaration: IrProperty): IrStatement {
      if (declaration.parent is IrFile) topLevel += declaration
      return super.visitProperty(declaration)
    }

    private fun freeze(property: IrProperty) {
      frozen += property
      readers.getOrPut(property) { LinkedHashSet() } += currentFile
    }

    /**
     * Top-level properties (declared here or in a library) read from field initializers, with
     * their readers.
     */
    fun table(): List<LiteralFrozenTable.Entry> = readers.mapNotNull { (property, files) ->
      if (property.parent !is IrPackageFragment) return@mapNotNull null
      val fqName = property.fqNameWhenAvailable?.asString() ?: return@mapNotNull null
      LiteralFrozenTable.Entry(fqName, (property.parent as? IrFile)?.fileEntry?.name.orEmpty(), files)
    }

    override fun visitField(declaration: IrField): IrStatement {
      insideFieldInitializer++
      return try {
        super.visitField(declaration)
      } finally {
        insideFieldInitializer--
      }
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitGetField(expression: IrGetField): IrExpression {
      if (insideFieldInitializer > 0) {
        expression.symbol.owner.correspondingPropertySymbol?.owner?.let { freeze(it) }
      }
      return super.visitGetField(expression)
    }

    @OptIn(UnsafeDuringIrConstructionAPI::class)
    override fun visitCall(expression: IrCall): IrExpression {
      if (insideFieldInitializer > 0) {
        val property = expression.symbol.owner.correspondingPropertySymbol?.owner
        if (property != null && expression.symbol.owner == property.getter) freeze(property)
      }
      return super.visitCall(expression)
    }
  }

  override fun visitFile(declaration: IrFile): IrFile {
    currentFilePath = declaration.fileEntry.name
    currentFileName = currentFilePath.substringAfterLast('/')
    // Register the file before descending: an empty entry tells the manifest "visited, nothing
    // wrapped", which is a proof of absence, unlike "not compiled", which must fail open.
    keysByFilePath.getOrPut(currentFilePath) { LinkedHashSet() }
    return super.visitFile(declaration)
  }

  /**
   * Inlines a qualifying top-level constant `val` read (a copy of its initializer) so its literal
   * is wrapped and patchable; the initializer itself runs once in `<clinit>` and would never
   * re-read a patch. The property is not rewritten: turning it into a getter without a backing
   * field crashes `JvmPropertiesLowering.substituteGetter`. Only cheap value-class initializers
   * qualify ([isCheapConstantInitializer]), so re-evaluation allocates nothing.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun inlinedConstValOrNull(property: IrProperty?): IrExpression? {
    if (property == null) return null
    // Not gated on [insideComposable]. A same-file read of a top-level property compiles to a
    // direct `getstatic` on the private backing field and a cross-file read to an `invokestatic` of
    // its getter (`TopLevelConstValGetterShapeTest`). Both forms reach this helper ([visitGetField]
    // and [visitCall]), and every read in the module must agree, or a derived value would disagree
    // with the screen.
    if (insideFieldInitializer > 0) return null
    if (property in frozenByInitializer) return null
    if (property.parent !is IrFile) return null
    if (property.isVar || property.isConst || property.isLateinit || property.isExpect) return null
    if (property.isDelegated) return null
    val initializer = property.backingField?.initializer?.expression ?: return null
    if (!isCheapConstantInitializer(initializer)) return null
    constValReadsInlined++
    // A copy: the declaration keeps its own initialiser, and two readers must not share one node.
    return initializer.deepCopyWithSymbols()
  }

  /**
   * Whether [expression] can be recomputed on every read unobservably: a literal, or a call whose
   * result is a value class and whose arguments are such expressions. Reference types, aggregates
   * and calls with non-constant arguments are refused.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun isCheapConstantInitializer(expression: IrExpression, depth: Int = 0): Boolean {
    if (depth > 3) return false
    if (expression is IrConst) return true
    val isValueClassResult = expression.type.classOrNull?.owner?.isValue == true
    val args = when (expression) {
      // A value-class constructor: `Hue(4290L)`. Allocation-free, no identity.
      is IrConstructorCall -> if (isValueClassResult) expression.arguments else return false
      // `Color(0xFFF48FB1)` is a top-level function, not a constructor. It is admitted only when
      // the result is a value class, never merely a primitive: `val Derived = compute()` also
      // returns an `Int` from a zero-argument call, and `emptyList.all { }` would be `true`.
      is IrCall -> if (isValueClassResult) expression.arguments else return false
      else -> return false
    }
    // Require at least one constant to patch. This also keeps every side-effecting zero-argument
    // function out by construction.
    if (args.none { it is IrConst }) return false
    return args.all { it == null || isCheapConstantInitializer(it, depth + 1) }
  }

  override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
    val wasInsideComposable = insideComposable
    val isComposable = isComposableContext(declaration)
    if (isComposable && !wasInsideComposable) seenComposableFns++
    insideComposable = wasInsideComposable || isComposable
    val result = super.visitSimpleFunction(declaration)
    insideComposable = wasInsideComposable
    return result
  }

  override fun visitConstructorCall(expression: IrConstructorCall): IrExpression {
    val isAnnotation = (expression.symbol.owner.parent as? IrClass)?.kind == ClassKind.ANNOTATION_CLASS
    if (isAnnotation) insideAnnotation++
    return try {
      super.visitConstructorCall(expression)
    } finally {
      if (isAnnotation) insideAnnotation--
    }
  }

  /**
   * Rewrites an inlined initialiser copy with this transformer, marked so [visitConst] wraps its
   * constants even when the reader is not composable, and anchored to the file that declares
   * [declaringProperty] rather than the visited one. Scoped rather than a flag because an
   * initialiser may contain a read that is inlined in turn; each level restores the anchor it
   * found, so the innermost declaration wins for its own constants.
   */
  private fun transformInlinedRead(inlined: IrExpression, declaringProperty: IrProperty?): IrExpression {
    inliningConstValRead++
    val outerFileName = currentFileName
    val outerFilePath = currentFilePath
    reanchorToDeclaringFile(declaringProperty)
    return try {
      inlined.transform(this, null)
    } finally {
      inliningConstValRead--
      currentFileName = outerFileName
      currentFilePath = outerFilePath
    }
  }

  /**
   * Points the key at the file holding the literal's text. An inlined initializer is a deep copy
   * that keeps the declaring file's offsets, so keying it with the reading file's name would
   * address no edit (and could collide with an unrelated literal there). Only files in this
   * compilation are accepted.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun reanchorToDeclaringFile(declaringProperty: IrProperty?) {
    if (!inlinedConstValKeyAnchorEnabled()) return
    val path = (declaringProperty?.parent as? IrFile)?.fileEntry?.name ?: return
    if (path == currentFilePath || path !in moduleFilePaths) return
    currentFilePath = path
    currentFileName = path.substringAfterLast('/')
  }

  override fun visitField(declaration: IrField): IrStatement {
    insideFieldInitializer++
    return try {
      super.visitField(declaration)
    } finally {
      insideFieldInitializer--
    }
  }

  @OptIn(UnsafeDuringIrConstructionAPI::class)
  override fun visitGetField(expression: IrGetField): IrExpression {
    val property = expression.symbol.owner.correspondingPropertySymbol?.owner
    inlinedConstValOrNull(property)?.let { return transformInlinedRead(it, property) }
    return super.visitGetField(expression)
  }

  @OptIn(UnsafeDuringIrConstructionAPI::class)
  override fun visitCall(expression: IrCall): IrExpression {
    // A property read reaches this pass either as a field access or as a getter call, depending on
    // what has lowered so far. The getter form is checked here because it has no `IrGetField`.
    val asPropertyGetter = expression.symbol.owner.correspondingPropertySymbol?.owner
    if (asPropertyGetter != null && expression.symbol.owner == asPropertyGetter.getter) {
      inlinedConstValOrNull(asPropertyGetter)?.let { return transformInlinedRead(it, asPropertyGetter) }
    }
    val rememberLike = isRememberLikeCall(expression.symbol.owner)
    if (rememberLike) insideRememberInit++
    return try {
      if (!rememberLike && isEffectCall(expression.symbol.owner)) visitEffectCall(expression) else super.visitCall(expression)
    } finally {
      if (rememberLike) insideRememberInit--
    }
  }

  /**
   * An effect's block runs once per launch, so its literals are left alone (like a `remember`
   * calculation) and their edits take the structural reload, which restarts the effect. The
   * effect's keys are read on every composition, so literal keys stay patchable.
   */
  private fun visitEffectCall(expression: IrCall): IrExpression {
    val block = expression.arguments.indexOfLast { arg ->
      arg is IrFunctionExpression || (arg as? IrTypeOperatorCall)?.argument is IrFunctionExpression
    }
    for (i in expression.arguments.indices) {
      val arg = expression.arguments[i] ?: continue
      if (i == block) insideRememberInit++
      try {
        expression.arguments[i] = arg.transform(this, null) as IrExpression
      } finally {
        if (i == block) insideRememberInit--
      }
    }
    return expression
  }

  private fun isEffectCall(callee: IrSimpleFunction): Boolean =
    callee.name.asString() in EFFECT_NAMES &&
      (callee.parent as? IrPackageFragment)?.packageFqName?.asString() == "androidx.compose.runtime"

  override fun visitConst(expression: IrConst): IrExpression {
    val reachableReader = insideComposable || inliningConstValRead > 0
    if (!available || !reachableReader || insideRememberInit > 0 || insideAnnotation > 0) return expression
    if (expression.startOffset < 0) return expression
    val value = expression.value ?: return expression

    // Skip near-certain control-flow and flag literals.
    when (value) {
      is Int -> if (value == 0 || value == 1) return expression
      is Long -> if (value == 0L || value == 1L) return expression
      is Boolean -> return expression
      is Char -> return expression
      else -> {}
    }

    val getter = when (value) {
      is String -> literalString
      is Int -> literalInt
      is Long -> literalLong
      is Float -> literalFloat
      is Double -> literalDouble
      else -> null
    } ?: return expression

    val key = "$currentFileName:${expression.startOffset}"
    wrappedLiterals++
    // The one site that stamps a key also records it, so the manifest cannot drift from the emitted
    // code.
    keysByFilePath.getOrPut(currentFilePath) { LinkedHashSet() }.add(key)
    return buildLookupCall(getter, key, expression)
  }

  /** `Interpreter.literalXxx(key, <originalConst>)`. */
  private fun buildLookupCall(
    getter: IrSimpleFunctionSymbol,
    key: String,
    original: IrConst,
  ): IrExpression {
    val call = IrCallImpl.fromSymbolOwner(original.startOffset, original.endOffset, getter)
    val owner = getter.owner
    for ((index, param) in owner.parameters.withIndex()) {
      when {
        param.kind == IrParameterKind.DispatchReceiver ->
          call.arguments[index] = IrGetObjectValueImpl(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, interpreterObject!!.defaultType, interpreterObject!!,
          )
        param.name.asString() == "key" ->
          call.arguments[index] = IrConstImpl.string(
            SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.stringType, key,
          )
        param.name.asString() == "default" ->
          call.arguments[index] = original
      }
    }
    return call
  }

  // ── Predicates ──

  /**
   * Composable context: the function has a value parameter of type
   * `androidx.compose.runtime.Composer` (the synthetic `$composer` the Compose IR phase appends to
   * every `@Composable` function and composable lambda). Falls back to the `@Composable` annotation
   * for anything not yet lowered.
   */
  private fun isComposableContext(fn: IrSimpleFunction): Boolean {
    if (fn.parameters.any { it.kind != IrParameterKind.DispatchReceiver && it.type.classFqName == COMPOSER_FQN }) {
      return true
    }
    return fn.annotationsCompat.any { it.type.classFqName == COMPOSABLE_FQN }
  }

  private fun isRememberLikeCall(callee: IrSimpleFunction): Boolean {
    if (callee.name.asString() !in REMEMBER_LIKE_NAMES) return false
    var p = callee.parent
    if (p is IrClass) p = p.parent // `Composer.cache` and friends: climb past the class.
    val pkg = (p as? IrPackageFragment)?.packageFqName?.asString() ?: return false
    return pkg == "androidx.compose.runtime" ||
      pkg == "androidx.compose.runtime.internal" ||
      pkg == "androidx.compose.runtime.saveable"
  }

  internal companion object {
    /**
     * Anchor an inlined constant-`val` read's key to the file that declares the `val`
     * ([reanchorToDeclaringFile]). On by default; the constant keeps the unanchored behaviour
     * reachable for bisecting and for the mutation arm of `InlinedConstValKeyAnchorTest`.
     */
    private const val INLINED_CONST_VAL_KEY_ANCHOR_ENABLED: Boolean = true

    /**
     * Test-only override of [INLINED_CONST_VAL_KEY_ANCHOR_ENABLED], following the same rule as
     * `ClassSplitter`'s guard overrides: read at call time and never cached, `"true"` / `"false"`
     * only, and anything else (in particular absent) defers to the constant, so a real build
     * (kotlinc or the Kotlin daemon, which never sees this property) behaves as the constant says.
     * Not a compiler-plugin option: its off state emits keys naming the wrong file.
     */
    private const val INLINED_CONST_VAL_KEY_ANCHOR_OVERRIDE_PROPERTY: String =
      "hotswan.test.inlinedConstValKeyAnchor"

    /** [INLINED_CONST_VAL_KEY_ANCHOR_ENABLED], or its [INLINED_CONST_VAL_KEY_ANCHOR_OVERRIDE_PROPERTY] override. */
    private fun inlinedConstValKeyAnchorEnabled(): Boolean =
      when (System.getProperty(INLINED_CONST_VAL_KEY_ANCHOR_OVERRIDE_PROPERTY)) {
        "true" -> true
        "false" -> false
        else -> INLINED_CONST_VAL_KEY_ANCHOR_ENABLED
      }

    private val INTERPRETER_RUNTIME_PKG: FqName =
      FqName("com.skydoves.compose.hotswan.interpreter.runtime")
    private val INTERPRETER_OBJECT_CLASS_ID: ClassId =
      ClassId(INTERPRETER_RUNTIME_PKG, Name.identifier("Interpreter"))

    private val COMPOSER_FQN: FqName = FqName("androidx.compose.runtime.Composer")
    private val COMPOSABLE_FQN: FqName = FqName("androidx.compose.runtime.Composable")

    /** Compose effects whose block's literals must not become patchable ([visitEffectCall]). */
    private val EFFECT_NAMES: Set<String> = setOf("LaunchedEffect", "DisposableEffect")

    /** Compose runtime calls whose literal arguments must not become patchable. */
    private val REMEMBER_LIKE_NAMES: Set<String> = setOf(
      "remember",
      "cache",
      "rememberSaveable",
      "rememberCoroutineScope",
      "rememberUpdatedState",
      "rememberInfiniteTransition",
      "produceState",
      "derivedStateOf",
      "mutableStateOf",
      "mutableStateListOf",
      "mutableStateMapOf",
      "key",
      "movableContentOf",
    )
  }
}
