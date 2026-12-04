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
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBreakContinue
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrStatementContainer
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Gives compiled Compose groups the keys the op-stream producer assigned, so an interpreted body
 * can re-enter the compiled body's groups. The producer keys `if` arms, loop groups, `key()` groups
 * and content lambdas by ordinal, while Compose keys them by source offset; without this, the first
 * switch from compiled to interpreted would re-create those groups and lose their state
 * (`FirstSwitchGroupKeyTest`).
 *
 * The producer annotates each converted function with `@HotSwanGroupKeys(anchors)`, five ints per
 * element: `[kind, startOffset, endOffset, index, key]`. After the Compose lowering this pass finds
 * each element by its offsets, replaces Compose's group constant with `key`, and removes the
 * annotation. An anchor that cannot be found keeps Compose's key and is counted, as does every
 * anchor enclosing it. Inline content (`Column {}`), which Compose does not group, gets a wrapper
 * group inserted to match the producer's, and call anchors bracket a composable call in a movable
 * group on both bodies.
 *
 * Runs after the adapter, so groups holding a memo site it could not key per capture keep Compose's
 * key. The adapter's deep copies keep source offsets and the index covers the whole file, so
 * elements are found wherever the adapter moved them.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class GroupKeyStabilizer {

  /** What one run examined and did: the coverage line reports every count. */
  class Report {
    var functions: Int = 0
    var anchors: Int = 0
    var rewritten: Int = 0
    val unresolved: MutableList<String> = ArrayList()

    /**
     * Anchor kinds this pass does not know, which only a producer of another version writes. The
     * interpreted body then opens groups the compiled one does not, so they are reported loudly and
     * every group around them keeps Compose's key.
     */
    val unknownKinds: MutableSet<Int> = sortedSetOf()

    /** Resolved anchors left with Compose's key because an unresolved one lies inside their element. */
    var withdrawn: Int = 0

    /**
     * Resolved anchors left with Compose's key because a memo site the adapter could not make one slot per capture lies
     * inside their group, and the declines that did it.
     */
    var withdrawnForMemo: Int = 0
    val withdrawingDeclines: MutableSet<ReloadableAdapterInjector.MemoKeyDecline> = LinkedHashSet()

    /** Annotated inline functions, whose anchors are never applied (their body is spliced into callers). */
    var inline: Int = 0

    /**
     * Annotated value (non-Unit) functions, whose anchors are never applied: the adapter leaves their lowered body in
     * place, unarmed, so its memo slots are not the model's.
     */
    var value: Int = 0

    /** Each element whose compiled group took the producer's key: its file, source span and function. */
    val shared: MutableList<SharedGroup> = ArrayList()

    /** Inline wrapper anchors examined (counted apart from the rewritten kinds above). */
    var inlineAnchors: Int = 0

    /** Inline contents whose compiled lambda now opens the wrapper (crossinline: re-keyed). */
    var inlineWrapped: Int = 0

    /** Of [inlineWrapped], those Compose already grouped (crossinline) whose group took the key instead. */
    var inlineRekeyed: Int = 0

    /**
     * Of [inlineWrapped], those opened under a key the interpreted body never uses: the same group structure on both
     * bodies, re-created on the first switch. The producer hands such an anchor on ([KIND_INLINE_UNSHARED]: a layout it
     * cannot promise, or strong skipping off), or this pass withdraws it (a memo decline or an unresolved anchor inside).
     */
    var inlineUnshared: Int = 0

    /**
     * Inline anchors left unwrapped (declined: control leaves the lambda early; unresolved: not found by its offsets),
     * with why. Only the interpreted body then opens the wrapper, which re-creates that content where its callee runs it
     * in a group of its own but, around a callee that opens none, would shift the caller's later slots. Expected 0.
     */
    val inlineDeclined: MutableList<String> = ArrayList()

    /** Call-group anchors examined. */
    var callAnchors: Int = 0

    /** Calls now opening their group; of them, those under a key the interpreted body never uses (a memo decline inside). */
    var callWrapped: Int = 0
    var callUnshared: Int = 0

    /** Call anchors left unapplied, with why. Their function is withdrawn from the instant route ([callWithdrawn]). */
    val callDeclined: MutableList<String> = ArrayList()

    /**
     * The functions whose interpreted body opens a call group this pass could not open in the compiled one: the two
     * bodies would then keep that call's slots in different groups, so no interpreted body of theirs may run over this
     * build. They leave the adapted-subject manifest, and an edit of one takes the compiled reload.
     */
    val callWithdrawn: MutableSet<IrSimpleFunction> = LinkedHashSet()
  }

  class SharedGroup(val file: String, val start: Int, val end: Int, val function: String)

  /**
   * Rewrites the anchored group constants of [module]. [declined] are the memo sites the adapter could not make one slot
   * per capture ([ReloadableAdapterInjector.memoKeyDeclineSites]): a group that holds one keeps Compose's key.
   */
  fun stabilize(module: IrModuleFragment, declined: List<ReloadableAdapterInjector.MemoKeyDecline> = emptyList()): Report {
    val report = Report()
    // A lambda is wrapped once: a second anchor naming it would open a second group the interpreted body does not.
    val wrappedLambdas = HashSet<IrFunctionExpression>()
    val declinedByFile = declined.groupBy { it.file }
    for (file in module.files) {
      val annotated = ArrayList<Pair<IrSimpleFunction, IntArray>>()
      file.acceptVoid(object : IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
        override fun visitSimpleFunction(declaration: IrSimpleFunction) {
          val anchors = takeAnchors(declaration)
          // The producer anchors neither an inline nor a value function; one that arrives anyway is dropped, not applied:
          // an inline one's keys would land in every caller's groups, and a value one's body runs unarmed.
          when {
            anchors == null -> {}
            declaration.isInline -> report.inline++
            declaration.returnType.classFqName?.asString() != "kotlin.Unit" -> report.value++
            else -> annotated += declaration to anchors
          }
          super.visitSimpleFunction(declaration)
        }
      })
      if (annotated.isEmpty()) continue
      // The whole file, not the annotated function: a capture-free content moves, body and all, into
      // `ComposableSingletons`, and an anchor inside it must still be found. Offsets are unique per source element.
      val index = FileIndex(file)
      val fileDeclines = declinedByFile[file.fileEntry.name].orEmpty()
      val callWraps = HashMap<IrCall, CallWrap>()
      for ((fn, anchors) in annotated) {
        report.functions++
        val resolved = ArrayList<Resolved>()
        val missing = ArrayList<Pair<Int, Int>>()
        val callSites = ArrayList<CallSite>()
        // A decline with no source span cannot be placed in a group, so it vouches for none of its function's.
        val fqName = fn.fqNameWhenAvailable?.asString()
        val unplaced = fileDeclines.filter { it.start < 0 && it.function == fqName }
        var a = 0
        while (a + ANCHOR_WIDTH <= anchors.size) {
          val kind = anchors[a]
          val start = anchors[a + 1]
          val end = anchors[a + 2]
          val branch = anchors[a + 3]
          val key = anchors[a + 4]
          a += ANCHOR_WIDTH
          val at = start to end
          val arm = if (kind == KIND_ARM) index.whens[at]?.singleOrNull()?.branches?.getOrNull(branch) else null
          if (kind == KIND_CALL) {
            report.callAnchors++
            // The outermost call at the offsets: a nested one sharing them (`hotswanStateKey` inside a promoted
            // `rememberSaveable`) is read-only and never anchored.
            val site = index.calls[at]?.firstOrNull()
            if (site == null) {
              report.callDeclined += "${fn.name}: unresolved at $start..$end"
              report.callWithdrawn += fn
              missing += at
            } else {
              callSites += CallSite(start, end, site.call, site.composer, site.function, key, objectKey = branch)
            }
            continue
          }
          if (kind == KIND_INLINE || kind == KIND_INLINE_UNSHARED) {
            report.inlineAnchors++
            val lambda = index.inlineLambdas[at]?.singleOrNull()
            if (lambda == null) {
              report.inlineDeclined += "${fn.name}: unresolved at $start..$end"
              missing += at
            } else {
              resolved += Resolved(start, end, start, end, null, -1, null, key, lambda.first, lambda.second, kind == KIND_INLINE_UNSHARED)
            }
            continue
          }
          if (kind !in KNOWN_GROUP_KINDS) {
            report.unknownKinds += kind
            missing += at
            continue
          }
          report.anchors++
          val site = when (kind) {
            KIND_LAMBDA -> index.lambdas[at]?.singleOrNull()
            KIND_ARM -> index.whens[at]?.singleOrNull()?.let { armGroupStarts(it) }?.getOrNull(branch)
            KIND_LOOP -> index.loops[at]?.singleOrNull()
            KIND_MOVABLE -> index.movables[at]?.singleOrNull()
            else -> null
          }
          val old = site?.let { (call, argIndex) -> call.arguments[argIndex] as? IrConst }
          if (site == null || old == null) {
            report.unresolved += "${fn.name}: kind=$kind at $start..$end index=$branch"
            missing += at
            continue
          }
          // An arm's group is its branch, not the whole `when`: a site in one arm says nothing about the others.
          val groupSpan = arm?.result?.takeIf { it.startOffset >= 0 && it.endOffset >= it.startOffset }
            ?.let { it.startOffset to it.endOffset } ?: at
          resolved += Resolved(start, end, groupSpan.first, groupSpan.second, site.first, site.second, old, key)
        }
        for (r in resolved) {
          // An anchor that names nothing is a group the model and Compose disagree on, so the slots it holds sit in a
          // different group on each side: a group around it is not the model's, and keeps Compose's key.
          val unresolvedInside = missing.any { (s, e) -> r.start <= s && e <= r.end }
          // Likewise a memo site the adapter could not make one slot per capture: the model pays one per capture there
          // and the compiled body may not.
          val memo = unplaced + fileDeclines.filter { d -> d.start >= 0 && r.groupStart <= d.start && d.end <= r.groupEnd }
          if (r.inline != null) {
            // An inline wrapper is withdrawn by opening it under a key the interpreted body never uses, not by leaving it
            // out: the interpreted body opens its wrapper either way, and the two bodies must hold the same groups.
            val unshared = r.unshared || unresolvedInside || memo.isNotEmpty()
            val declined = if (!wrappedLambdas.add(r.inline)) {
              "a lambda another anchor already wrapped"
            } else {
              wrapInline(r.inline, if (unshared) unsharedInlineKey(r.key) else r.key, r.crossinline)
            }
            if (declined != null) {
              report.inlineDeclined += "${fn.name}: $declined at ${r.start}..${r.end}"
              continue
            }
            // A decline withdrew a shared key only where there was one to lose and no unresolved anchor took it first, the
            // order the other kinds count in.
            if (memo.isNotEmpty() && !r.unshared && !unresolvedInside) report.withdrawingDeclines += memo
            report.inlineWrapped++
            if (r.crossinline) report.inlineRekeyed++
            if (unshared) report.inlineUnshared++
            continue
          }
          if (unresolvedInside) {
            report.withdrawn++
            continue
          }
          if (memo.isNotEmpty()) {
            report.withdrawnForMemo++
            report.withdrawingDeclines += memo
            continue
          }
          val call = r.call ?: continue
          val old = r.old ?: continue
          call.arguments[r.argIndex] = IrConstImpl.int(old.startOffset, old.endOffset, old.type, r.key)
          report.rewritten++
          report.shared += SharedGroup(file.fileEntry.name, r.start, r.end, fn.name.asString())
        }
        for (c in callSites) {
          val declined = when {
            callSites.count { it.call === c.call } > 1 -> "a call another anchor claims too"
            c.composer == null || c.function == null -> "a call no composer reaches"
            movableGroupCalls(c.composer) == null -> "a composer without `$START_MOVABLE_GROUP`/`$END_MOVABLE_GROUP`"
            leavesEarly(c.call) -> "a call control can leave early"
            else -> null
          }
          if (declined != null) {
            report.callDeclined += "${fn.name}: $declined at ${c.start}..${c.end}"
            report.callWithdrawn += fn
            continue
          }
          // As an inline wrapper is: the group stays on both bodies, under a key only the compiled body uses where the
          // model cannot promise what it holds (a memo site the adapter declined, an anchor this pass could not find).
          val unresolvedInside = missing.any { (s, e) -> c.start <= s && e <= c.end }
          val memo = unplaced + fileDeclines.filter { d -> d.start >= 0 && c.start <= d.start && d.end <= c.end }
          val unshared = unresolvedInside || memo.isNotEmpty()
          callWraps[c.call] = CallWrap(if (unshared) unsharedInlineKey(c.key) else c.key, c.objectKey, c.composer!!, c.function!!)
          report.callWrapped++
          if (unshared) report.callUnshared++
          if (memo.isNotEmpty() && !unresolvedInside) report.withdrawingDeclines += memo
        }
      }
      wrapCalls(file, callWraps)
    }
    return report
  }

  /**
   * A call to a lowered composable, which takes the composer as a regular argument. Composer
   * members (whose composer is the receiver) and source-information helpers are excluded: Compose
   * places those at the offsets of the expression they open a group for, so for `if (on) Effect(2)`
   * the arm's `startReplaceGroup` would come first at the call's own offsets and claim its group
   * (see `CallGroupStabilizerTest`).
   */
  private fun isLoweredComposableCall(call: IrCall): Boolean {
    val callee = call.symbol.owner
    if (callee.name.asString() in SOURCE_INFORMATION_CALLS) return false
    return callee.parameters.any { it.kind == IrParameterKind.Regular && it.type.classFqName?.asString() == COMPOSER_FQ_NAME }
  }

  /** A composable call [FileIndex] found, the composer it runs on and the function it sits in. */
  private class IndexedCall(val call: IrCall, val composer: IrValueParameter?, val function: IrFunction?)

  private class CallSite(
    val start: Int,
    val end: Int,
    val call: IrCall,
    val composer: IrValueParameter?,
    val function: IrFunction?,
    val key: Int,
    val objectKey: Int,
  )

  private class CallWrap(val key: Int, val objectKey: Int, val composer: IrValueParameter, val function: IrFunction)

  /** The composer's `startMovableGroup(key, dataKey)` and `endMovableGroup()`, or null when either is missing. */
  private fun movableGroupCalls(composer: IrValueParameter): Pair<IrSimpleFunction, IrSimpleFunction>? {
    val cls = composer.type.classOrNull?.owner ?: return null
    val start = cls.functions.firstOrNull {
      it.name.asString() == START_MOVABLE_GROUP && it.parameters.count { p -> p.kind == IrParameterKind.Regular } == 2
    } ?: return null
    val end = cls.functions.firstOrNull {
      it.name.asString() == END_MOVABLE_GROUP && it.parameters.none { p -> p.kind == IrParameterKind.Regular }
    } ?: return null
    return start to end
  }

  /**
   * Whether control can leave [call] other than by completing it: a `return` to a function or block outside it, or a
   * `break`/`continue` of a loop outside it. A group opened around it would then be left open. The producer declines
   * the same calls, so neither body opens one.
   */
  private fun leavesEarly(call: IrCall): Boolean {
    val targets = HashSet<IrReturnTargetSymbol>()
    val loops = HashSet<IrLoop>()
    call.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrFunction -> targets += element.symbol
          is IrReturnableBlock -> targets += element.symbol
          is IrLoop -> loops += element
        }
        element.acceptChildrenVoid(this)
      }
    })
    var leaves = false
    call.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrReturn -> if (element.returnTargetSymbol !in targets) leaves = true
          is IrBreakContinue -> if (element.loop !in loops) leaves = true
        }
        element.acceptChildrenVoid(this)
      }
    })
    return leaves
  }

  /**
   * Brackets each call of [wraps] in `startMovableGroup(key, objectKey)` / `endMovableGroup()` on
   * its function's composer, as the interpreted body does around the same call:
   * `{ start; val r = call; end; r }`, with the call's arguments inside the group on both bodies.
   * Children first, so a call nested in another's arguments sits inside it.
   */
  private fun wrapCalls(file: IrFile, wraps: Map<IrCall, CallWrap>) {
    if (wraps.isEmpty()) return
    file.transformChildrenVoid(object : IrElementTransformerVoid() {
      override fun visitCall(expression: IrCall): IrExpression {
        expression.transformChildrenVoid(this)
        val w = wraps[expression] ?: return expression
        val (start, end) = movableGroupCalls(w.composer) ?: return expression
        val intType = start.parameters.first { it.kind == IrParameterKind.Regular }.type
        fun composerCall(target: IrSimpleFunction, vararg ints: Int): IrCall =
          IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, target.symbol).apply {
            var next = 0
            for ((i, p) in target.parameters.withIndex()) {
              arguments[i] = when (p.kind) {
                IrParameterKind.DispatchReceiver -> getComposer(w.composer)
                // The object key goes to an `Any?` parameter; the backend boxes the `Int` there.
                else -> IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, intType, ints[next++])
              }
            }
          }
        val held = IrVariableImpl(
          expression.startOffset, expression.endOffset, IrDeclarationOrigin.IR_TEMPORARY_VARIABLE, IrVariableSymbolImpl(),
          Name.identifier("hotswanCallResult"), expression.type, isVar = false, isConst = false, isLateinit = false,
        ).apply {
          initializer = expression
          parent = w.function
        }
        return IrBlockImpl(
          expression.startOffset,
          expression.endOffset,
          expression.type,
          null,
          listOf(
            composerCall(start, w.key, w.objectKey),
            held,
            composerCall(end),
            IrGetValueImpl(expression.startOffset, expression.endOffset, held.type, held.symbol),
          ),
        )
      }
    })
  }

  private class Resolved(
    val start: Int,
    val end: Int,
    val groupStart: Int,
    val groupEnd: Int,
    val call: IrCall?,
    val argIndex: Int,
    val old: IrConst?,
    val key: Int,
    /** An inline content to wrap instead of a group constant to rewrite. */
    val inline: IrFunctionExpression? = null,
    /** Whether [inline] is a `crossinline` argument, which Compose already groups. */
    val crossinline: Boolean = false,
    /** Whether the producer handed [inline]'s wrapper on unshared ([KIND_INLINE_UNSHARED]); [key] is the interpreted one. */
    val unshared: Boolean = false,
  )

  /**
   * The key the compiled lambda opens an unshared inline wrapper under, the interpreted body's being [key]: never [key]
   * itself (`30 * key = -29` has no 32-bit solution, 30 even and 29 odd) and never 0. The only place it is derived.
   */
  private fun unsharedInlineKey(key: Int): Int = (31 * key + 29).let { if (it == 0) 1 else it }

  /**
   * Opens `startReplaceGroup(key)` at the head of [lambda]'s body and closes it on the way out, or
   * returns why not. The producer only anchors a lambda that control leaves at its end; one it
   * leaves any other way (an early or non-local `return`, a `break` or `continue` out) is declined
   * unchanged, since a wrapper with an exit it does not close would unbalance the composer. Compose
   * opens no group of its own around such a lambda, except a [crossinline] one, which it always
   * groups (`needsGroup = hasInlineEarlyReturn || isCrossinlineLambda` in the Compose compiler):
   * there its group takes [key] instead, and Compose closes it on every exit itself.
   */
  private fun wrapInline(lambda: IrFunctionExpression, key: Int, crossinline: Boolean): String? {
    val fn = lambda.function
    val body = fn.body as? IrBlockBody ?: return "no block body"
    val composer = fn.parameters.firstOrNull { it.type.classFqName?.asString() == COMPOSER_FQ_NAME }
      ?: return "no composer parameter"
    if (crossinline) {
      // Past the `var $composer = <param>` Kotlin/Native's lowering puts first in every composable lambda.
      val head = body.statements.firstOrNull { !(it is IrVariable && it.type.classFqName?.asString() == COMPOSER_FQ_NAME) }
        ?: return "an empty crossinline body"
      val (call, argIndex) = leadingGroupStart(head, START_REPLACE_GROUP) ?: return "a crossinline body Compose did not group"
      val old = call.arguments[argIndex] as? IrConst ?: return "a crossinline group with no constant key"
      call.arguments[argIndex] = IrConstImpl.int(old.startOffset, old.endOffset, old.type, key)
      return null
    }
    val composerClass = composer.type.classOrNull?.owner ?: return "no composer class"
    val start = composerClass.functions.firstOrNull {
      it.name.asString() == START_REPLACE_GROUP && it.parameters.count { p -> p.kind == IrParameterKind.Regular } == 1
    } ?: return "no startReplaceGroup"
    val end = composerClass.functions.firstOrNull {
      it.name.asString() == END_REPLACE_GROUP && it.parameters.none { p -> p.kind == IrParameterKind.Regular }
    } ?: return "no endReplaceGroup"
    val last = body.statements.lastOrNull()
    val targets = HashSet<IrReturnTargetSymbol>()
    val loops = HashSet<IrLoop>()
    fn.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrFunction -> targets += element.symbol
          is IrReturnableBlock -> targets += element.symbol
          is IrLoop -> loops += element
        }
        element.acceptChildrenVoid(this)
      }
    })
    targets += fn.symbol
    var exit: String? = null
    fn.acceptChildrenVoid(object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        when (element) {
          is IrReturn -> when {
            element.returnTargetSymbol !in targets -> exit = "a non-local return"
            element.returnTargetSymbol == fn.symbol && element !== last -> exit = "an early return"
          }
          is IrBreakContinue -> if (element.loop !in loops) exit = "a jump out of the lambda"
        }
        element.acceptChildrenVoid(this)
      }
    })
    exit?.let { return it }

    fun call(target: IrSimpleFunction, int: Int?): IrCall = IrCallImpl.fromSymbolOwner(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, target.symbol).apply {
      for ((i, p) in target.parameters.withIndex()) {
        arguments[i] = when (p.kind) {
          IrParameterKind.DispatchReceiver -> getComposer(composer)
          else -> IrConstImpl.int(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, p.type, int ?: 0)
        }
      }
    }
    body.statements.add(0, call(start, key))
    // The one exit, the last statement: `return x` becomes `return { val v = x; endReplaceGroup(); v }`, so `x` (which
    // may call composables) still runs inside the group; a body that ends without one gets the close appended.
    val ret = last as? IrReturn
    if (ret != null && ret.returnTargetSymbol == fn.symbol) {
      val held = IrVariableImpl(
        ret.startOffset, ret.endOffset, IrDeclarationOrigin.IR_TEMPORARY_VARIABLE, IrVariableSymbolImpl(),
        Name.identifier("hotswanInlineResult"), ret.value.type, isVar = false, isConst = false, isLateinit = false,
      ).apply {
        initializer = ret.value
        parent = fn
      }
      body.statements[body.statements.size - 1] = IrReturnImpl(
        ret.startOffset, ret.endOffset, ret.type, fn.symbol,
        IrBlockImpl(
          ret.startOffset, ret.endOffset, ret.value.type, null,
          listOf(held, call(end, null), IrGetValueImpl(ret.startOffset, ret.endOffset, held.type, held.symbol)),
        ),
      )
    } else {
      body.statements.add(call(end, null))
    }
    return null
  }

  private fun getComposer(composer: IrValueParameter): IrExpression =
    IrGetValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, composer.type, composer.symbol)

  /**
   * Each branch's own group start, or null unless every branch has one. Compose opens a replace
   * group at the head of every branch of a `when` that calls a composable anywhere, including its
   * synthesized `else` and branches that call none, with or without source information. A `when`
   * with a branch that lacks one was grouped some other way, and naming a group inside it would key
   * something that is not the arm.
   */
  private fun armGroupStarts(w: IrWhen): List<Pair<IrCall, Int>>? =
    w.branches.map { leadingGroupStart(it.result, START_REPLACE_GROUP) ?: return null }

  /**
   * One walk over a lowered file, every group an anchor can name keyed by its source element's offsets. A value is
   * the call that opens the group and the index of its `key` argument (a `when` is kept whole: its branch picks).
   *  - `lambdas`: a `ComposableLambdaImpl` factory call by its lambda's offsets: `rememberComposableLambda` /
   *    `composableLambda` in a body, `composableLambdaInstance` in `ComposableSingletons`.
   *  - `whens`: the lowered `when` itself; Compose keeps its offsets and appends the else it synthesizes last.
   *  - `loops`: a realized coalescable group, `[COMPOSITE{startReplaceGroup}, <loop>, COMPOSITE{end}]`, by the loop
   *    (or inline loop call, such as `forEach`); a `for` is its `FOR_LOOP` block, which Compose leaves without
   *    offsets, around the `WHILE` that has them.
   *  - `movables`: `startMovableGroup`, which carries the `key(...)` call's own offsets.
   */
  private inner class FileIndex(file: IrFile) {
    val lambdas = HashMap<Pair<Int, Int>, MutableList<Pair<IrCall, Int>>>()
    val whens = HashMap<Pair<Int, Int>, MutableList<IrWhen>>()
    val loops = HashMap<Pair<Int, Int>, MutableList<Pair<IrCall, Int>>>()
    val movables = HashMap<Pair<Int, Int>, MutableList<Pair<IrCall, Int>>>()

    /** Each lambda an inline callee takes in place (not `noinline`), by its function's offsets, and whether `crossinline`. */
    val inlineLambdas = HashMap<Pair<Int, Int>, MutableList<Pair<IrFunctionExpression, Boolean>>>()

    /**
     * Each call to a lowered composable (one taking a composer) by its offsets, outermost first,
     * with the composer it runs on and the function it sits in. A composable call in an inline,
     * non-composable lambda (`items.forEach { Row(it) }`) runs on the composer of the enclosing
     * function, as Compose passes it; null when no enclosing function takes one.
     */
    val calls = HashMap<Pair<Int, Int>, MutableList<IndexedCall>>()

    init {
      file.acceptVoid(object : IrVisitorVoid() {
        // Each function the walk is inside with its composer parameter, innermost last.
        private val functions = ArrayList<Pair<IrFunction, IrValueParameter?>>()

        override fun visitElement(element: IrElement) {
          when (element) {
            is IrCall -> {
              if (isLoweredComposableCall(element)) {
                calls.getOrPut(element.startOffset to element.endOffset) { ArrayList() } +=
                  IndexedCall(element, functions.lastOrNull { it.second != null }?.second, functions.lastOrNull()?.first)
              }
              lambdaFactorySite(element)?.let { (at, site) -> lambdas.getOrPut(at) { ArrayList() } += site }
              val callee = element.symbol.owner
              if (callee.isInline) {
                for ((i, p) in callee.parameters.withIndex()) {
                  if (p.isNoinline) continue
                  var arg = element.arguments.getOrNull(i)
                  while (arg is IrTypeOperatorCall) arg = arg.argument
                  val lambda = arg as? IrFunctionExpression ?: continue
                  inlineLambdas.getOrPut(lambda.function.startOffset to lambda.function.endOffset) { ArrayList() } +=
                    lambda to p.isCrossinline
                }
              }
              if (element.symbol.owner.name.asString() == START_MOVABLE_GROUP) {
                leadingGroupStart(element, START_MOVABLE_GROUP)?.let {
                  movables.getOrPut(element.startOffset to element.endOffset) { ArrayList() } += it
                }
              }
            }
            is IrWhen -> whens.getOrPut(element.startOffset to element.endOffset) { ArrayList() } += element
            else -> {}
          }
          if (element is IrStatementContainer) {
            val statements = element.statements
            for (i in 1 until statements.size - 1) {
              val loop = loopElement(statements[i]) ?: continue
              // The whole realized shape, `[COMPOSITE{start}, loop, COMPOSITE{end}]`: an arm's own group start followed
              // by its first call is otherwise the same two statements.
              val open = statements[i - 1] as? IrContainerExpression ?: continue
              val close = statements[i + 1] as? IrContainerExpression ?: continue
              if (!leadsWithGroupEnd(close)) continue
              leadingGroupStart(open, START_REPLACE_GROUP)?.let {
                loops.getOrPut(loop.startOffset to loop.endOffset) { ArrayList() } += it
              }
            }
          }
          if (element is IrFunction) {
            functions += element to element.parameters.firstOrNull { it.type.classFqName?.asString() == COMPOSER_FQ_NAME }
            element.acceptChildrenVoid(this)
            functions.removeAt(functions.size - 1)
          } else {
            element.acceptChildrenVoid(this)
          }
        }
      })
    }
  }

  /**
   * The loop a coalescable group wraps: the statement itself, one of the loop calls the producer converts, or the `WHILE`
   * inside a `for`'s `FOR_LOOP` block.
   */
  private fun loopElement(s: IrStatement): IrStatement? = when {
    s is IrLoop -> s
    s is IrCall && s.symbol.owner.name.asString() in LOOP_CALLS -> s
    s is IrContainerExpression && s.origin == IrStatementOrigin.FOR_LOOP -> s.statements.firstOrNull { it is IrLoop }
    else -> null
  }

  /** Whether [c] starts with the composer's `endReplaceGroup`, the close of a realized coalescable group. */
  private fun leadsWithGroupEnd(c: IrContainerExpression): Boolean {
    val first = c.statements.firstOrNull() as? IrCall ?: return false
    return first.symbol.owner.name.asString() == END_REPLACE_GROUP && first.symbol.owner.isComposerMember()
  }

  /** A `ComposableLambdaImpl` factory call's lambda offsets and its `key` argument, or null for any other call. */
  private fun lambdaFactorySite(call: IrCall): Pair<Pair<Int, Int>, Pair<IrCall, Int>>? {
    val callee = call.symbol.owner
    if (callee.name.asString() !in LAMBDA_FACTORIES || !callee.isInComposeRuntimeInternal()) return null
    val keyIndex = callee.parameters.indexOfFirst { it.name.asString() == "key" }
    val block = call.arguments.firstOrNull { it is IrFunctionExpression } as? IrFunctionExpression ?: return null
    if (keyIndex < 0) return null
    return (block.function.startOffset to block.function.endOffset) to (call to keyIndex)
  }

  /** Reads and removes [fn]'s `@HotSwanGroupKeys`; null when it has none. */
  private fun takeAnchors(fn: IrSimpleFunction): IntArray? {
    val annotation = fn.annotationsCompat.firstOrNull { it.isGroupKeys() } ?: return null
    fn.removeAnnotationCompat(annotation)
    val arg = annotation.arguments.firstOrNull() ?: return IntArray(0)
    val elements = when (arg) {
      is IrVararg -> arg.elements
      is IrCall -> (arg.arguments.firstOrNull() as? IrVararg)?.elements ?: return IntArray(0)
      else -> return IntArray(0)
    }
    return elements.map { (it as? IrConst)?.value as? Int ?: return IntArray(0) }.toIntArray()
  }

  private fun IrConstructorCall.isGroupKeys(): Boolean =
    symbol.owner.parent.let { it is IrClass && it.fqNameWhenAvailable?.asString() == ANNOTATION_FQ_NAME }

  private fun IrSimpleFunction.isInComposeRuntimeInternal(): Boolean =
    (parent as? IrPackageFragment)?.packageFqName?.asString() == "androidx.compose.runtime.internal"

  /**
   * The composer group-start call named [name] that [element] opens with: itself, or the first statement of the
   * container Compose wrapped around it (with source information on, the call and its marker share a block).
   */
  private fun leadingGroupStart(element: IrStatement, name: String, depth: Int = 0): Pair<IrCall, Int>? = when (element) {
    is IrCall -> if (element.symbol.owner.name.asString() == name && element.symbol.owner.isComposerMember()) {
      val keyIndex = element.symbol.owner.parameters.indexOfFirst { it.name.asString() == "key" }
      if (keyIndex >= 0 && element.arguments[keyIndex] is IrConst) element to keyIndex else null
    } else {
      null
    }
    // Two levels: the element's own block, and the one source information puts around the call and its marker.
    // Deeper, the call would open something nested in the element rather than the element's group.
    is IrContainerExpression -> if (depth < 2) element.statements.firstOrNull()?.let { leadingGroupStart(it, name, depth + 1) } else null
    else -> null
  }

  private fun IrSimpleFunction.isComposerMember(): Boolean =
    (parent as? IrClass)?.fqNameWhenAvailable?.asString() == "androidx.compose.runtime.Composer"

  companion object {
    const val ANNOTATION_FQ_NAME: String = "com.skydoves.compose.hotswan.reload.HotSwanGroupKeys"
    val ANNOTATION_CLASS_ID: ClassId =
      ClassId(FqName("com.skydoves.compose.hotswan.reload"), Name.identifier("HotSwanGroupKeys"))

    /** Anchor kinds, mirrored by the producer. */
    const val KIND_ARM: Int = 1
    const val KIND_LOOP: Int = 2
    const val KIND_MOVABLE: Int = 3
    const val KIND_LAMBDA: Int = 4

    /** A wrapper group inserted around an inline callee's content lambda. */
    const val KIND_INLINE: Int = 5

    /**
     * A [KIND_INLINE] wrapper the compiled lambda opens under a key the interpreted body never
     * uses, because the producer cannot promise its layout. Its anchor carries the interpreted key;
     * this pass derives the other.
     */
    const val KIND_INLINE_UNSHARED: Int = 6
    const val ANCHOR_WIDTH: Int = 5

    /**
     * A movable group this pass opens around a composable call that writes into its caller's group,
     * matching the one the interpreted body opens. The anchor's index slot carries the group's
     * object key.
     */
    const val KIND_CALL: Int = 7

    /** The kinds that rewrite a group constant Compose wrote; the inline kinds are handled apart. */
    private val KNOWN_GROUP_KINDS = setOf(KIND_ARM, KIND_LOOP, KIND_MOVABLE, KIND_LAMBDA)
    private const val COMPOSER_FQ_NAME = "androidx.compose.runtime.Composer"

    private const val START_REPLACE_GROUP = "startReplaceGroup"
    private const val END_REPLACE_GROUP = "endReplaceGroup"
    private val LOOP_CALLS = setOf("forEach", "forEachIndexed", "repeat")
    private const val START_MOVABLE_GROUP = "startMovableGroup"
    private const val END_MOVABLE_GROUP = "endMovableGroup"
    private val SOURCE_INFORMATION_CALLS = setOf("sourceInformation", "sourceInformationMarkerStart", "sourceInformationMarkerEnd")
    private val LAMBDA_FACTORIES = setOf("rememberComposableLambda", "composableLambda", "composableLambdaInstance")
  }
}
