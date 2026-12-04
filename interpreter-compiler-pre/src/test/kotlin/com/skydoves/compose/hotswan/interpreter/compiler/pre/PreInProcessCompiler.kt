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
@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrSpreadElement
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import java.io.File

/**
 * Minimal in-process K2 (FIR) JVM compiler for the [RememberSaveablePromoter] tests. Registers the
 * promoter (optionally) plus a read-only [CalleeCaptureExtension] after it, so a test can assert the
 * post-promote IR (which call sites became `rememberSaveable`, which stayed `remember`). Mirrors
 * :interpreter-compiler's `InProcessKotlinCompiler`; the Compose/serialization symbols the snippet uses
 * resolve from this test module's own classpath (the `composestubs` sources Gradle compiled), like real
 * compose-runtime resolves in a consumer build.
 */
internal object PreInProcessCompiler {

  /** The shape of a promoted `rememberSaveable`'s `inputs` vararg: element count + spread presence. */
  data class InputsShape(val elementCount: Int, val hasSpread: Boolean)

  /**
   * Which `rememberSaveable` overload a call site binds to, and whether its `saver` slot is filled. A
   * user-written `rememberSaveable` and a promoted one share the callee name, so name-only capture cannot tell
   * "left exactly as written" from "rewritten". [params] is the callee's comma-joined parameter names (e.g.
   * `inputs,init` for the no-saver overload the user writes vs `inputs,saver,key,init` for the promote target).
   */
  data class SaveableCallShape(val params: String, val saverFilled: Boolean, val keyFilled: Boolean)

  data class Result(
    val exitCode: Int,
    val messages: List<String>,
    /** `"<enclosingFunctionName>::<calleeSimpleName>"` for every `IrCall` seen post-promote. */
    val callees: List<String>,
    /** `<enclosingFunctionName>` → the `inputs` vararg shape of the `rememberSaveable` call it contains. */
    val rememberSaveableInputs: Map<String, InputsShape>,
    /** `<enclosingFunctionName>` → the bound overload + `saver`-slot state of its `rememberSaveable` call. */
    val rememberSaveableShapes: Map<String, SaveableCallShape>,
    /**
     * `"<enclosingFn>::<callee>"` → the `String` constant arguments that call site was given, in parameter
     * order. Callee names alone cannot tell a container host injected with the right entry facade from one
     * injected with a wrong (or empty) one, and that string is what lets the app skip a manual Swift line.
     */
    val stringConstArgs: Map<String, List<String>>,
    /**
     * `"<enclosingFn>::<callee>"` → the fully-qualified names of the class-literal arguments that call site
     * was given, in parameter order. The promoted snapshot savers carry their element-type witness as an
     * `X::class` argument, and a callee name alone cannot tell a saver witnessed with the right element type
     * from one witnessed with the wrong one: the difference between refusing a skewed payload and planting it.
     */
    val classRefArgs: Map<String, List<String>>,
    /**
     * `"<enclosingFn>::<callee>"` → the `Int` constant arguments those call sites were given, in order, and
     * `"<enclosingFn>::rememberSaveable#inputs"` → the `Int` constants among a `rememberSaveable`'s inputs: the state
     * type fingerprints the promoter adds.
     */
    val intConstArgs: Map<String, List<Int>> = emptyMap(),
  ) {
    val success: Boolean get() = exitCode == 0

    /** The `Int` constant arguments the [callee] call sites inside [fn] were given, in order (empty if none). */
    fun intArgsOf(fn: String, callee: String): List<Int> = intConstArgs["$fn::$callee"].orEmpty()

    /** Callee simple-names recorded directly inside the named function [fn] (not its nested lambdas). */
    fun calleesIn(fn: String): List<String> =
      callees.filter { it.startsWith("$fn::") }.map { it.substringAfter("::") }

    /** The `inputs` vararg shape of the promoted `rememberSaveable` inside [fn], or `null` if none. */
    fun inputsShapeIn(fn: String): InputsShape? = rememberSaveableInputs[fn]

    /** The bound overload + `saver`-slot state of the `rememberSaveable` inside [fn], or `null` if none. */
    fun saveableShapeIn(fn: String): SaveableCallShape? = rememberSaveableShapes[fn]

    /** The `String` constant arguments the [callee] call site inside [fn] was given (empty if none). */
    fun stringArgsOf(fn: String, callee: String): List<String> =
      stringConstArgs["$fn::$callee"].orEmpty()

    /** The `X::class` arguments the [callee] call site inside [fn] was given, fully qualified (empty if none). */
    fun classArgsOf(fn: String, callee: String): List<String> =
      classRefArgs["$fn::$callee"].orEmpty()
  }

