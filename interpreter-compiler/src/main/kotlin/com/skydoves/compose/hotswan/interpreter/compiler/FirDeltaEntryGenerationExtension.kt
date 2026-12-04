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

import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.extensions.ExperimentalTopLevelDeclarationsGenerationApi
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension
import org.jetbrains.kotlin.fir.extensions.FirDeclarationPredicateRegistrar
import org.jetbrains.kotlin.fir.extensions.MemberGenerationContext
import org.jetbrains.kotlin.fir.extensions.predicate.LookupPredicate
import org.jetbrains.kotlin.fir.extensions.predicateBasedProvider
import org.jetbrains.kotlin.fir.plugin.createTopLevelFunction
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertyAccessorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/** The [GeneratedDeclarationKey] stamped on the synthesized delta entry. */
internal object HotSwanDeltaEntryKey : GeneratedDeclarationKey()

/**
 * Declares the install entry a reload delta image exports,
 * `fun com.skydoves.compose.hotswan.reload.delta.hotswanInstallDeltaV1(): Int`, whose body
 * [DeltaInstallEntryInjector] fills in IR. On Kotlin/Native the declaration must be in FIR metadata
 * to reach the klib the `-p dynamic_cache` build compiles from.
 *
 * The runtime finds it with `dlsym` on its mangled name (`HotSwanNativeDelta.ENTRY_SYMBOL`), so the
 * name is fixed (`@CName` does not survive `dynamic_cache`); `V1` makes a shape change a resolve
 * failure. Because the name is fixed, only one source-set fragment may generate it (see
 * [moduleQualifies]); otherwise Kotlin/Native would emit only one of two same-identity klib files.
 *
 * `-Xfile-to-cache` selects this generated file (recorded in the klib by its package-relative path)
 * instead of the edited `.kt`, which works because the entry carries deep copies of the bodies;
 * naming both could bind the baseline copy and render stale. A per-file cache builds one file, so a
 * delta only carries declarations from one source file.
 *
 * Off unless the `deltaInstallDecls` option is passed (only delta builds do). The
 * `@ExperimentalTopLevelDeclarationsGenerationApi` opt-in (KT-66735) disables incremental
 * compilation for such a module, which a one-shot delta build does not mind.
 */
