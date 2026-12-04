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
package com.skydoves.compose.hotswan.analyzer

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The record a literal edit leaves for the next session. It feeds a compile baseline, so a record that
 * cannot prove it is intact must read as unreadable, never as a text: a wrong compile baseline names wrong keys.
 */
class LiteralBaselineStoreTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun store() = LiteralBaselineStore(File(tmp.root, "store"))

  private fun source(name: String = "Foo.kt"): String = File(tmp.newFolder(), name).apply { writeText("x") }.path

  @Test fun `a record reads back byte for byte, CRLF and non-ASCII included`() {
    val store = store()
    val path = source()
    val compile = "fun a() {\r\n  Text(\"한글 ✓\")\r\n}\r\n"
    val pushed = compile.replace("✓", "✗")
    store.write(path, compile, pushed)
    val read = store.read(path) as LiteralBaselineStore.Read.Found
    assertEquals(compile, read.record.compileText)
    assertEquals(pushed, read.record.pushedText)
  }

  @Test fun `a file with no record is absent, not unreadable`() {
    assertTrue(store().read(source()) is LiteralBaselineStore.Read.Absent)
  }

  @Test fun `a record whose text no longer matches its digest is unreadable`() {
    val store = store()
    val path = source()
    store.write(path, "compile 24", "pushed 30")
    val file = File(tmp.root, "store").listFiles()!!.single()
    file.writeText(file.readText().replace("pushed 30", "pushed 31"))
    val read = store.read(path)
    assertTrue("a tampered text must not read as a baseline: $read", read is LiteralBaselineStore.Read.Unreadable)
  }

  @Test fun `a truncated record is unreadable`() {
    val store = store()
    val path = source()
    store.write(path, "compile text", "pushed text")
    val file = File(tmp.root, "store").listFiles()!!.single()
    file.writeText(file.readText().dropLast(5))
    assertTrue(store.read(path) is LiteralBaselineStore.Read.Unreadable)
  }

  @Test fun `a record names its source, so another file's record is never read as this one's`() {
    val store = store()
    val mine = source("Foo.kt")
    val other = source("Foo.kt")
    store.write(other, "other compile", "other pushed")
    val dir = File(tmp.root, "store")
    // Put the other file's record under this file's name, as a copied store or a moved project would.
    store.write(mine, "mine", "mine 2")
    val mineRecord = dir.listFiles()!!.single { it.readText().contains("source: ${File(mine).canonicalPath}\n") }
    val otherRecord = dir.listFiles()!!.single { it != mineRecord }
    otherRecord.copyTo(mineRecord, overwrite = true)
    assertTrue(store.read(mine) is LiteralBaselineStore.Read.Unreadable)
  }

  @Test fun `delete removes the record and a rewrite replaces it`() {
    val store = store()
    val path = source()
    store.write(path, "a", "b")
    store.write(path, "a", "c")
    assertEquals("c", (store.read(path) as LiteralBaselineStore.Read.Found).record.pushedText)
    assertEquals(1, File(tmp.root, "store").listFiles()!!.size)
    store.delete(path)
    assertTrue(store.read(path) is LiteralBaselineStore.Read.Absent)
    assertFalse(File(tmp.root, "store").listFiles()!!.any { it.name.endsWith(".tmp") })
  }
}
