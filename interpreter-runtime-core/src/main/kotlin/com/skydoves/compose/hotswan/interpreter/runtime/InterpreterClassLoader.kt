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
package com.skydoves.compose.hotswan.interpreter.runtime

/**
 * Process-wide `ClassLoader` for interpreter-resident classes, currently a pass-through to the
 * system class loader.
 *
 * Instrumented user classes keep their names and live in the app's DEX (the compiler rewrites their
 * bodies, not their loader), so the parent already resolves them and reflection on them returns the
 * rewritten shape. The interpreter itself reads pushed classes as raw bytes through ASM and never
 * needs `Class` instances for them. This class gives future code that does need a HotSwan-aware
 * loader a single instance ([INSTANCE]) to acquire.
 */
internal class InterpreterClassLoader private constructor(
  parent: ClassLoader,
) : ClassLoader(parent) {

  override fun findClass(name: String): Class<*> {
    // Pass through: user classes are resolved by the parent. Exposing pushed class bytes as `Class`
    // instances would go here (a cache plus `defineClass` from the class table's bytes, falling back
    // to `super.findClass`).
    return super.findClass(name)
  }

  internal companion object {
    /**
     * The single instance. Lazy so the parent loader is captured on first access rather than at class
     * init, when the host's loader chain may not be fully set up yet (on Android, before
     * `attachBaseContext`).
     */
    val INSTANCE: InterpreterClassLoader by lazy {
      InterpreterClassLoader(parent = ClassLoader.getSystemClassLoader())
    }
  }
}
