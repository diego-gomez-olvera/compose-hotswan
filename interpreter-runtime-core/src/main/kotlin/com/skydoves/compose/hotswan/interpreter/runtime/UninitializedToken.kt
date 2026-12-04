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
 * Placeholder pushed by the JVMS NEW opcode for an allocated but not yet initialized instance, until
 * INVOKESPECIAL `<init>` runs.
 *
 * The JDK has no public way to run a constructor on an existing instance (`Constructor.newInstance`
 * always allocates), so allocation is deferred: NEW pushes this token, INVOKESPECIAL calls
 * `Constructor.newInstance(args)`, and [Frame.replaceAllRefs] replaces every reference to the token
 * with the real instance, after which the token is unreachable.
 *
 * [internalName] is for diagnostics only; the INVOKESPECIAL handler reads the class from the bytecode.
 */
internal class UninitializedToken(val internalName: String) {
  override fun toString(): String = "UninitializedToken($internalName)"
}
