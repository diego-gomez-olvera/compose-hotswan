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

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrLocalDelegatedProperty
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrSetField
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * Capture analysis shared with the op-stream producer (`OpStreamProducer.lambdaCaptures`). The op-19
 * factory rebinds a lambda's captures in this order ([ComposableThunkInjector]) and the adapter keys a
 * memoized lambda by them in the same order ([ReloadableAdapterInjector]); one copy keeps them in sync.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal object LambdaCaptures {

  /** Maps each `State`-delegated local's accessors in [statements] to its delegate variable (for [of]'s `delegates`). */
  fun delegatesIn(statements: List<IrStatement>): Map<IrSimpleFunction, IrVariable> {
    val out = HashMap<IrSimpleFunction, IrVariable>()
    for (st in statements) {
      st.acceptVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
        override fun visitLocalDelegatedProperty(declaration: IrLocalDelegatedProperty) {
          val delegate = declaration.delegate
          val fq = delegate?.type?.classFqName?.asString()
          if (delegate != null && (fq == "androidx.compose.runtime.State" || fq == "androidx.compose.runtime.MutableState")) {
            out[declaration.getter] = delegate
            declaration.setter?.let { out[it] = delegate }
          }
          declaration.acceptChildrenVoid(this)
        }
      })
    }
    return out
  }

  /**
   * Whether [callee] is a local delegated-property accessor over a rebindable `State` delegate. Mirrors
   * the producer's `delegatedAccessorDelegate`. Such a call is not a foreign hop but a capture of the
   * delegate variable, which `ComposableThunkInjector.rebuiltLambda` rebinds to a `State.value` /
   * `MutableState.value` access on `args[i]` (public, non-inline interface members, so the hoisted body
   * stays linkable). The capture signature includes the delegate variable, so a one-sided change moves
   * the op-19 fingerprint and fails safe at install.
   */
  internal fun delegatedAccessorDelegate(
    callee: IrSimpleFunction,
  ): Pair<org.jetbrains.kotlin.ir.declarations.IrVariable, Boolean>? {
    val host = callee.parent as? IrSimpleFunction ?: return null
    val body = host.body ?: return null
    var out: Pair<org.jetbrains.kotlin.ir.declarations.IrVariable, Boolean>? = null
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        if (out == null) element.acceptChildrenVoid(this)
      }
      override fun visitLocalDelegatedProperty(
        declaration: org.jetbrains.kotlin.ir.declarations.IrLocalDelegatedProperty,
      ) {
        val delegate = declaration.delegate
        val fq = delegate?.type?.classFqName?.asString()
        if (delegate != null &&
          (fq == "androidx.compose.runtime.State" || fq == "androidx.compose.runtime.MutableState")
        ) {
          if (declaration.getter === callee) out = delegate to false
          if (declaration.setter === callee) out = delegate to true
        }
        if (out == null) declaration.acceptChildrenVoid(this)
      }
    })
    return out
  }

  /**
   * Returns [fn]'s free variables in first-read order (empty for a zero-capture lambda), or null when the
   * body has an escape the op-19 factory cannot reconstruct. Must behave exactly like the producer's
   * `lambdaCaptures` (`OpStreamProducer`, `:interpreter-compiler-pre`): the producer pushes one capture
   * per entry in this order, this pass rebinds entry *i* to `args[i]`, and
   * `ComposableThunkInjector.lambdaCaptureSig` folds the ordered shape into the fingerprint, so any
   * disagreement changes the id (install rejected, baseline kept) instead of mis-binding.
   *
   * Null for escapes no rebinding can fix: any [IrGetField] (a captured receiver); any write to a value
   * outside [fn]'s tree (`args[i]` is a by-value copy, so `onClick = { someVar = 5 }` must not read as
   * zero-capture); a callee local to an enclosing scope (`calleeIsForeignLocal`: a local `fun`, a
   * `by`-delegated local's `<get-x>`, a `ComposableSingletons` accessor). A false null only costs coverage.
   *
   * Parameters of nested functions count as owned, as in the producer; otherwise `{ items.forEach { ... } }`
   * would read as capturing here and self-contained there, and the producer would emit an id this pass
   * never registers.
   */
  fun of(
    fn: IrSimpleFunction,
    /**
     * Accessors whose delegate [delegatedAccessorDelegate] cannot find through their parent, as in a copied
     * body (the adapter's baseline is a deep copy whose accessors still name the original function as
     * parent). See [delegatesIn].
     */
    delegates: Map<IrSimpleFunction, IrVariable> = emptyMap(),
  ): List<IrValueDeclaration>? {
    val body = fn.body ?: return emptyList()
    // Value symbols and functions owned by the lambda's own tree (its params, those of any nested fn, and
    // every variable declared within). Anything read or called outside this set is a capture or foreign hop.
    val ownValues = HashSet<IrValueSymbol>()
    val ownFunctions = HashSet<IrSimpleFunction>().apply { add(fn) }
    fn.parameters.forEach { ownValues.add(it.symbol) }
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
      override fun visitVariable(declaration: org.jetbrains.kotlin.ir.declarations.IrVariable) {
        ownValues.add(declaration.symbol)
        declaration.acceptChildrenVoid(this)
      }
      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        ownFunctions.add(declaration)
        declaration.parameters.forEach { ownValues.add(it.symbol) }
        declaration.acceptChildrenVoid(this)
      }
    })
    fun calleeIsForeignLocal(callee: IrSimpleFunction): Boolean {
      if (callee in ownFunctions) return false
      var p: IrDeclarationParent? = callee.parent
      var hops = 0
      while (p != null && hops++ < 64) {
        when (p) {
          is IrClass -> return false
          is IrSimpleFunction -> if (p !in ownFunctions) return true
          is IrFile, is IrPackageFragment -> return false
        }
        p = (p as? IrDeclaration)?.parent ?: return true
      }
      return true
    }
    var ok = true
    // LinkedHashMap: first-read order, deduplicated by symbol. Both sides derive the same order.
    val free = LinkedHashMap<IrValueSymbol, IrValueDeclaration>()
    body.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) { if (ok) element.acceptChildrenVoid(this) }
      override fun visitGetValue(expression: IrGetValue) {
        if (expression.symbol !in ownValues) free.putIfAbsent(expression.symbol, expression.symbol.owner)
      }
      override fun visitGetField(expression: IrGetField) { ok = false }
      override fun visitSetValue(expression: IrSetValue) {
        if (expression.symbol !in ownValues) ok = false // a by-value capture cannot carry a write back
        if (ok) expression.acceptChildrenVoid(this)
      }
      override fun visitSetField(expression: IrSetField) { ok = false }
      override fun visitCall(expression: IrCall) {
        // A delegated-local accessor call is a capture of its delegate (rebound by
        // `ComposableThunkInjector.rebuiltLambda`), not a foreign hop. Descent continues: the setter's value
        // argument may read other captures.
        (delegates[expression.symbol.owner] ?: delegatedAccessorDelegate(expression.symbol.owner)?.first)?.let { delegateVar ->
          // Unless the delegate is declared inside [fn] itself (`item { var x by remember { ... } }` within a
          // list's content): a key or argument read outside [fn] would name it before its declaration.
          if (delegateVar.symbol !in ownValues) free.putIfAbsent(delegateVar.symbol, delegateVar)
          expression.acceptChildrenVoid(this)
          return
        }
        if (calleeIsForeignLocal(expression.symbol.owner)) ok = false
        if (ok) expression.acceptChildrenVoid(this)
      }
    })
    return if (ok) free.values.toList() else null
  }
}
