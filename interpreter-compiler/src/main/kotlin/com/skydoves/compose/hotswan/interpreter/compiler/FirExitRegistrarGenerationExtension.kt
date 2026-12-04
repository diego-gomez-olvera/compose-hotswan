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
import org.jetbrains.kotlin.fir.expressions.builder.buildAnnotation
import org.jetbrains.kotlin.fir.expressions.impl.FirEmptyAnnotationArgumentMapping
import org.jetbrains.kotlin.fir.extensions.ExperimentalTopLevelDeclarationsGenerationApi
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension
import org.jetbrains.kotlin.fir.extensions.FirDeclarationPredicateRegistrar
import org.jetbrains.kotlin.fir.extensions.MemberGenerationContext
import org.jetbrains.kotlin.fir.extensions.predicate.LookupPredicate
import org.jetbrains.kotlin.fir.extensions.predicateBasedProvider
import org.jetbrains.kotlin.fir.moduleData
import org.jetbrains.kotlin.fir.plugin.createTopLevelFunction
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.builder.buildResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/** The [GeneratedDeclarationKey] stamped on the synthesized registrar. */
internal object HotSwanExitRegistrarKey : GeneratedDeclarationKey()

/**
 * Generates a module's exit registrar when it has exit targets but no hand-declared
 * `@HotSwanExitRegistrarFn`. The app entry calls each dependency's registrar (found through
 * `exit-registrars.json`) so every module's exit targets are registered; [ComposableThunkInjector]
 * fills the generated function's body. It is declared in FIR because only FIR declarations reach
 * the metadata a downstream `referenceFunctions` can see.
 *
 * Name: `com.skydoves.compose.hotswan.reload.generated.hotSwanGeneratedExitRegistrar_<hash>`,
 * hashing `"<compilationModuleName>|<sessionModuleName>"`: the compilation name distinguishes
 * Gradle modules (KMP source-set fragments share names like `<commonMain>`), and the session name
 * distinguishes fragments of one compile. The containing file carries the same hash
 * ([generateFunctions]).
 *
 * Runs only when [enabled]. The `@ExperimentalTopLevelDeclarationsGenerationApi` opt-in (KT-66735)
 * disables incremental compilation for modules that get a registrar.
 */
