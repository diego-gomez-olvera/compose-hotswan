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

import com.skydoves.compose.hotswan.interpreter.compiler.pre.ComposeEntryRootWrapExtension.Companion.parseTopLevelCallableId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [ComposeEntryRootWrapExtension.parseTopLevelCallableId], the cross-module fqName →
 * [org.jetbrains.kotlin.name.CallableId] parse the entry-root wrap pass uses to resolve a dependency module's
 * `@HotSwanExitRegistrarFn` registrar. A top-level fqName splits on its last dot: prefix = package, suffix =
 * callable name; blank or malformed inputs yield `null` (skipped gracefully).
 */
class CrossModuleExitRegistrarParseTest {

  @Test fun `packaged top-level fqName splits into package plus callable`() {
    val id = parseTopLevelCallableId("com.example.dep.registerDepExits")
    assertEquals("com.example.dep", id!!.packageName.asString())
    assertEquals("registerDepExits", id.callableName.asString())
  }

  @Test fun `single-segment package still parses`() {
    val id = parseTopLevelCallableId("app.registerExits")
    assertEquals("app", id!!.packageName.asString())
    assertEquals("registerExits", id.callableName.asString())
  }

  @Test fun `no-package top-level function parses with the root package`() {
    val id = parseTopLevelCallableId("registerExits")
    // A root-package top-level function: empty package, the whole string is the callable name.
    assertEquals("", id!!.packageName.asString())
    assertEquals("registerExits", id.callableName.asString())
  }

  @Test fun `surrounding whitespace is trimmed`() {
    val id = parseTopLevelCallableId("  com.a.b.reg  ")
    assertEquals("com.a.b", id!!.packageName.asString())
    assertEquals("reg", id.callableName.asString())
  }

  @Test fun `blank empty leading-dot and trailing-dot inputs are rejected`() {
    assertNull(parseTopLevelCallableId(""))
    assertNull(parseTopLevelCallableId("   "))
    assertNull(parseTopLevelCallableId(".registerExits"))
    assertNull(parseTopLevelCallableId("com.example."))
  }
}
