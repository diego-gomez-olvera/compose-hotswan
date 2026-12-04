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

import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithName
import org.jetbrains.kotlin.ir.declarations.IrDeclarationWithVisibility
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrFieldAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrPropertyReference
import org.jetbrains.kotlin.ir.symbols.IrSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * The manifest rows that reference each file-private top-level function or property of a file.
 *
 * Only its own file can reference such a declaration, so these rows are all the code its presence affects: adding
 * one changes nothing that does not call it, and every caller then binds a new target. The gate (`fastReloadGate`)
 * admits an added or removed one only when each such row is carried by the push or already live, so an unchanged row
 * whose call now resolves elsewhere (an overload the addition shadows) still blocks it.
 *
 * A reference belongs to the row the manifest writes for the code it sits in: a member composable's own row inside an
 * addressable class, exactly as `ManifestWalk.visitMembers` makes them, else its top-level declaration's. Code with no
 * row (a compiler-synthetic declaration, a name that does not resolve) is attributed to [UNROWED], a key no push
 * carries, so what it references is never admitted.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal object FilePrivateCallers {

  const val UNROWED: String = "<no row>"

  /** Every file-private top-level function and property of [file], with the keys of the rows referencing it. */
  fun of(file: IrFile): Map<IrDeclaration, Set<String>> {
    val targets = HashMap<IrSymbol, IrDeclaration>()
    for (decl in file.declarations) {
      if (decl.startOffset == UNDEFINED_OFFSET || !isFilePrivate(decl)) continue
      when (decl) {
        is IrSimpleFunction -> targets[decl.symbol] = decl
        is IrProperty -> {
          targets[decl.symbol] = decl
          decl.getter?.let { targets[it.symbol] = decl }
          decl.setter?.let { targets[it.symbol] = decl }
          decl.backingField?.let { targets[it.symbol] = decl }
        }
        else -> Unit
      }
    }
    if (targets.isEmpty()) return emptyMap()
    val callers = LinkedHashMap<IrDeclaration, MutableSet<String>>()
    for (target in targets.values) callers.getOrPut(target) { sortedSetOf() }
    for (decl in file.declarations) {
      val key = if (decl.startOffset == UNDEFINED_OFFSET) UNROWED else rowKeyOf(decl) ?: UNROWED
      decl.acceptVoid(References(key, decl, targets, callers))
    }
    return callers
  }

  /** A `private` declaration whose parent is its file, as `OpStreamProducer.isFilePrivate` reads it. */
  private fun isFilePrivate(decl: IrDeclaration): Boolean =
    (decl as? IrDeclarationWithVisibility)?.visibility == DescriptorVisibilities.PRIVATE &&
      runCatching { decl.parent }.getOrNull() is IrPackageFragment

  /** The key `ManifestWalk` writes the row of a top-level [decl] under. */
  private fun rowKeyOf(decl: IrDeclaration): String? = when (decl) {
    is IrSimpleFunction -> OpStreamProducer.stableKey(decl)
    is IrClass -> decl.fqNameWhenAvailable?.asString()
    else -> (decl as? IrDeclarationWithName)?.fqNameWhenAvailable?.asString()
  }

  /** One class being walked: whether its direct member composables get rows, and how deep it is nested. */
  private class Frame(val cls: IrClass, val addressable: Boolean, val depth: Int)

  private class References(
    private var key: String,
    /** The top-level declaration walked: its references to itself (recursion, an accessor's own field) are not callers. */
    private val walked: IrDeclaration,
    private val targets: Map<IrSymbol, IrDeclaration>,
    private val callers: MutableMap<IrDeclaration, MutableSet<String>>,
  ) : IrVisitorVoid() {
    private val classes = ArrayList<Frame>()

    private fun reference(symbol: IrSymbol) {
      targets[symbol]?.takeIf { it !== walked }?.let { callers.getValue(it) += key }
    }

    override fun visitElement(element: IrElement) {
      element.acceptChildrenVoid(this)
    }

    override fun visitClass(declaration: IrClass) {
      val outer = classes.lastOrNull()
      // Mirrors `visitMembers`: a nested class inherits unaddressability, and the walk stops past its depth cap.
      classes += if (outer == null || declaration.parent !== outer.cls) {
        Frame(declaration, isAddressableSubjectClass(declaration), 0)
      } else {
        Frame(declaration, outer.addressable && isAddressableSubjectClass(declaration), outer.depth + 1)
      }
      super.visitClass(declaration)
      classes.removeAt(classes.lastIndex)
    }

    override fun visitSimpleFunction(declaration: IrSimpleFunction) {
      val frame = classes.lastOrNull()
      val own = if (
        frame != null && declaration.parent === frame.cls && declaration.correspondingPropertySymbol == null &&
        frame.addressable && frame.depth < MAX_NESTED_CLASS_DEPTH && declaration.origin == IrDeclarationOrigin.DEFINED &&
        OpStreamProducer.isEligibleComposable(declaration)
      ) {
        OpStreamProducer.stableKey(declaration)
      } else {
        null
      }
      if (own == null) {
        super.visitSimpleFunction(declaration)
        return
      }
      val outer = key
      key = own
      super.visitSimpleFunction(declaration)
      key = outer
    }

    override fun visitCall(expression: IrCall) {
      reference(expression.symbol)
      super.visitCall(expression)
    }

    override fun visitFunctionReference(expression: IrFunctionReference) {
      reference(expression.symbol)
      super.visitFunctionReference(expression)
    }

    override fun visitPropertyReference(expression: IrPropertyReference) {
      reference(expression.symbol)
      expression.getter?.let(::reference)
      expression.setter?.let(::reference)
      super.visitPropertyReference(expression)
    }

    override fun visitFieldAccess(expression: IrFieldAccessExpression) {
      reference(expression.symbol)
      super.visitFieldAccess(expression)
    }
  }
}
