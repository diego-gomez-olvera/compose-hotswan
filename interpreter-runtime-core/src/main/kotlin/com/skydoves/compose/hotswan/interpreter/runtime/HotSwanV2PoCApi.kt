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
 * Opt-in marker for the early interpreter entry API (for example
 * `setContentInterpreted(fixtureAssetName, internalName, nameAndDesc, vararg userArgs)` and
 * [Interpreter]), whose shape may change in a binary-incompatible way.
 *
 * Lives in the interpreter core because both core declarations ([Interpreter]) and the Android shell
 * (`HotSwanRoot`) carry it.
 */
@RequiresOptIn(
  level = RequiresOptIn.Level.WARNING,
  message = "Early HotSwan interpreter entry API: its shape may change in a binary-incompatible " +
    "way. Acknowledge with @OptIn(HotSwanV2PoCApi::class).",
)
@Retention(AnnotationRetention.BINARY)
public annotation class HotSwanV2PoCApi
