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
package com.skydoves.compose.hotswan.ios

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.SaverScope
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for the `@Serializable` savers ([hotswanSerializableSaver] / [hotswanSerializableStateSaver] /
 * [hotswanSerializableListSaver]), the `Saver`s the promote pass injects for a plain
 * `remember { <@Serializable T> }` / `remember { mutableStateOf(<@Serializable T>) }`. Proves: (1) `save`
 * reduces the domain object to a plain, codec-encodable JSON `String`; (2) `restore` decodes it back to an
 * equal value (every field intact); (3) an encode/decode failure reduces to `null` (a graceful whole reset,
 * the floor); and (4) the full cross-world round-trip through [HotSwanStateCodec] + [SaveableStateRegistry],
 * the byte path a warm-restart reload of a promoted `@Serializable` `remember` takes.
 */
class HotSwanSerializableSaverTest {

    @Serializable
    private data class Vec(val x: Int, val y: Int)

    @Serializable
    private data class Profile(val name: String, val age: Int, val tags: List<String>)

    private val scope = SaverScope { true }

    // ── single value ────────────────────────────────────────────────────────────
    @Test fun saverReducesToJsonStringAndRestoresEqualValue() {
        val saver = hotswanSerializableSaver(Vec.serializer())
        val saved = with(saver) { scope.save(Vec(3, 7)) }
        assertTrue(saved is String, "save must reduce to a codec-encodable String, got $saved")
        assertTrue(HotSwanStateCodec.isEncodable(saved), "the reduced form must be codec-encodable")

        val restored = saver.restore(saved)
        assertEquals(Vec(3, 7), restored, "restore must rebuild the value with every field intact")
    }

    @Test fun saverRoundTripsNestedFieldsAndCollections() {
        val saver = hotswanSerializableSaver(Profile.serializer())
        val original = Profile("hotswan", 2, listOf("kn", "compose"))
        val restored = saver.restore(with(saver) { scope.save(original) }!!)
        assertEquals(original, restored)
    }

    // ── MutableState<@Serializable> ───────────────────────────────────────────────
    @Test fun stateSaverReducesInnerAndRestoresFreshObservableState() {
        val saver = hotswanSerializableStateSaver(Vec.serializer())
        val saved = with(saver) { scope.save(mutableStateOf(Vec(5, 9))) }
        assertTrue(saved is String)

        val restored: MutableState<Vec>? = saver.restore(saved)
        assertEquals(Vec(5, 9), restored!!.value)
        // A real, writable MutableState (not a frozen snapshot): the call-site type the promoter expects.
        restored.value = Vec(1, 1)
        assertEquals(Vec(1, 1), restored.value)
    }

    // ── graceful floor (encode/decode throw → null) ───────────────────────────────
    /** A serializer whose `serialize` always throws; stands in for a contextual/polymorphic gap. */
    private object ThrowingSerializer : KSerializer<Vec> {
        override val descriptor: SerialDescriptor =
            PrimitiveSerialDescriptor("Throwing", PrimitiveKind.STRING)
        override fun serialize(encoder: Encoder, value: Vec): Unit = throw IllegalStateException("boom")
        override fun deserialize(decoder: Decoder): Vec = throw IllegalStateException("boom")
    }

    @Test fun saverReturnsNullWhenEncodeThrows() {
        val saver = hotswanSerializableSaver(ThrowingSerializer)
        // encode throws ⇒ save returns null ⇒ rememberSaveable skips the slot ⇒ init re-runs (reset).
        assertNull(with(saver) { scope.save(Vec(1, 2)) })
    }

    @Test fun saverReturnsNullWhenDecodeFails() {
        val saver = hotswanSerializableSaver(Vec.serializer())
        // Garbage / schema-incompatible json ⇒ decode throws ⇒ restore returns null ⇒ graceful reset.
        assertNull(saver.restore("not-valid-json{{"))
    }

    // ── list escape hatch ─────────────────────────────────────────────────────────
    @Test fun listSaverRoundTripsListOfSerializable() {
        val saver = hotswanSerializableListSaver(Vec.serializer())
        val original = listOf(Vec(0, 0), Vec(1, 2), Vec(3, 4))
        val saved = with(saver) { scope.save(original) }
        assertTrue(saved is String)
        assertEquals(original, saver.restore(saved))
    }

    // ── full cross-world reload round-trip (registry + codec) ─────────────────────
    @Test fun fullReloadRoundTripPreservesSerializableValue() {
        // World 1: exactly what a promoted `rememberSaveable(saver = hotswanSerializableSaver())` registers,
        // the saver's reduced (JSON String) save form.
        val saver = hotswanSerializableSaver(Vec.serializer())
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("h") { with(saver) { scope.save(Vec(42, 99)) } }

        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!

        // World 2: a fresh registry seeded from the file; `consumeRestored` → `saver.restore`.
        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        val restored = saver.restore(reg2.consumeRestored("h")!!)
        assertEquals(Vec(42, 99), restored, "the @Serializable value must survive the whole codec+registry path")
    }

    @Test fun fullReloadRoundTripPreservesSerializableMutableState() {
        val saver = hotswanSerializableStateSaver(Vec.serializer())
        val reg1 = SaveableStateRegistry(restoredValues = emptyMap(), canBeSaved = { true })
        reg1.registerProvider("h") { with(saver) { scope.save(mutableStateOf(Vec(7, 13))) } }

        val decoded = HotSwanStateCodec.decode(HotSwanStateCodec.encode(reg1.performSave()))!!

        val reg2 = SaveableStateRegistry(restoredValues = decoded, canBeSaved = { true })
        val restored = saver.restore(reg2.consumeRestored("h")!!)
        assertEquals(Vec(7, 13), restored!!.value)
    }
}
