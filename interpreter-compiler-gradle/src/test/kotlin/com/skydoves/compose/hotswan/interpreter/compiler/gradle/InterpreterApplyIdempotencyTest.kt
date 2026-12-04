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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.APPLIED_MARKER_KEY
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.claimApplyOnce
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the cross-classloader idempotency guard ([InterpreterCompilerGradlePlugin.claimApplyOnce])
 * that lets a Desktop KMP consumer apply HotSwan to both an app module and a shared KMP library
 * without the `Cannot add extension with name 'hotSwanCompiler'` build failure, and without
 * `apply false` at the root.
 *
 * A shared library can be handed the plugin twice: by class from the app's `propagateToSubprojects`
 * and by id from its own `alias(...)`. Those come from different classloaders, so `apply()` runs twice
 * and a classloader-local flag cannot dedup them. The guard therefore records its marker on the core
 * project's `String`-keyed `extraProperties`, the one store both classloaders share.
 *
 * The guard is a pure companion function asserted against a real Gradle `Project`, because AGP is
 * `compileOnly` and absent from this test runtime (see [InterpreterDebugOnlyTest]).
 */
class InterpreterApplyIdempotencyTest {

  private fun newProject() = ProjectBuilder.builder().build()

  @Test
  fun `first apply claims the project, every later apply short-circuits`() {
    val project = newProject()
    // The first plugin instance (whichever classloader loaded it) runs the full apply().
    assertTrue("the first apply() must proceed and wire the module", claimApplyOnce(project))
    // The second instance (the other classloader's copy reaching apply() on the same project)
    // must be a no-op so `extensions.create("hotSwanCompiler", ...)` never runs twice.
    assertFalse("a second apply() on the same project must short-circuit", claimApplyOnce(project))
    // ...and a third (Gradle can route more than two apply paths at a module).
    assertFalse("further apply()s must keep short-circuiting", claimApplyOnce(project))
  }

  @Test
  fun `guard records its marker on the project's shared, String-keyed extraProperties`() {
    val project = newProject()
    assertFalse("no marker before the first apply", project.extensions.extraProperties.has(APPLIED_MARKER_KEY))

    claimApplyOnce(project)

    // `extraProperties` is owned by the core `Project`, not by a plugin classloader, so a marker
    // written by one loaded copy of the plugin is seen by every other copy. A
    // `findByType(InterpreterExtension::class)` probe would be classloader-scoped.
    assertTrue(
      "the guard must mark the shared extraProperties so other classloaders' copies see it",
      project.extensions.extraProperties.has(APPLIED_MARKER_KEY),
    )
  }

  @Test
  fun `stored marker value is a bootstrap-classloader type (no cross-classloader ClassCastException)`() {
    val project = newProject()
    claimApplyOnce(project)

    // The value must be a core JDK type (java.lang.Boolean) so a different plugin classloader
    // reading it never has to load a plugin-owned class; a plugin-defined type would throw a
    // ClassCastException on the cross-classloader read.
    val stored = project.extensions.extraProperties.get(APPLIED_MARKER_KEY)
    assertTrue(
      "marker value must be a core java.lang.Boolean, got ${stored?.javaClass}",
      stored is Boolean,
    )
    assertEquals(true, stored)
  }

  @Test
  fun `the marker key is the documented, stable, fully-qualified string`() {
    // The key is part of the guard's cross-classloader contract; pin it so a rename can't silently
    // split the two classloaders' views (each would then think it is the first applier again).
    assertEquals("com.skydoves.compose.hotswan.compiler.applied", APPLIED_MARKER_KEY)
  }

  @Test
  fun `the guard is per-project, not a global static flag`() {
    // Two independent modules (e.g. `:app` and `:common`) must each get exactly one full apply.
    // A static/global boolean would wrongly short-circuit the second project's first apply.
    val app = newProject()
    val common = newProject()

    assertTrue("`:app`'s first apply must proceed", claimApplyOnce(app))
    assertTrue("`:common`'s first apply must ALSO proceed (independent project)", claimApplyOnce(common))

    assertFalse("`:app`'s second apply short-circuits", claimApplyOnce(app))
    assertFalse("`:common`'s second apply short-circuits", claimApplyOnce(common))
  }

  // ---- End-to-end: the actual `apply(Project)`, twice, must not double-register ----

  /**
   * Applying the plugin to the same project twice (a shared KMP library reached both by the app's
   * by-class propagation and by its own by-id `alias(...)`) must not throw "Cannot add extension with
   * name 'hotSwanCompiler'".
   *
   * The full `apply()` can run here because on a bare project the AGP `plugins.withId(...)` callbacks
   * never fire, so no `compileOnly` AGP class is loaded. Two plugin instances stand in for the two
   * classloader-loaded copies.
   */
  @Test
  fun `applying the plugin twice to one project does not double-register the extension`() {
    val project = newProject()

    // First applier (e.g. the shared module's own `alias(libs.plugins.hotswan.compiler)`).
    InterpreterCompilerGradlePlugin().apply(project)
    // Second applier (e.g. the app's `propagateToSubprojects` reaching the same module by class):
    // must short-circuit rather than throw the "extension already registered" failure.
    InterpreterCompilerGradlePlugin().apply(project)

    // The `hotSwanCompiler` extension exists exactly once and is the real typed extension, so the
    // shared module still has a working `hotSwanCompiler { ... }` DSL and all downstream wiring.
    val ext = project.extensions.findByName(InterpreterExtension.EXTENSION_NAME)
    assertTrue("`hotSwanCompiler` extension must be present after a double apply", ext is InterpreterExtension)
    assertTrue("the cross-classloader marker must be set", project.extensions.extraProperties.has(APPLIED_MARKER_KEY))
  }
}
