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

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **Harness self-check for [RealComposeK2Compiler].**
 *
 * Every other `RealCompose*Test` in this module asserts on the effect of a real Compose lowering. If the
 * harness ever silently degraded to a plain compile (the plugin classpath property unset, the plugin jar
 * renamed, the order constraint dropped), those tests would keep passing while proving nothing. That is the
 * worst failure mode for these tests, so it gets its own explicit gate:
 *
 * 1. the fixture compiles clean against the real `androidx.compose.runtime` (not a stub),
 * 2. Compose's own lowering ran: the emitted composable carries a `$composer` parameter and Compose's
 *    `ComposableSingletons` / `sourceInformation` machinery is present,
 * 3. the hotswan plugin also ran and saw the lowered shape: it emitted its blanket exit registrar,
 * 4. `ComposerLambdaMemoization` specifically ran: a capturing lambda inside a composable body became a
 *    `remember`-cached lambda. This is the exact lowering [RealComposeMemoizationWrapperTest] depends on.
 */
class RealComposeHarnessSelfCheckTest {

  @get:Rule val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Button(onClick: () -> Unit) { onClick() }

    @Composable fun Screen(id: Int) {
      Button(onClick = { sink(id) })
    }

    fun sink(n: Int) { }
  """

  @Test fun `the harness really loads the Compose plugin, in front of the hotswan plugin`() {
    val workDir = tmp.newFolder("realcompose-selfcheck")
    val r = RealComposeK2Compiler.compile(
      workDir = workDir,
      moduleName = "selfcheck",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    val names = r.emittedClassInternalNames()

    // (1)+(2) Compose lowered `@Composable`. Read the actual method descriptor rather than grepping the
    // class bytes: a raw string match would also hit the constant pool of an un-lowered class that merely
    // mentions `Composer`, which is precisely the vacuous green this self-check exists to prevent.
    val screenKt = requireNotNull(r.bytesOf("demo/ScreenKt")) { "demo/ScreenKt not emitted; got $names" }
    val screenDescriptor = methodDescriptor(screenKt, "Screen")
    assertTrue(
      "Compose must have lowered `Screen(Int)` to carry \$composer/\$changed — descriptor was " +
        "$screenDescriptor. If it is plain `(I)V` the Compose plugin never ran and every RealCompose*Test " +
        "in this module is vacuous.",
      screenDescriptor == "(ILandroidx/compose/runtime/Composer;I)V",
    )

    // (3) The HotSwan plugin ran after it, on the lowered IR, and emitted its blanket registrar.
    assertTrue(
      "the hotswan blanket registrar must be emitted — otherwise the hotswan plugin never ran; " +
        "emitted classes were $names",
      names.any { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") },
    )

    // (4) `ComposerLambdaMemoization` specifically ran. The injector counts every same-span synthetic
    // wrapper its innermost-wins rule displaced; that counter can only be non-zero if Compose actually
    // rewrote the `onClick` into `remember(caps) { <lambda> }`. This is the exact lowering
    // `RealComposeMemoizationWrapperTest` depends on, so proving it here keeps that test honest.
    val census = requireNotNull(r.registrarCensusLine) { "no registrar census line in ${r.pluginLog}" }
    assertTrue(
      "ComposerLambdaMemoization must have run — the census should report at least one displaced " +
        "Compose-memoization wrapper; got: $census",
      "Compose-memoization wrapper(s) displaced by the real lambda" in census,
    )
  }

  /** The JVM descriptor of the single static method named [name] in [classBytes]. */
  private fun methodDescriptor(classBytes: ByteArray, name: String): String {
    var found: String? = null
    org.jetbrains.org.objectweb.asm.ClassReader(classBytes).accept(
      object : org.jetbrains.org.objectweb.asm.ClassVisitor(
        org.jetbrains.org.objectweb.asm.Opcodes.ASM9,
      ) {
        override fun visitMethod(
          access: Int,
          methodName: String,
          descriptor: String,
          signature: String?,
          exceptions: Array<out String>?,
        ): org.jetbrains.org.objectweb.asm.MethodVisitor? {
          if (methodName == name) found = descriptor
          return null
        }
      },
      org.jetbrains.org.objectweb.asm.ClassReader.SKIP_CODE,
    )
    return requireNotNull(found) { "no method named $name" }
  }
}
