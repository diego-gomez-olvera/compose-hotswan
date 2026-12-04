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

import androidx.compose.runtime.Composer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A stream that stops running retires the interpreted keys no other stream reads.
 *
 * The runtime counts a literal patch as consumed only for a key some reader registered. If a stream that was
 * reverted, uninstalled or replaced by a compiled delta body left its `i:` keys registered, a patch the IDE sent
 * under one would count as consumed while the compiled body now on screen reads the key without the prefix: green
 * over a stale screen. [HotSwanBlocks] names the keys a stream stops reading to [HotSwanLiteralReads.retire], and
 * only those no other installed stream still reads.
 */
class LiteralReadRetireTest {

    private val retired = ArrayList<Set<String>>()
    private var nativeBefore = false

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        nativeBefore = HotSwanNativeBlocks.enabled
        HotSwanLiteralReads.reader = { _, default, _ -> default }
        HotSwanLiteralReads.retire = { retired += it.toSet() }
    }

    @AfterTest
    fun tearDown() {
        HotSwanLiteralReads.retire = null
        HotSwanBlocks.clear()
        HotSwanLiteralReads.reader = null
        HotSwanNativeBlocks.enabled = nativeBefore
    }

    /** A stream that reads each of [keys] through the overlay and drops the value. */
    private fun reading(vararg keys: String): OpStream {
        val ops = ArrayList<Int>()
        val consts = ArrayList<Any?>()
        for (key in keys) {
            ops += listOf(OP_LOAD_LITERAL, consts.size, consts.size + 1, LITERAL_KIND_PLAIN, OP_POP)
            consts += key
            consts += 5
        }
        return OpStream(ops.toIntArray(), consts.toTypedArray())
    }

    @Test
    fun aKeyIsRetiredOnlyWhenNoInstalledStreamReadsItAnyMore() {
        assertTrue(HotSwanBlocks.install(1, reading("i:R.kt:1", "i:R.kt:2")))
        assertTrue(HotSwanBlocks.install(2, reading("i:R.kt:2", "i:R.kt:3")))
        assertEquals(emptyList(), retired, "installing retires nothing")

        HotSwanBlocks.uninstall(1)
        assertEquals(listOf(setOf("i:R.kt:1")), retired, "R.kt:2 is still read by the stream at key 2")

        assertTrue(HotSwanBlocks.install(2, reading("i:R.kt:3", "i:R.kt:9")))
        assertEquals(setOf("i:R.kt:2"), retired.last(), "a replacing stream keeps what it still reads")

        HotSwanNativeBlocks.enabled = true
        val compiled: (Any?, Composer, Int) -> Any? = { _, _, _ -> null }
        assertTrue(HotSwanBlocks.installNative(2, compiled))
        assertEquals(setOf("i:R.kt:3", "i:R.kt:9"), retired.last(), "a compiled body reads no interpreted key")
    }

    @Test
    fun aResetRetiresEveryKeyItsStreamsRead() {
        assertTrue(HotSwanBlocks.install(1, reading("i:R.kt:1")))
        assertTrue(HotSwanBlocks.install(2, reading("i:R.kt:2")))
        HotSwanBlocks.clear()
        assertEquals(setOf("i:R.kt:1", "i:R.kt:2"), retired.flatten().toSet())
    }

    @Test
    fun aStringConstInTheNamespaceCountsAsARead() {
        assertTrue(HotSwanBlocks.install(1, OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_POP), arrayOf<Any?>("i:not-read"))))
        HotSwanBlocks.uninstall(1)
        assertEquals(
            listOf(setOf("i:not-read")),
            retired,
            "a string const in the namespace counts as a read key: over-retiring costs a structural reload, never a stale screen",
        )
    }
}