internal class FirDeltaEntryGenerationExtension(
  session: FirSession,
  /**
   * The bare FQN (no parameter signature) of the one declaration elected to own the entry
   * ([entryOwnerOf] over the requested set), or null when the feature is off. One name rather than
   * the set; see [moduleQualifies].
   */
  private val entryOwnerFqName: String?,
) : FirDeclarationGenerationExtension(session) {

  private val composablePredicate = LookupPredicate.create { annotated(COMPOSABLE_FQN) }

  override fun FirDeclarationPredicateRegistrar.registerPredicates() {
    if (entryOwnerFqName != null) register(composablePredicate)
  }

  /**
   * True iff this FIR session should generate the entry: it declares the elected owner
   * ([entryOwnerOf]).
   *
   * The predicate provider is session-local and the option reaches every module, so qualifying on
   * "any requested name" could generate the fixed symbol in several fragments or modules. Electing
   * one name makes exactly one fragment qualify; in IR the fragments form one module, so the entry
   * still installs every carried declaration.
   *
   * Matching is by FQN only (parameter types are not reliably resolved yet; the IR half checks
   * them). An `expect` / `actual` pair in two fragments of one compile would still qualify both and
   * fail loudly with a redeclaration error.
   */
  private fun moduleQualifies(): Boolean {
    val owner = entryOwnerFqName ?: return false
    return session.predicateBasedProvider.getSymbolsByPredicate(composablePredicate)
      .any { owner in declaredFqNamesOf(it) }
  }

  /**
   * Every FQN a subject key could name [symbol] by. FIR gives accessors the synthetic
   * `special.accessor` id, so their names are rebuilt from the property as `<get-Name>` /
   * `<set-Name>`; a property symbol answers for both accessors. Unknown kinds yield nothing (the
   * module does not qualify).
   */
  private fun declaredFqNamesOf(symbol: FirBasedSymbol<*>): List<String> = runCatching {
    when (symbol) {
      is FirNamedFunctionSymbol -> listOf(symbol.callableId.asSingleFqName().asString())
      is FirPropertyAccessorSymbol ->
        listOfNotNull(accessorFqNameOf(symbol.propertySymbol, isSetter = symbol.isSetter))
      is FirPropertySymbol -> listOfNotNull(
        accessorFqNameOf(symbol, isSetter = false),
        accessorFqNameOf(symbol, isSetter = true),
      )
      else -> emptyList()
    }
  }.getOrElse { emptyList() }

  /** `pkg.<get-Name>` / `pkg.Class.<set-Name>`: how IR spells [property]'s accessor. */
  private fun accessorFqNameOf(property: FirPropertySymbol, isSetter: Boolean): String? {
    val id = property.callableId ?: return null
    val accessor = if (isSetter) "<set-${id.callableName}>" else "<get-${id.callableName}>"
    val container = id.asSingleFqName().parent()
    return if (container.isRoot) accessor else "${container.asString()}.$accessor"
  }

  @OptIn(ExperimentalTopLevelDeclarationsGenerationApi::class)
  override fun getTopLevelCallableIds(): Set<CallableId> =
    if (moduleQualifies()) setOf(ENTRY_CALLABLE_ID) else emptySet()

  /**
   * The entry lives in a package no user source declares, which Fir2Ir would reject ("Module
   * doesn't contain package ..."). Report the package exactly when something is generated into it.
   */
  @OptIn(ExperimentalTopLevelDeclarationsGenerationApi::class)
  override fun hasPackage(packageFqName: FqName): Boolean =
    packageFqName == DELTA_PKG && moduleQualifies()

  @OptIn(ExperimentalTopLevelDeclarationsGenerationApi::class)
  override fun generateFunctions(
    callableId: CallableId,
    context: MemberGenerationContext?,
  ): List<FirNamedFunctionSymbol> {
    if (callableId != ENTRY_CALLABLE_ID || !moduleQualifies()) return emptyList()
    // Zero-argument, `Int`-returning, top-level: the shape `HotSwanNativeDelta` casts the `dlsym`
    // address to (`CFunction<() -> Int>`) and the mangled symbol above encodes.
    // `containingFileName` keeps the file out of K2's shared default `__GENERATED__CALLABLES__.kt`,
    // which Kotlin/Native collapses when two klib files share a (package, fileName) identity.
    val function = createTopLevelFunction(
      HotSwanDeltaEntryKey,
      callableId,
      session.builtinTypes.intType.coneType,
      containingFileName = ENTRY_FN_NAME,
    )
    return listOf(function.symbol)
  }

  internal companion object {
    /** The package the delta entry lives in, mirrored by `HotSwanNativeDelta.ENTRY_SYMBOL`. */
    val DELTA_PKG: FqName = FqName("com.skydoves.compose.hotswan.reload.delta")

    /** The entry's simple name. Versioned (`V1`) so a shape change becomes a resolve failure. */
    const val ENTRY_FN_NAME: String = "hotswanInstallDeltaV1"

    /** `com.skydoves.compose.hotswan.reload.delta.hotswanInstallDeltaV1`. */
    val ENTRY_CALLABLE_ID: CallableId = CallableId(DELTA_PKG, Name.identifier(ENTRY_FN_NAME))

    /** The entry's fully-qualified name, as the IR half looks it up. */
    const val ENTRY_FQ_NAME: String = "com.skydoves.compose.hotswan.reload.delta.$ENTRY_FN_NAME"

    private val COMPOSABLE_FQN: FqName = FqName("androidx.compose.runtime.Composable")

    /**
     * The bare FQN of a `"<fqName>(<paramTypeFqNames>)"` subject key, cut at the first `(`, which a
     * Kotlin FQN cannot contain.
     */
    fun bareFqNameOf(subjectKey: String): String = subjectKey.substringBefore('(').trim()

    /**
     * Elects the one declaration whose fragment hosts the entry.
     *
     * A pure function of the requested set (the canonical minimum of the bare FQNs), so every
     * fragment and every module reaches the same answer independently, and any ordering of the set
     * elects the same owner. See [moduleQualifies].
     *
     * Blank names are dropped: a malformed option value (`";"`, a stray separator) must not elect
     * an owner nothing can declare, which would silently disable the whole delta.
     */
    fun entryOwnerOf(subjectKeys: List<String>): String? =
      subjectKeys.map { bareFqNameOf(it) }.filter { it.isNotEmpty() }.minOrNull()
  }
}
