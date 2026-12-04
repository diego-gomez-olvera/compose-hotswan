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

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.declarations.buildVariable
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCatchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTryImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.getPackageFragment
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Lets an instrumented iOS entry host HotSwan without source changes. At IR level,
 *
 * ```kotlin
 * fun MainViewController(): UIViewController = ComposeUIViewController { App() }
 * ```
 *
 * becomes
 *
 * ```kotlin
 * fun MainViewController(): UIViewController =
 *     hotSwanHostInReloadContainer(
 *         hotSwanComposeUIViewController { App() }, "Main_iosKt", "MainViewController",
 *     )
 * ```
 *
 * `hotSwanComposeUIViewController` (from `hotswan-ios`) wraps the content in `HotSwanReloadableRoot`, and the container
 * polls for a delivered reload framework, `dlopen`s it and swaps the root. The facade and entry-function names are
 * derived here ([entryFacadeClassName], [enclosingEntryFunctionName]), so the app needs no Swift. The wrap is built around
 * the call site rather than inside `hotSwanComposeUIViewController`, whose content lambda's source-offset key sits above
 * every `rememberSaveable` slot and must not move. For a re-invokable entry the body is also wrapped in a throw
 * containment ([containEntryBodyThrows]).
 *
 * Both the single-content and the `configure`-carrying form are swapped when `hotswan-ios` offers an overload of the same
 * arity; arguments are matched as supplied, since omitted defaults are still null slots at this phase. The content
 * lambda moves unchanged (both functions take `content: @Composable () -> Unit`), which only works before Compose's IR
 * lowering. Without `hotswan-ios` on the classpath every call is left unchanged. Installed only with
 * `injectIosReloadableRoot=true`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