internal class FirExitRegistrarGenerationExtension(
  session: FirSession,
  private val enabled: Boolean,
  /**
   * Blanket exit marking, threaded from `reloadAdapterBlanket`. When `true` the module also
   * qualifies on any `@Composable` declaration, because the IR injector then collects every
   * eligible `@Composable` as an exit target. Default `false`: only `@ComposableThunk` qualifies
   * and the extra predicate is not registered.
   */
  private val blanket: Boolean = false,
  /**
   * The compilation's module name (`CommonConfigurationKeys.MODULE_NAME`, e.g.
   * `shared_iosSimulatorArm64`), the build-stable per-Gradle-module part of the registrar name (see
   * "Naming" above). Null falls back to the session name alone.
   */
  private val compilationModuleName: String? = null,
) : FirDeclarationGenerationExtension(session) {

  private val thunkPredicate = LookupPredicate.create { annotated(COMPOSABLE_THUNK_FQN) }
  private val registrarPredicate = LookupPredicate.create { annotated(REGISTRAR_FN_FQN) }

  /** Blanket-mode qualification: any `@Composable` declaration makes the module exit-bearing. */
  private val composablePredicate = LookupPredicate.create { annotated(COMPOSABLE_FQN) }

  /**
   * A `@Serializable` class also qualifies a module, because the registrar also registers domain
   * types (`hotSwanRegisterDomainType(X.serializer())`) so a warm restart can rebuild routes and
   * state; a `:navigation` module may declare nothing else.
   */
  private val serializablePredicate = LookupPredicate.create { annotated(SERIALIZABLE_FQN) }

  override fun FirDeclarationPredicateRegistrar.registerPredicates() {
    register(thunkPredicate)
    register(registrarPredicate)
    register(serializablePredicate)
    if (blanket) register(composablePredicate)
  }

  /** The synthesized registrar's stable, per-module name (see "Naming" in the class KDoc). */
  private val generatedCallableId: CallableId by lazy {
    val sessionName = session.moduleData.name.asString()
    // The compilation name makes it unique across modules; the session name keeps two qualifying
    // fragments of the same compile apart.
    val uniqueKey = compilationModuleName?.let { "$it|$sessionName" } ?: sessionName
    val moduleHash = Integer.toHexString(uniqueKey.hashCode())
    CallableId(GENERATED_PKG, Name.identifier(GENERATED_FN_PREFIX + moduleHash))
  }

  /**
   * True iff this module gets a synthesized registrar: the feature is [enabled], the module has at
   * least one exit target (a `@ComposableThunk`, any `@Composable` under [blanket], or a
   * `@Serializable` domain type), and it has no hand-declared `@HotSwanExitRegistrarFn`, which the
   * injector fills instead.
   */
  private fun moduleQualifies(): Boolean {
    if (!enabled) return false
    val provider = session.predicateBasedProvider
    val hasExitTargets = provider.getSymbolsByPredicate(thunkPredicate).isNotEmpty() ||
      (blanket && provider.getSymbolsByPredicate(composablePredicate).isNotEmpty()) ||
      // ...or only domain types; see [serializablePredicate].
      provider.getSymbolsByPredicate(serializablePredicate).isNotEmpty()
    if (!hasExitTargets) return false
    return provider.getSymbolsByPredicate(registrarPredicate).isEmpty()
  }

  @OptIn(ExperimentalTopLevelDeclarationsGenerationApi::class)
  override fun getTopLevelCallableIds(): Set<CallableId> =
    if (moduleQualifies()) setOf(generatedCallableId) else emptySet()

  /**
   * The registrar lives in a fixed package ([GENERATED_PKG]) that no user source declares, which
   * Fir2Ir would reject ("Module doesn't contain package ..."). Report the package exactly when
   * something is generated into it.
   */
  @OptIn(ExperimentalTopLevelDeclarationsGenerationApi::class)
  override fun hasPackage(packageFqName: FqName): Boolean =
    packageFqName == GENERATED_PKG && moduleQualifies()

  @OptIn(ExperimentalTopLevelDeclarationsGenerationApi::class)
  override fun generateFunctions(
    callableId: CallableId,
    context: MemberGenerationContext?,
  ): List<FirNamedFunctionSymbol> {
    if (callableId != generatedCallableId || !moduleQualifies()) return emptyList()
    // A top-level, zero-argument `Unit` function, as `resolveTopLevelRegistrar` expects. The file
    // name carries the hash, because Kotlin/Native emits only one of several klib files sharing a
    // (package, file name) identity, as K2's default `__GENERATED__CALLABLES__.kt` would.
    val function = createTopLevelFunction(
      HotSwanExitRegistrarKey,
      callableId,
      session.builtinTypes.unitType.coneType,
      containingFileName = callableId.callableName.asString(),
    )
    // Stamp `@HotSwanExitRegistrarFn` so the registrar is handled exactly like a hand-declared one:
    // the IR injector's marker-driven fill (`isRegistrar`) fills its body and records its FQN, and
    // the entry-side collection, which matches the same marker, calls it when this module is the
    // entry.
    val marker = buildAnnotation {
      annotationTypeRef = buildResolvedTypeRef {
        coneType = REGISTRAR_FN_CLASS_ID.constructClassLikeType(emptyArray(), false)
      }
      argumentMapping = FirEmptyAnnotationArgumentMapping
    }
    function.replaceAnnotations(listOf(marker))
    return listOf(function.symbol)
  }

  internal companion object {
    /** The fixed package the synthesized registrar lives in (kept distinct from user code). */
    val GENERATED_PKG: FqName = FqName("com.skydoves.compose.hotswan.reload.generated")

    /** The synthesized registrar's name prefix; the full name appends the per-module hash. */
    const val GENERATED_FN_PREFIX: String = "hotSwanGeneratedExitRegistrar_"

    private val COMPOSABLE_THUNK_FQN: FqName = FqName("com.skydoves.compose.hotswan.reload.ComposableThunk")
    private val COMPOSABLE_FQN: FqName = FqName("androidx.compose.runtime.Composable")

    /** A `@Serializable` class is a domain type; see [serializablePredicate]. */
    private val SERIALIZABLE_FQN: FqName = FqName("kotlinx.serialization.Serializable")
    private val REGISTRAR_FN_FQN: FqName = FqName("com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn")
    private val REGISTRAR_FN_CLASS_ID: ClassId =
      ClassId(FqName("com.skydoves.compose.hotswan.reload"), Name.identifier("HotSwanExitRegistrarFn"))
  }
}
