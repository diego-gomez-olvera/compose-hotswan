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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.ADAPTER_EXCLUSIONS_MANIFEST_RELATIVE_PATH
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.ADAPTER_SUBJECTS_MANIFEST_RELATIVE_PATH
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.EXIT_REGISTRARS_MANIFEST_RELATIVE_PATH
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.EXIT_REGISTRY_IDS_MANIFEST_RELATIVE_PATH
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.OP_STREAM_MANIFEST_RELATIVE_PATH
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.m1SideEffectOutputs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.opStreamManifestOutputs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.residentSideEffectOutputs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the side-effect manifest output declarations the iOS-sim compile tasks get (the pure half). The
 * compiler plugins write `build/generated/hotswan-v2/{op-stream-manifest, exit-registrars,
 * op-stream-adapter-subjects}.json` from inside the Kotlin compile action; undeclared, a FROM-CACHE compile
 * under `org.gradle.caching=true` would restore only the klib, so the cross-module exit aggregation would go
 * empty and the fast gate would see no manifest (silent-stale). Each file is declared as a named output of
 * the producing compile task ([InterpreterCompilerGradlePlugin.declareHotswanSideEffectOutputs]); these
 * tests pin the pure flag→outputs mapping, the writer-contract relative paths, and the property-name
 * uniqueness the build cache requires. The live `task.outputs.file` wiring needs a real `KotlinNativeTarget`
 * (the harness limitation `IosSimulatorReloadGateTest` documents), so the FROM-CACHE restore itself is not
 * covered here.
 */
class HotswanSideEffectOutputsTest {

  // ---- the writer-contract paths (textually synced with the compiler modules' RELATIVE_PATH consts) ----

  @Test fun `relative paths match the compiler-side manifest writers`() {
    assertEquals("generated/hotswan-v2/op-stream-manifest.json", OP_STREAM_MANIFEST_RELATIVE_PATH)
    assertEquals("generated/hotswan-v2/exit-registrars.json", EXIT_REGISTRARS_MANIFEST_RELATIVE_PATH)
    assertEquals(
      "generated/hotswan-v2/op-stream-adapter-subjects.json",
      ADAPTER_SUBJECTS_MANIFEST_RELATIVE_PATH,
    )
    assertEquals(
      "generated/hotswan-v2/op-stream-adapter-exclusions.json",
      ADAPTER_EXCLUSIONS_MANIFEST_RELATIVE_PATH,
    )
    assertEquals(
      "generated/hotswan-v2/exit-registry-ids.json",
      EXIT_REGISTRY_IDS_MANIFEST_RELATIVE_PATH,
    )
  }

  // ---- pre-plugin manifest output (the iOS-sim promote/manifest compile) ----

  @Test fun `manifest pass on declares exactly the op-stream manifest file`() {
    assertEquals(
      listOf("hotswanOpStreamManifest" to "generated/hotswan-v2/op-stream-manifest.json"),
      opStreamManifestOutputs(manifestEnabled = true),
    )
  }

  @Test fun `manifest pass off declares nothing (byte-identical compile)`() {
    assertEquals(emptyList<Pair<String, String>>(), opStreamManifestOutputs(manifestEnabled = false))
  }

  // ---- main-plugin side-effect outputs (exit-registrars + adapter-subjects + exclusions sidecar) -------

  @Test fun `m1 adapter on declares exit-registrars, adapter-subjects and the exclusions sidecar`() {
    // The exclusions sidecar is written by the same pass into the same dir and is subject to the same
    // FROM-CACHE disappearance; undeclared, a cached compile leaves the IDE pre-gate unable to name why a
    // composable is not fast-leg reloadable (graceful degradation, but avoidable).
    // The registered-ID sidecar is the same story with a sharper failure mode: it exists to be diffed
    // against the op-stream manifest's emitted ids, so a silently missing or stale copy would make the
    // false-covered check report a clean bill for a build it never actually saw.
    val expected = listOf(
      "hotswanExitRegistrarsManifest" to "generated/hotswan-v2/exit-registrars.json",
      "hotswanExitRegistryIdsManifest" to "generated/hotswan-v2/exit-registry-ids.json",
      "hotswanAdapterSubjectsManifest" to "generated/hotswan-v2/op-stream-adapter-subjects.json",
      "hotswanAdapterExclusionsManifest" to "generated/hotswan-v2/op-stream-adapter-exclusions.json",
    )
    assertEquals(expected, m1SideEffectOutputs(m1AdapterEnabled = true, reloadAdapterBlanketEnabled = false))
    assertEquals(expected, m1SideEffectOutputs(m1AdapterEnabled = false, reloadAdapterBlanketEnabled = true))
    assertEquals(expected, m1SideEffectOutputs(m1AdapterEnabled = true, reloadAdapterBlanketEnabled = true))
  }

  @Test fun `m1 passes off declare nothing (byte-identical compile)`() {
    assertEquals(
      emptyList<Pair<String, String>>(),
      m1SideEffectOutputs(m1AdapterEnabled = false, reloadAdapterBlanketEnabled = false),
    )
  }

  // ---- the installed build's record for a resident save ---------

  @Test fun `the resident argv is declared on the iOS simulator, and the promotion set only with its pass`() {
    // Both are read as the installed klib's; a FROM-CACHE hit that restored the klib and not them would pair the klib
    // with another compile's argv or promotion status.
    assertEquals(
      listOf(
        "hotswanResidentArgv" to "generated/hotswan-v2/resident-argv.txt",
        "hotswanPromotionSet" to "generated/hotswan-v2/op-stream-promotion-set.json",
      ),
      residentSideEffectOutputs(isIosSim = true, promoteFileLocalRefs = true),
    )
    assertEquals(
      listOf("hotswanResidentArgv" to "generated/hotswan-v2/resident-argv.txt"),
      residentSideEffectOutputs(isIosSim = true, promoteFileLocalRefs = false),
    )
    assertEquals(emptyList<Pair<String, String>>(), residentSideEffectOutputs(isIosSim = false, promoteFileLocalRefs = false))
  }

  // ---- cache-safety invariants: file-level declarations with unique, stable property names ----

  @Test fun `every declared output is a file under the hotswan dir with a unique property name`() {
    val all = opStreamManifestOutputs(true) + m1SideEffectOutputs(true, true) + residentSideEffectOutputs(true, true)
    assertEquals("property names must be unique", all.size, all.map { it.first }.toSet().size)
    assertEquals("relative paths must be unique", all.size, all.map { it.second }.toSet().size)
    all.forEach { (name, rel) ->
      // The resident argv is the one text record among them; still a file.
      assertTrue("declares FILES, never the shared dir: $rel", rel.endsWith(".json") || rel.endsWith(".txt"))
      assertTrue("stays inside the hotswan generated dir: $rel", rel.startsWith("generated/hotswan-v2/"))
      assertTrue("stable property-name prefix: $name", name.startsWith("hotswan"))
    }
    // `op-stream-baseline.json` (HotReloadIosTask's promote sidecar, same dir) must never be declared a
    // compile output: a compile FROM-CACHE restore would wipe the promoted baseline between reloads.
    assertTrue(all.none { it.second.endsWith("op-stream-baseline.json") })
  }
}