@Suppress("DEPRECATION_ERROR", "DEPRECATION")
public class ComposeEntryRootWrapper(
  pluginContext: IrPluginContext,
  /** The module's `@HotSwanExitRegistrarFn` registrars, called first at the swapped entry; empty means none. */
  private val exitRegistrars: List<IrSimpleFunctionSymbol> = emptyList(),
  /** Every bail-out that loses the user's reload entry is reported here instead of surfacing only in a device log. */
  private val messages: MessageCollector,
) : IrElementTransformerVoid() {

  internal companion object {
    private const val COMPOSE_UI_WINDOW_PACKAGE = "androidx.compose.ui.window"
    private const val HOTSWAN_IOS_PACKAGE = "com.skydoves.compose.hotswan.ios"
    private const val SOURCE_CALLEE = "ComposeUIViewController"
    private const val TARGET_CALLEE = "hotSwanComposeUIViewController"

    /** The auto-container host (`HotSwanAutoContainer.kt`); its 3-argument overload also takes the entry function's name. */
    private const val HOST_CONTAINER_CALLEE = "hotSwanHostInReloadContainer"

    /**
     * The `catch` arm of [containEntryBodyThrows] (`HotSwanEntryThrowContainment.kt`). Exactly one `Regular` parameter, so
     * the injected call never depends on default-argument lowering.
     */
    private const val ENTRY_BODY_CONTAINMENT_CALLEE = "hotSwanContainEntryBodyThrow"

    /** The injected catch parameter: `$`-prefixed so it cannot collide with a user identifier. */
    private const val CAUGHT_ENTRY_THROWABLE = "\$hotSwanEntryThrowable"

    /**
     * The name of the top-level function (or property) holding the `ComposeUIViewController` call, or null for any other
     * enclosing declaration (only top-level ones are exported on the file facade). A warm restart invokes the entry in the
     * reload image as an ObjC class method whose selector Kotlin/Native derives from this name; without it the container
     * can only guess (`mainViewController`, the facade stem, `*ViewController` selectors) and misses entries such as
     * `ComposeEntryPoint`.
     */
    internal fun enclosingEntryFunctionName(function: IrSimpleFunction): String? {
      val property = function.correspondingPropertySymbol?.owner
      if (property != null) {
        return if (property.parent is IrFile) property.name.asString() else null
      }
      return if (function.parent is IrFile) function.name.asString() else null
    }

    /**
     * The file-facade class name Kotlin/Native exports a file's top-level functions on (`main.ios.kt` to `Main_iosKt`),
     * following `PackagePartClassUtils.getFilePartShortName`: drop the last extension, replace non-alphanumerics with `_`,
     * capitalize (or prefix `_` before a digit), append `Kt`.
     */
    internal fun entryFacadeClassName(filePath: String): String {
      val fileName = filePath.substringAfterLast('/').substringAfterLast('\\')
      // `FileUtil.getNameWithoutExtension` strips only the last extension: `main.ios.kt` becomes `main.ios`.
      val stem = if (fileName.contains('.')) fileName.substringBeforeLast('.') else fileName
      if (stem.isEmpty()) return "_Kt"
      val sanitized = stem.map { c -> if (c.isLetter() || c.isDigit()) c else '_' }.joinToString("")
      val head = if (sanitized.first().isDigit()) {
        "_$sanitized"
      } else {
        sanitized.replaceFirstChar { it.uppercaseChar() }
      }
      return head + "Kt"
    }
  }

  /** Built-in types and `IrFactory` for [containEntryBodyThrows] ([pluginContext] is not retained). */
  private val irBuiltIns = pluginContext.irBuiltIns

  /** The `String` type, for `IrConst` strings. */
  private val stringType = irBuiltIns.stringType

  /** `platform.UIKit.UIViewController`; its symbol is null on non-Apple compiles, which skips the return-type check. */
  private val uiViewControllerFqName = FqName("platform.UIKit.UIViewController")

  // Resolved lazily, like the lookups below: eager resolution would deserialize UIKit metadata in every compile.
  @Suppress("DEPRECATION_ERROR", "DEPRECATION")
  private val uiViewControllerSymbol by lazy(LazyThreadSafetyMode.NONE) {
    runCatching { pluginContext.referenceClass(ClassId.topLevel(uiViewControllerFqName)) }.getOrNull()
  }

  /**
   * `hotSwanHostInReloadContainer` overloads by `Regular`-parameter count, so an older `hotswan-ios` without the
   * entry-function argument still gets a container. Empty means no container: the pass only swaps the entry.
   */
  private val hostContainerByArity: Map<Int, IrSimpleFunctionSymbol> by lazy(LazyThreadSafetyMode.NONE) {
    pluginContext.referenceFunctions(
      CallableId(FqName(HOTSWAN_IOS_PACKAGE), Name.identifier(HOST_CONTAINER_CALLEE)),
    ).associateBy { sym -> sym.owner.parameters.count { it.kind == IrParameterKind.Regular } }
  }

  /**
   * `hotSwanContainEntryBodyThrow(t: Throwable)`; null skips the body wrap. Not reported separately: it ships with
   * [HOST_CONTAINER_CALLEE], whose absence is already reported.
   */
  private val entryBodyContainment: IrSimpleFunctionSymbol? by lazy(LazyThreadSafetyMode.NONE) {
    pluginContext.referenceFunctions(
      CallableId(FqName(HOTSWAN_IOS_PACKAGE), Name.identifier(ENTRY_BODY_CONTAINMENT_CALLEE)),
    ).firstOrNull { sym -> sym.owner.parameters.count { it.kind == IrParameterKind.Regular } == 1 }
  }

  /**
   * Entries marked by [markEntryForThrowContainment] during [visitCall] and wrapped in [visitSimpleFunction] once their
   * body is fully transformed. Identity-keyed, since IR declarations have no meaningful `hashCode`.
   */
  private val entriesToContain: MutableSet<IrSimpleFunction> =
    java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

  /** The current file's facade, the container's `entryFacade` ([IrCall] carries no file reference). */
  private var currentFacade: String? = null

  /**
   * The innermost enclosing top-level declaration's name, the container's `entryFunction`. Saved and restored, so a call
   * nested in a lambda or local function still attributes to the top-level entry.
   */
  private var currentEntryFunction: String? = null

  /** The file being transformed, needed to turn an [IrCall]'s offset into a `file:line:column`. */
  private var currentFile: IrFile? = null

  /** The innermost enclosing top-level declaration, for the entry-shape check; same save/restore semantics. */
  private var currentEntryDeclaration: IrSimpleFunction? = null

  override fun visitFile(declaration: IrFile): IrFile {
    val previous = currentFacade
    val previousFile = currentFile
    currentFacade = entryFacadeClassName(declaration.fileEntry.name)
    currentFile = declaration
    val result = super.visitFile(declaration)
    currentFacade = previous
    currentFile = previousFile
    return result
  }

  override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
    val previous = currentEntryFunction
    val previousDeclaration = currentEntryDeclaration
    val name = enclosingEntryFunctionName(declaration)
    currentEntryFunction = name ?: previous
    currentEntryDeclaration = if (name != null) declaration else previousDeclaration
    val result = super.visitSimpleFunction(declaration)
    // Wrap after the body is fully transformed; drained so each entry is wrapped once.
    if (entriesToContain.remove(declaration)) containEntryBodyThrows(declaration)
    currentEntryFunction = previous
    currentEntryDeclaration = previousDeclaration
    return result
  }

  /** `hotSwanComposeUIViewController` overloads by `Regular`-parameter count; empty without `hotswan-ios`. */
  private val hotSwanEntryByArity: Map<Int, IrSimpleFunctionSymbol> by lazy(LazyThreadSafetyMode.NONE) {
    val callableId = CallableId(
      packageName = FqName(HOTSWAN_IOS_PACKAGE),
      callableName = Name.identifier(TARGET_CALLEE),
    )
    pluginContext.referenceFunctions(callableId).associateBy { sym ->
      sym.owner.parameters.count { it.kind == IrParameterKind.Regular }
    }
  }

  override fun visitCall(expression: IrCall): IrExpression {
    // Transform children first, then decide whether this call is an entry to swap.
    val call = super.visitCall(expression) as IrCall
    // Any other call is the normal case and stays silent.
    val args = matchedComposeEntryArgs(call) ?: return call

    // This is the app's Compose entry: every bail-out below leaves it without reload support, so each one is reported.
    val target = hotSwanEntryByArity[args.size]
    if (target == null) {
      report(
        CompilerMessageSeverity.STRONG_WARNING,
        "found this app's Compose entry (`$SOURCE_CALLEE`) but could not resolve a matching " +
          "`$TARGET_CALLEE` overload taking ${args.size} argument(s), so the entry was LEFT UNWRAPPED and " +
          "iOS hot reload is OFF for it: nothing installs `HotSwanReloadableRoot`, and a delivered reload " +
          "framework has no entry the container can re-invoke. " +
          if (hotSwanEntryByArity.isEmpty()) {
            "The `hotswan-ios` library is not on this compilation's classpath — add it to the module that " +
              "declares the entry."
          } else {
            "`hotswan-ios` IS on the classpath but only offers " +
              "${hotSwanEntryByArity.keys.sorted().joinToString("/")}-argument overload(s) — a HotSwan " +
              "version skew; align `hotswan-ios` with the compiler plugin."
          },
        call.sourceLocation(),
      )
      return call
    }
    val swapped = swap(call, args, target)
    if (swapped == null) {
      report(
        CompilerMessageSeverity.STRONG_WARNING,
        "found this app's Compose entry (`$SOURCE_CALLEE`) and resolved `$TARGET_CALLEE`, but their " +
          "parameter shapes did not line up, so the entry was LEFT UNWRAPPED and iOS hot reload is OFF for " +
          "it. This is a HotSwan compiler/runtime version skew, not something to fix in your code — align " +
          "`hotswan-ios` with the compiler plugin version.",
        call.sourceLocation(),
      )
      return call
    }
    // Check that the entry is a shape the reload container can call back.
    reportEntryShape(call)
    // For exactly that shape, arm the entry-body throw containment.
    markEntryForThrowContainment()
    return swapped
  }

  /**
   * Marks [currentEntryDeclaration] for the body wrap when it is exactly the shape a warm restart re-invokes: top-level,
   * without value parameters, and returning exactly the handler's type (the `catch` value becomes the entry's return
   * value, so a narrower return is declined rather than coerced). An unresolvable handler declines too.
   */
  private fun markEntryForThrowContainment() {
    val entry = currentEntryDeclaration ?: return
    val handler = entryBodyContainment ?: return
    if (entry.parameters.any { it.kind != IrParameterKind.DispatchReceiver }) return
    val handlerReturn = handler.owner.returnType.classOrNull?.owner?.fqNameWhenAvailable ?: return
    if (handlerReturn != entry.returnType.classOrNull?.owner?.fqNameWhenAvailable) return
    entriesToContain += entry
  }

  /**
   * Moves the entry's body into `try { ... } catch (t: Throwable) { return hotSwanContainEntryBodyThrow(t) }`.
   *
   * A Kotlin exception escaping a non-`@Throws` function exported to Objective-C aborts the process
   * (`Kotlin_ObjCExport_trapOnUndeclaredException`), and during a warm restart that happens inside the reload image, out
   * of the container's reach. `hotSwanContainEntryThrow` already catches inside `hotSwanComposeUIViewController { ... }`,
   * but not a throw from the app's own statements before it (`startKoin { }`, a DI graph). In a reload image the handler
   * records the reason and returns a throwaway view controller, and the container abandons the framework; at baseline it
   * rethrows, so a real startup crash still crashes.
   *
   * Not `@Throws`: that removes the plain selector the app's Swift calls. Not a generated `@Throws` twin: declarations
   * added by an `IrGenerationExtension` never reach the ObjC export, which is built from frontend descriptors. Not a
   * lambda wrap: reparenting the content lambda would move every `rememberSaveable` key. The `try` adds no declaration
   * and moves no statement, so keys and `return` targets are unchanged. Bodies that are neither a block nor a single
   * expression, or are empty, are left alone.
   */
  private fun containEntryBodyThrows(entry: IrSimpleFunction) {
    val handler = entryBodyContainment ?: return
    val handlerParamIndex = handler.owner.parameters.withIndex()
      .singleOrNull { it.value.kind == IrParameterKind.Regular }?.index ?: return
    val body = entry.body ?: return
    val startOffset = body.startOffset
    val endOffset = body.endOffset
    // Normalize to statements: an expression body becomes `return <expr>`, matching a source-level try/catch body.
    val originalStatements: List<IrStatement> = when (body) {
      is IrExpressionBody -> listOf(
        IrReturnImpl(startOffset, endOffset, irBuiltIns.nothingType, entry.symbol, body.expression),
      )
      is IrBlockBody -> body.statements.toList()
      else -> return
    }
    if (originalStatements.isEmpty()) return

    val caught = buildVariable(
      parent = entry,
      startOffset = startOffset,
      endOffset = endOffset,
      origin = IrDeclarationOrigin.CATCH_PARAMETER,
      name = Name.identifier(CAUGHT_ENTRY_THROWABLE),
      type = irBuiltIns.throwableType,
    )
    val contained = IrCallImpl.fromSymbolOwner(startOffset, endOffset, handler).apply {
      type = handler.owner.returnType
      arguments[handlerParamIndex] =
        IrGetValueImpl(startOffset, endOffset, irBuiltIns.throwableType, caught.symbol)
    }
    entry.body = irBuiltIns.irFactory.createBlockBody(startOffset, endOffset).apply {
      statements += IrTryImpl(
        startOffset,
        endOffset,
        irBuiltIns.unitType,
        IrBlockImpl(startOffset, endOffset, irBuiltIns.unitType, null, originalStatements),
        listOf(
          IrCatchImpl(
            startOffset,
            endOffset,
            caught,
            IrReturnImpl(startOffset, endOffset, irBuiltIns.nothingType, entry.symbol, contained),
          ),
        ),
        null,
      )
    }
  }

  /**
   * Reports at compile time an entry the warm restart cannot re-invoke. The container calls the entry as a zero-argument
   * ObjC class method on `<FileStem>Kt` and embeds the result only if it is a `UIViewController`, so the entry must be
   * top-level, take no value parameters, and return a `UIViewController`; otherwise the failure would only show as a
   * device log line after a successful-looking delivery. `STRONG_WARNING`, not `ERROR`: debug tooling must never fail a
   * build, but the message must survive `-nowarn`. `@Throws` entries are fine: the `NSError**` is not a Kotlin parameter.
   */
  private fun reportEntryShape(call: IrCall) {
    val entry = currentEntryDeclaration
    if (entry == null) {
      // No enclosing top-level declaration: the entry is not exported on the file facade.
      report(
        CompilerMessageSeverity.STRONG_WARNING,
        "this `$SOURCE_CALLEE` entry is not declared at the TOP LEVEL of its file. HotSwan's iOS warm " +
          "restart re-invokes the entry as a zero-argument Objective-C class method on the file-facade " +
          "class `${currentFacade ?: "<FileStem>Kt"}`, and only top-level declarations are exported there — " +
          "so after a reload the framework is delivered and nothing swaps (the container falls back to " +
          "guessing a selector). Move the entry to a top-level " +
          "`fun MainViewController(): UIViewController = $SOURCE_CALLEE { App() }`.",
        call.sourceLocation(),
      )
      return
    }
    val valueParams = entry.parameters.count { it.kind != IrParameterKind.DispatchReceiver }
    val returnClass = entry.returnType.classOrNull?.owner
    val returnsViewController = uiViewControllerSymbol == null || returnClass.isUIViewController()
    if (valueParams == 0 && returnsViewController) return

    val found = buildString {
      append(if (valueParams == 0) "no parameters" else "$valueParams parameter(s)")
      append(", returning `")
      // Not `entry.returnType.toString()`: it does not exist on the 2.3.21 consumer floor (`ConsumerFloorLinkageTest`).
      append(returnClass?.fqNameWhenAvailable?.asString() ?: (entry.returnType as Any).toString())
      append('`')
    }
    report(
      CompilerMessageSeverity.STRONG_WARNING,
      "the Compose entry `${entry.name.asString()}` cannot be re-invoked by HotSwan's iOS warm restart. " +
        "A reload `dlopen`s a fresh framework and calls the entry there as a ZERO-ARGUMENT Objective-C " +
        "class method on the file-facade class `${currentFacade ?: "<FileStem>Kt"}`, embedding the result " +
        "only if it is a `${uiViewControllerFqName.asString()}`. Required shape: a TOP-LEVEL function with " +
        "NO value parameters returning a `UIViewController`, e.g. " +
        "`fun MainViewController(): UIViewController = $SOURCE_CALLEE { App() }`. Found: $found. " +
        (
          if (valueParams > 0) {
            "A parameter becomes a selector argument the reload has no way to supply across the image " +
              "boundary — if the entry genuinely needs arguments, build the baseline yourself and pass it " +
              "in via `hotSwanReloadContainerViewController(entryFacade:baseline:)`, noting that this " +
              "fixes the BASELINE only and reload still needs a zero-argument entry. "
          } else {
            ""
          }
          ) +
        "Left as-is, the reload framework is delivered and `dlopen`ed and then NOTHING swaps: the host " +
        "reports a successful delivery while the screen stays stale.",
      entry.sourceLocation() ?: call.sourceLocation(),
    )
  }

  /** Whether [this] is `platform.UIKit.UIViewController` or a subclass of it (the `-isKindOfClass:` test). */
  private fun IrClass?.isUIViewController(): Boolean {
    val target = uiViewControllerFqName.asString()
    // Deduplicated by identity: anonymous classes have no fqName, and the walk must stay bounded.
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<IrClass, Boolean>())
    val queue = ArrayDeque<IrClass>()
    if (this != null) queue += this
    while (queue.isNotEmpty()) {
      val cls = queue.removeFirst()
      if (!seen.add(cls)) continue
      if (cls.fqNameWhenAvailable?.asString() == target) return true
      cls.superTypes.forEach { st -> st.classOrNull?.owner?.let { queue += it } }
    }
    return false
  }

  /** `<file>:<line>:<column>` for [this] IR node, or null when the file is unknown. */
  private fun IrElement.sourceLocation(): CompilerMessageSourceLocation? {
    val file = currentFile ?: return null
    return runCatching {
      val entry = file.fileEntry
      CompilerMessageLocation.create(
        entry.name,
        entry.getLineNumber(startOffset) + 1,
        entry.getColumnNumber(startOffset) + 1,
        null,
      )
    }.getOrNull()
  }

  private fun report(
    severity: CompilerMessageSeverity,
    message: String,
    location: CompilerMessageSourceLocation?,
  ) {
    runCatching { messages.report(severity, "[HotSwan v2] $message", location) }
  }

  /**
   * The supplied `Regular` arguments of a `androidx.compose.ui.window.ComposeUIViewController` call in parameter order
   * (`[content]` or `[configure, content]`), or `null` for any other call.
   */
  private fun matchedComposeEntryArgs(call: IrCall): List<IrExpression>? {
    val owner = call.symbol.owner
    if (owner.name.asString() != SOURCE_CALLEE) return null
    if (owner.getPackageFragment().packageFqName.asString() != COMPOSE_UI_WINDOW_PACKAGE) return null
    val supplied = owner.parameters.withIndex()
      .filter { (index, param) -> param.kind == IrParameterKind.Regular && call.arguments[index] != null }
      .map { (index, _) -> call.arguments[index]!! }
    return supplied.takeIf { it.size in 1..2 }
  }

  /**
   * Builds `hotSwanComposeUIViewController(<args>)` with [args] copied positionally (both share the parameter order) and
   * the original result type, then hosts it; `null` when the arities differ.
   */
  private fun swap(
    call: IrCall,
    args: List<IrExpression>,
    target: IrSimpleFunctionSymbol,
  ): IrExpression? {
    val targetRegularIndices = target.owner.parameters.withIndex()
      .filter { it.value.kind == IrParameterKind.Regular }.map { it.index }
    if (targetRegularIndices.size != args.size) return null
    val swapped = IrCallImpl.fromSymbolOwner(call.startOffset, call.endOffset, target).apply {
      type = call.type
      targetRegularIndices.forEachIndexed { i, targetIndex -> arguments[targetIndex] = args[i] }
    }
    // Host the entry in the warm-restart reload container, so a plugin-only app needs no Swift.
    val hosted = hostInReloadContainer(call, swapped)
    if (hosted == null) {
      // Root-wrapped, so the socket fast path works, but nothing consumes a delivered framework: degraded, not dead.
      report(
        CompilerMessageSeverity.WARNING,
        "this app's Compose entry was root-wrapped, but the warm-restart CONTAINER " +
          "(`$HOST_CONTAINER_CALLEE`) could not be injected" +
          (if (currentFacade == null) " (the file facade could not be derived)" else "") +
          ", so a delivered reload framework will have nothing to consume it and iOS reload falls back to " +
          "a full restart. This normally means `hotswan-ios` predates the auto-container — upgrade it to " +
          "match the compiler plugin version.",
        call.sourceLocation(),
      )
    }
    val entry = hosted ?: swapped
    // Wrap the entry in `{ reg1(); reg2(); ...; <entry> }` so every EXIT target is registered when the entry is created,
    // before the composition and the reload socket. Registration is idempotent, so a warm restart may repeat it.
    if (exitRegistrars.isEmpty()) return entry
    return IrBlockImpl(call.startOffset, call.endOffset, call.type).apply {
      exitRegistrars.forEach { reg ->
        statements += IrCallImpl.fromSymbolOwner(call.startOffset, call.endOffset, reg).apply {
          type = reg.owner.returnType
        }
      }
      statements += entry
    }
  }

  /**
   * Wraps [swapped] in `hotSwanHostInReloadContainer(<swapped>, "<facade>"[, "<entryFunction>"])`. Done here rather than
   * inside `hotSwanComposeUIViewController`, whose content lambda's source-offset key is an ancestor of every
   * `rememberSaveable` slot in the app. Returns `null` (bare swapped call) when `hotswan-ios` has no container or the
   * facade is unknown.
   */
  private fun hostInReloadContainer(call: IrCall, swapped: IrCall): IrExpression? {
    val facade = currentFacade ?: return null
    // Prefer the 3-argument overload (an exact entry selector); fall back to 2 arguments for an older `hotswan-ios` or a
    // non-top-level entry.
    val entryFunction = currentEntryFunction
    val host = hostContainerByArity[3]?.takeIf { entryFunction != null }
      ?: hostContainerByArity[2]
      ?: return null
    val hostRegularIndices = host.owner.parameters.withIndex()
      .filter { it.value.kind == IrParameterKind.Regular }.map { it.index }
    if (hostRegularIndices.size !in 2..3) return null
    return IrCallImpl.fromSymbolOwner(call.startOffset, call.endOffset, host).apply {
      // The host returns the same type as the original call.
      type = call.type
      arguments[hostRegularIndices[0]] = swapped
      arguments[hostRegularIndices[1]] =
        IrConstImpl.string(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, stringType, facade)
      if (hostRegularIndices.size == 3) {
        arguments[hostRegularIndices[2]] =
          IrConstImpl.string(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, stringType, entryFunction.orEmpty())
      }
    }
  }
}
