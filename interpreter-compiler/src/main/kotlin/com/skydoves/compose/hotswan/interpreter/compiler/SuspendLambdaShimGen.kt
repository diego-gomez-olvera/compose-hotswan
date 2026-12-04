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
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

/**
 * Read-only inventory of suspend lambdas at IR time; it does not mutate IR.
 *
 * For every suspend block in user code (`viewModelScope.launch { ... }`, `produceState { ... }`,
 * `LaunchedEffect(Unit) { ... }`), Kotlin's coroutine lowering emits an anonymous `SuspendLambda`
 * subclass holding the state machine and the spilled locals. Those bodies are routed through the
 * interpreter by replacing them with `Interpreter.dispatch(...)` calls:
 *
 * ```kotlin
 * class UserComp$launch$1(scope: Any?, c: Continuation<*>)
 *     : SuspendLambda(2, c), Function2<CoroutineScope, Continuation<Unit>, Any?> {
 *   var label: Int = 0
 *   var L$0: Any? = null      // spilled object local 0
 *   var I$0: Int = 0          // spilled int local 0
 *   var J$0: Long = 0L        // spilled long local 0
 *   override fun invokeSuspend(result: Any): Any =
 *     Interpreter.dispatch(this, "invokeSuspend", arrayOf(result))
 *   override fun create(value: Any?, completion: Continuation<*>): Continuation<Unit> =
 *     Interpreter.dispatch(this, "create", arrayOf(value, completion)) as Continuation<Unit>
 *   override fun invoke(scope: CoroutineScope, c: Continuation<Unit>): Any? {
 *     val cont = create(scope, c) as SuspendLambda
 *     return cont.invokeSuspend(Result.success(Unit))
 *   }
 * }
 * ```
 *
 * At this plugin's IR phase a suspend lambda is still an `IrFunctionExpression` whose function is
 * `isSuspend`; the class above only exists after K2's JVM coroutine lowering, which runs later. So
 * the rewrite cannot be done here. `SuspendLambdaShimRewriteTask` in `:interpreter-compiler-gradle`
 * rewrites the emitted classes (`SuspendLambda`, `RestrictedSuspendLambda`, `ContinuationImpl`,
 * `BaseContinuationImpl` subclasses) with ASM, replacing `invokeSuspend` / `create` / `invoke` and
 * leaving kotlinc's spill-field layout and `@DebugMetadata` untouched.
 *
 * The spill fields must keep the exact names kotlinc chose (`L$0`, `I$0`, ...; see [Spill]),
 * because the original state machine running in the interpreter reads and writes them by name. A
 * wrong layout would make a resumed coroutine read the wrong slot without any error.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class SuspendLambdaShimGen(
  @Suppress("unused") private val pluginContext: IrPluginContext,
) {
  /**
   * Logs every suspend lambda in [moduleFragment] (count plus a capped per-site list) to stdout.
   */
  fun transform(moduleFragment: IrModuleFragment) {
    val findings = findSuspendLambdas(moduleFragment)
    val sb = StringBuilder()
    if (findings.isNotEmpty()) {
      sb.appendLine(
        "[HotSwan v2] ${findings.size} suspend lambda(s) found " +
          "at IR-extension time (IrFunctionExpression form):",
      )
      // Cap the per-site lines: large modules can have hundreds of `launch` sites, and the count
      // above is the useful number.
      val cap = 20
      for (finding in findings.take(cap)) {
        sb.appendLine(
          "  - in ${finding.enclosingFqn}.${finding.enclosingMethod}: " +
            "arity=${finding.arity}, returnType=${finding.returnType}",
        )
      }
      if (findings.size > cap) {
        sb.appendLine("  … and ${findings.size - cap} more")
      }
    } else {
      sb.appendLine(
        "[HotSwan v2] 0 suspend lambdas found at IR-extension time. " +
          "(Only suspend lambda expressions are counted, not suspend functions.)",
      )
    }
    // Stdout reaches the build output under Gradle's `--info`. Do not write a file relative to
    // `user.dir`: in the Kotlin daemon it is the daemon's working directory, not the module's build
    // directory.
    System.out.println(sb.toString())
  }

  internal data class SuspendLambdaFinding(
    val enclosingFqn: String,
    val enclosingMethod: String,
    val arity: Int,
    val returnType: String,
  )

  /**
   * Every `IrFunctionExpression` in [moduleFragment] whose function is `isSuspend`, with its
   * enclosing class and method. Read-only.
   */
  internal fun findSuspendLambdas(moduleFragment: IrModuleFragment): List<SuspendLambdaFinding> {
    val out = mutableListOf<SuspendLambdaFinding>()
    var currentClassFqn: String = "<unknown>"
    var currentMethodName: String = "<unknown>"
    val visitor = object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        element.acceptChildrenVoid(this)
      }
      override fun visitClass(declaration: IrClass) {
        val prev = currentClassFqn
        currentClassFqn = declaration.fqNameWhenAvailable?.asString() ?: declaration.name.asString()
        declaration.acceptChildrenVoid(this)
        currentClassFqn = prev
      }
      override fun visitSimpleFunction(declaration: IrSimpleFunction) {
        val prev = currentMethodName
        currentMethodName = declaration.name.asString()
        declaration.acceptChildrenVoid(this)
        currentMethodName = prev
      }
      override fun visitFunctionExpression(expression: IrFunctionExpression) {
        if (expression.function.isSuspend) {
          out += SuspendLambdaFinding(
            enclosingFqn = currentClassFqn,
            enclosingMethod = currentMethodName,
            arity = expression.function.parameters.count { it.kind == IrParameterKind.Regular },
            returnType = expression.function.returnType.classFqName?.asString() ?: "?",
          )
        }
        expression.acceptChildrenVoid(this)
      }
    }
    moduleFragment.acceptChildrenVoid(visitor)
    return out
  }
}
