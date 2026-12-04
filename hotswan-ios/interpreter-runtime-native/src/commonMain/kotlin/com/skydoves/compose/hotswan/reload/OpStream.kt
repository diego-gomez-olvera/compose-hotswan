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
package com.skydoves.compose.hotswan.reload

/**
 * An op-stream: opcodes ([ops]) and a constant pool ([consts]: `Int | Boolean | String | nested OpStream`).
 * The data type the wire codec decodes and `install` receives; the interpreter lives in the Compose runtime.
 */
class OpStream(val ops: IntArray, val consts: Array<Any?>) {

  /**
   * Runtime-only: const indices whose value changed against the replaced stream, so the `remember {}`
   * initialisers built from them re-run once. Set by `RememberFactoryReinit.armReinit` and cleared after one
   * composition pass (otherwise the state could never change again). Carried on the stream so nested
   * sub-streams have it too.
   */
  var reinitConsts: IntArray? = null

  /**
   * Runtime-only: const indices of `remember { <literal> }` factories, re-run only when the live slot
   * differs from the literal. Unlike [reinitConsts] this needs no previous stream, so it also works on the
   * first install over compiled code. Set and cleared like [reinitConsts].
   */
  var reinitCheckedConsts: IntArray? = null
}