  fun compile(
    workDir: File,
    sources: Map<String, String>,
    promote: Boolean,
    wrapEntryRoot: Boolean = false,
    typedState: Boolean = true,
    crossModuleExitRegistrars: List<String> = emptyList(),
    /** Run the Android/JVM typed-state pass ([RememberSaveableTypedStateExtension]) before the capture. */
    typedSaveable: Boolean = false,
  ): Result {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    val srcFiles = sources.map { (name, text) -> File(srcDir, name).apply { writeText(text) } }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val callees = mutableListOf<String>()
    val inputsShapes = mutableMapOf<String, InputsShape>()
    val saveableShapes = mutableMapOf<String, SaveableCallShape>()
    val stringArgs = mutableMapOf<String, List<String>>()
    val classArgs = mutableMapOf<String, List<String>>()
    val intArgs = mutableMapOf<String, List<Int>>()
    val disposable = Disposer.newDisposable("PreInProcessCompiler")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "promoter-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(hostClasspath())
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }

      // Order matters: the promoter / entry-root wrapper mutate the tree, then the capture reads the
      // mutated result, and the compiler runs IR extensions in registration order.
      configuration.registerIrExtensionsForTest(
        *buildList<IrGenerationExtension> {
          if (typedSaveable) add(RememberSaveableTypedStateExtension())
          if (promote) add(RememberSaveablePromoteExtension(typedState, collector))
          if (wrapEntryRoot) add(ComposeEntryRootWrapExtension(crossModuleExitRegistrars, collector))
          add(CalleeCaptureExtension(callees, inputsShapes, saveableShapes, stringArgs, classArgs, intArgs))
        }.toTypedArray(),
      )

      val ok = compileForTest(configuration, disposable)
      check(srcFiles.isNotEmpty())
      return Result(
        if (ok) 0 else 1,
        messages.toList(),
        callees.toList(),
        inputsShapes.toMap(),
        saveableShapes.toMap(),
        stringArgs.toMap(),
        classArgs.toMap(),
        intArgs.toMap(),
      )
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private fun hostClasspath(): List<File> {
    val cp = System.getProperty("java.class.path").orEmpty()
    return cp.split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map { File(it) }
      .filter { it.exists() }
  }
}

/**
 * A read-only IR extension that records `"<enclosingFn>::<callee>"` for every call (so a test can
 * assert which call sites the promoter rewrote) and, for each promoted `rememberSaveable`, the shape
 * of its `inputs` vararg (element count + whether a spread survived), so a test can assert the
 * `remember`'s keys were carried across intact. Registered after the promoter.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class CalleeCaptureExtension(
  private val sink: MutableList<String>,
  private val inputsSink: MutableMap<String, PreInProcessCompiler.InputsShape>,
  private val shapeSink: MutableMap<String, PreInProcessCompiler.SaveableCallShape>,
  private val stringArgSink: MutableMap<String, List<String>>,
  private val classArgSink: MutableMap<String, List<String>>,
  private val intArgSink: MutableMap<String, List<Int>> = mutableMapOf(),
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    moduleFragment.transform(
      object : IrElementTransformerVoid() {
        private var enclosing: String = "<file>"
        override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
          val prev = enclosing
          enclosing = declaration.name.asString()
          val result = super.visitSimpleFunction(declaration)
          enclosing = prev
          return result
        }

        override fun visitCall(expression: IrCall): IrExpression {
          val calleeName = expression.symbol.owner.name.asString()
          sink += "$enclosing::$calleeName"
          val strings = expression.arguments.mapNotNull { (it as? IrConst)?.value as? String }
          if (strings.isNotEmpty()) stringArgSink["$enclosing::$calleeName"] = strings
          val ints = expression.arguments.mapNotNull { (it as? IrConst)?.value as? Int }
          // Every call site of the callee in the function, in visit order.
          if (ints.isNotEmpty()) intArgSink.merge("$enclosing::$calleeName", ints) { a, b -> a + b }
          val classRefs = expression.arguments.mapNotNull {
            ((it as? IrClassReference)?.symbol as? IrClassSymbol)?.owner?.kotlinFqName?.asString()
          }
          if (classRefs.isNotEmpty()) classArgSink["$enclosing::$calleeName"] = classRefs
          if (calleeName == "rememberSaveable") {
            val params = expression.symbol.owner.parameters
            val inputsIdx = params.indexOfFirst { it.varargElementType != null }
            val vararg = inputsIdx.takeIf { it >= 0 }?.let { expression.arguments[it] } as? IrVararg
            if (vararg != null) {
              intArgSink["$enclosing::rememberSaveable#inputs"] =
                vararg.elements.mapNotNull { (it as? IrConst)?.value as? Int }
              inputsSink[enclosing] = PreInProcessCompiler.InputsShape(
                elementCount = vararg.elements.size,
                hasSpread = vararg.elements.any { it is IrSpreadElement },
              )
            }
            val saverIdx = params.indexOfFirst { it.name.asString() == "saver" }
            val keyIdx = params.indexOfFirst { it.name.asString() == "key" }
            shapeSink[enclosing] = PreInProcessCompiler.SaveableCallShape(
              params = params.joinToString(",") { it.name.asString() },
              saverFilled = saverIdx >= 0 && expression.arguments[saverIdx] != null,
              keyFilled = keyIdx >= 0 && expression.arguments[keyIdx] != null,
            )
          }
          return super.visitCall(expression)
        }
      },
      null,
    )
  }
}
