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

import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithName
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithVisibility
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrDeclarationReference
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrMemberAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.Name
import java.security.MessageDigest

/**
 * Makes the top-level `private` declarations a reload delta references linkable, by renaming them
 * to an untypeable name and making them `internal`, in IR only.
 *
 * A delta compiles copies of composable bodies into its own generated file. Kotlin anchors a
 * top-level `private` declaration's signature to whichever file is being serialized
 * (`IdSignatureBuilder` / [PublicIdSignatureComputer.inFile]), so a copied reference points at a
 * file that does not declare it and `konanc` fails with "No file for". `internal` avoids that
 * anchoring.
 *
 * The new name is `<name>$hs$<16 hex of SHA-256(file path)>`: deterministic, so the device's image
 * and every later delta agree; untypeable (`$`), so no source can bind to it; and unique per file,
 * so two files' `private val Charcoal` cannot collide ("Platform declaration clash"). [collisionOf]
 * remains as a fail-closed backstop. Klib metadata still says `private`.
 *
 * Only declarations the adapted composables' extracted bodies (and the hoisted lambdas they read;
 * [HoistedComposableLambdas]) reference are promoted ([promotionSetOf]). The set depends only on
 * the module's source, so an app build and a delta build agree.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal object DeltaFileLocalPromotion {

  /** The IR-visible marker of a promoted declaration. Untypeable in source, stable across compiles. */
  const val MANGLE_INFIX: String = "\$hs\$"

  /** Bytes of SHA-256 kept in the suffix: 16 hex chars, a 64-bit file discriminator. */
  private const val SALT_BYTES: Int = 8

  /** Parent-chain walk bound, as `DeltaInstallEntryInjector.MAX_PARENT_HOPS`. */
  private const val MAX_PARENT_HOPS: Int = 64

  /**
   * Kotlin's own rule: only a `private` declaration whose parent is the package fragment gets its
   * signature wrapped in the containing file's. `PRIVATE_TO_THIS` and `LOCAL` are excluded because
   * `IdSignatureComputers` excludes them, and a `private` member of a non-private class is not
   * wrapped at all.
   */
  fun isTopLevelPrivate(decl: IrDeclaration): Boolean {
    val visible = decl as? IrDeclarationWithVisibility ?: return false
    if (visible.visibility != DescriptorVisibilities.PRIVATE) return false
    return runCatching { decl.parent }.getOrNull() is IrPackageFragment
  }

  /**
   * The declaration whose signature is file-anchored when [decl] is referenced, or null when
   * nothing in its chain is.
   *
   * An accessor is answered by its property: `IdSignatureComputers.visitSimpleFunction` delegates a
   * `correspondingPropertySymbol` to the property, so `<get-GalaxyColors>` is wrapped because
   * `GalaxyColors` is, and promoting the accessor alone would leave the property behind.
   */
  fun anchorOf(decl: IrDeclaration?): IrDeclaration? {
    var node: IrDeclaration? = decl ?: return null
    var hops = 0
    while (node != null) {
      val property = (node as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
      val candidate = property ?: node
      if (isTopLevelPrivate(candidate)) return candidate
      if (hops++ >= MAX_PARENT_HOPS) return null
      node = runCatching { node?.parent }.getOrNull() as? IrDeclaration
    }
    return null
  }

  /**
   * Every top-level `private` declaration the extracted bodies of [adapted] reference: the exact
   * set a delta of this module could need, in a stable order.
   *
   * The node kinds visited are the ones `DeltaInstallEntryInjector.fileLocalReferenceOf` refuses
   * on. They must stay identical, or the delta would ship an image the checker believed was clean.
   */
  fun promotionSetOf(adapted: List<AdaptedBaseline>): Set<IrDeclaration> {
    val out = LinkedHashSet<IrDeclaration>()
    for (baseline in adapted) collectFrom(baseline.lambdaFn, out)
    return out
  }

  /**
   * The file-locals referenced by declarations a delta carries because the device lacks them
   * (`DeltaInstallEntryInjector.carriedFunctionFor`), which [promotionSetOf] does not see. Names
   * are matched unmangled, since this runs before [promote].
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  fun promotionSetForCarried(
    moduleFragment: IrModuleFragment,
    absentKeys: Set<String>,
  ): Set<IrDeclaration> {
    if (absentKeys.isEmpty()) return emptySet()
    val out = LinkedHashSet<IrDeclaration>()
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        when (decl) {
          is IrSimpleFunction -> {
            if (decl.correspondingPropertySymbol != null) continue
            val fq = decl.fqNameWhenAvailable?.asString() ?: continue
            if (fq in absentKeys) collectFrom(decl, out)
          }
          // A carried value is held by copying its initializer into the entry, so what the
          // initializer names must link from there too.
          is IrProperty -> {
            val fq = decl.fqNameWhenAvailable?.asString() ?: continue
            if (fq in absentKeys) collectFromProperty(decl, out)
          }
          else -> continue
        }
      }
    }
    return out
  }

  private fun collectFrom(lambdaFn: IrSimpleFunction, out: MutableSet<IrDeclaration>) {
    // The delta also carries the bodies of the hoisted capture-free `@Composable` lambdas this body
    // reads ([HoistedComposableLambdas], [DeltaInstallEntryInjector.HoistedLambdaCarrier]), so what
    // they reference must link in the delta image too.
    val roots = mutableListOf<IrElement>(lambdaFn)
    HoistedComposableLambdas.reachableFrom(lambdaFn)
      .forEach { (_, initializer) -> initializer?.let { roots += it } }
    collectFromRoots(roots, listOf(lambdaFn), out)
  }

  /**
   * The file-locals a carried property's initializer names. The carrier holds an absent value by
   * deep-copying its initializer into the entry, so that expression is a root for the same reason a
   * carried function's body is.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun collectFromProperty(property: IrProperty, out: MutableSet<IrDeclaration>) {
    val initializer = property.backingField?.initializer?.expression ?: return
    collectFromRoots(
      listOf(initializer),
      listOfNotNull(property, property.backingField, property.getter),
      out,
    )
  }

  private fun collectFromRoots(
    roots: List<IrElement>,
    ownSeed: Collection<IrDeclaration>,
    out: MutableSet<IrDeclaration>,
  ) {
    // Declared inside the copy, so it travels with it and needs no promotion. Identity-keyed: IR
    // nodes are compared by reference.
    val own = HashSet<IrDeclaration>().apply { addAll(ownSeed) }
    for (root in roots) {
      root.acceptChildrenVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) {
          if (element is IrDeclaration) own.add(element)
          element.acceptChildrenVoid(this)
        }
      })
    }
    fun checkDecl(decl: IrDeclaration?) {
      if (decl == null || decl in own) return
      anchorOf(decl)?.let { out.add(it) }
    }
    fun checkType(type: IrType?) {
      if (type == null) return
      checkDecl(runCatching { type.classOrNull?.owner }.getOrNull())
      (type as? IrSimpleType)?.arguments?.forEach { checkType((it as? IrTypeProjection)?.type) }
    }
    val walker = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (element is IrDeclarationReference) {
          checkDecl(runCatching { element.symbol.owner }.getOrNull() as? IrDeclaration)
        }
        if (element is IrMemberAccessExpression<*>) element.typeArguments.forEach { checkType(it) }
        if (element is IrTypeOperatorCall) checkType(element.typeOperand)
        if (element is IrExpression) checkType(element.type)
        if (element is IrFunction) {
          checkType(element.returnType)
          element.parameters.forEach { checkType(it.type) }
        }
        element.acceptChildrenVoid(this)
      }
    }
    for (root in roots) root.acceptVoid(walker)
  }

  /**
   * `<name>$hs$<16 hex>`, derived from [decl]'s file path only, so incremental compiles with a
   * different file order keep the same names.
   */
  fun mangledNameFor(decl: IrDeclaration, original: String): String =
    original + MANGLE_INFIX + saltOf(runCatching { decl.fileOrNull?.fileEntry?.name }.getOrNull().orEmpty())

  /**
   * Also the salt of file-private registrations (`ComposableThunkInjector.filePrivateIdSuffix`), so
   * one file maps to one name.
   */
  fun saltOf(path: String): String =
    MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
      .take(SALT_BYTES).joinToString("") { "%02x".format(it) }

  /**
   * Fail-closed backstop: a description of two promoted declarations that would end up as one
   * symbol (same package, promoted name and kind), or null. Unreachable with per-file mangling.
   */
  fun collisionOf(set: Set<IrDeclaration>): String? {
    val seen = HashMap<String, IrDeclaration>()
    for (decl in set) {
      val named = decl as? IrDeclarationWithName ?: continue
      val pkg = runCatching { (decl.parent as? IrPackageFragment)?.packageFqName?.asString() }
        .getOrNull().orEmpty()
      val kind = if (decl is IrProperty) "P" else if (decl is IrSimpleFunction) "F" else "C"
      val key = "$kind|$pkg|" + mangledNameFor(decl, named.name.asString())
      val previous = seen.put(key, decl)
      if (previous != null) {
        return "two declarations would be promoted to the same symbol `$key` " +
          "(`${(previous as? IrDeclarationWithName)?.name}` and `${named.name}`), so nothing was " +
          "promoted and every delta for this module keeps the file-local refusal."
      }
    }
    return null
  }

  /**
   * [set]'s names by declaring file, under [promote]'s own filter. The promotion sidecar records
   * this so a resident save can replace one file's promotions without guessing which of two
   * same-named file-locals it owned. Call before [promote], which renames what it promotes.
   */
  fun namesBySource(set: Set<IrDeclaration>): Map<String, List<String>> =
    set.filter { it is IrDeclarationWithName && it is IrDeclarationWithVisibility }
      .groupBy(
        { runCatching { it.fileOrNull?.fileEntry?.name }.getOrNull().orEmpty() },
        { (it as IrDeclarationWithName).name.asString() },
      )
      .mapValues { (_, names) -> names.sorted() }
      .toSortedMap()

  /**
   * Makes [set] `internal` under [mangledNameFor], or does nothing when [collisionOf] refuses; all
   * or nothing, so the delta checker never sees a partly promoted body. Returns the promoted names,
   * sorted, or null when refused.
   */
  fun promote(set: Set<IrDeclaration>): List<String>? {
    if (collisionOf(set) != null) return null
    val promoted = mutableListOf<String>()
    for (decl in set) {
      val named = decl as? IrDeclarationWithName ?: continue
      val visible = decl as? IrDeclarationWithVisibility ?: continue
      val original = named.name.asString()
      val mangled = mangledNameFor(decl, original)
      named.name = Name.identifier(mangled)
      // A property's accessors carry their own names into the signature
      // (`classFqnSegments.add(declaration.name)`), so renaming only the property would leave
      // `<get-Charcoal>` on both copies and re-open the collision.
      if (decl is IrProperty) {
        decl.getter?.let { it.name = Name.special("<get-$mangled>") }
        decl.setter?.let { it.name = Name.special("<set-$mangled>") }
      }
      visible.visibility = DescriptorVisibilities.INTERNAL
      // The accessors are promoted, the backing field is not: `IrValidator` requires Kotlin fields
      // to be private, and promoting one fails the module's compile with "generated invalid IR". A
      // field is never referenced across files; reads from another file go through the getter,
      // which is what the delta's copied body imports.
      if (decl is IrProperty) {
        decl.getter?.visibility = DescriptorVisibilities.INTERNAL
        decl.setter?.visibility = DescriptorVisibilities.INTERNAL
      }
      promoted += original
    }
    return promoted.sorted()
  }
}
