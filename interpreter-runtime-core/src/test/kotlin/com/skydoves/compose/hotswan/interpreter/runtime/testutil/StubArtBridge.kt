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
package com.skydoves.compose.hotswan.interpreter.runtime.testutil

import com.skydoves.compose.hotswan.interpreter.runtime.ArtBridge

/**
 * Test-only [ArtBridge] used by the opcode contract suite. Every method throws: the suite's tests deliberately
 * avoid every opcode that has to cross into ART (INVOKE-family, GETFIELD, PUTFIELD, GETSTATIC, PUTSTATIC, NEW,
 * CHECKCAST, INSTANCEOF, ANEWARRAY, MULTIANEWARRAY). If a test accidentally hits one of these, the
 * NotImplementedError pins the leak immediately rather than producing a confusing cascade failure.
 *
 * Opcode tests that need ART (a focused INVOKESTATIC test against `java.lang.Math.abs`, for example) should pass
 * a custom subclass that overrides exactly [invoke] (or whichever method) and leaves the rest throwing. This keeps
 * each test's allowed-side-effects surface tight and auditable.
 */
internal open class StubArtBridge : ArtBridge {
  override fun invoke(
    opcode: Int,
    ownerInternalName: String,
    name: String,
    descriptor: String,
    receiver: Any?,
    args: Array<Any?>,
  ): Any? = throw NotImplementedError(
    "StubArtBridge.invoke: test reached an INVOKE op (op=$opcode $ownerInternalName.$name$descriptor) — " +
      "either the test's synthetic bytecode shouldn't be calling out, or the test needs a custom bridge.",
  )

  override fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any? =
    throw NotImplementedError("StubArtBridge.getStaticField: $ownerInternalName.$name$descriptor")

  override fun putStaticField(ownerInternalName: String, name: String, descriptor: String, value: Any?) =
    throw NotImplementedError("StubArtBridge.putStaticField: $ownerInternalName.$name$descriptor = $value")

  override fun getInstanceField(ownerInternalName: String, receiver: Any, name: String, descriptor: String): Any? =
    throw NotImplementedError("StubArtBridge.getInstanceField: $ownerInternalName.$name$descriptor")

  override fun putInstanceField(ownerInternalName: String, receiver: Any, name: String, descriptor: String, value: Any?) =
    throw NotImplementedError("StubArtBridge.putInstanceField: $ownerInternalName.$name$descriptor = $value")

  override fun allocateInstance(ownerInternalName: String): Any =
    throw NotImplementedError("StubArtBridge.allocateInstance: $ownerInternalName")

  override fun loadArtClass(internalName: String): Class<*> =
    throw NotImplementedError("StubArtBridge.loadArtClass: $internalName")

  /**
   * No-op, deliberately not a `NotImplementedError` like its siblings.
   *
   * `StackInterpreter.forceArtClassInitialization` reaches this only for a subclass that overrode [loadArtClass]
   * to hand back a real host `Class` standing in for the DEX twin. Running that stand-in's `<clinit>` is
   * meaningless for a synthetic-bytecode test, and the caller treats the whole call as best-effort anyway (it
   * swallows throwables), so throwing here would carry no signal while making the intent look accidental.
   */
  override fun initializeArtClass(internalName: String): Unit = Unit
}
