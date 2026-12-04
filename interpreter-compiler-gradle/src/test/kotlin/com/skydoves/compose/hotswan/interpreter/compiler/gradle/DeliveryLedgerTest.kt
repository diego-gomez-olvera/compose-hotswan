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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * **The pusher names what it delivers and asserts nothing it meant to send is missing.**
 *
 * The pure half of the contract. Every rule that decides which source file a class belongs to, and
 * whether an absent class is a legitimate thinning or a refusal, is pinned here; the call-site half
 * (that `HotReloadTask.push` actually feeds these functions the right lists, and subtracts every
 * refusal from the promoted fingerprint) is pinned by [PushDeliveryAssertionTest], which drives the
 * real `@TaskAction` against a real socket.
 *
 * Why this cannot false-refuse a warm push: the ledger's expectation is the gather after the
 * already-delivered filters have removed everything the app provably holds, so a legitimately thinned
 * file is counted in `alreadyLive` and is structurally unable to reach `withheld`.
 */
class DeliveryLedgerTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal valid `.class` with [name] (internal) and an optional `SourceFile` attribute. */
  private fun classBytes(name: String, source: String?): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (source != null) cw.visitSource(source, null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  // ── sourceFileNameOf ────────────────────────────────────────────────────────────────────────────

  @Test fun `sourceFileNameOf reads the SourceFile attribute`() {
    assertEquals("ExampleHome.kt", sourceFileNameOf(classBytes("a/b/ExampleHomeKt", "ExampleHome.kt")))
  }

  @Test fun `sourceFileNameOf is null when the class carries no SourceFile`() {
    assertNull(sourceFileNameOf(classBytes("a/b/Anon$1", null)))
  }

  @Test fun `sourceFileNameOf never throws on garbage`() {
    assertNull(sourceFileNameOf(byteArrayOf(1, 2, 3)))
    assertNull(sourceFileNameOf(ByteArray(0)))
  }

  // ── outermostInternalName ───────────────────────────────────────────────────────────────────────

  @Test fun `outermost strips every nesting level, and leaves a top-level name alone`() {
    assertEquals("a/b/C", outermostInternalName("a/b/C\$D\$1\$2"))
    assertEquals("a/b/C", outermostInternalName("a/b/C"))
    assertEquals("C", outermostInternalName("C\$1"))
    // A leading `$` in the simple name is not a nesting marker; never produce an empty name.
    assertEquals("a/b/\$weird", outermostInternalName("a/b/\$weird"))
  }

  // ── internalNameFromPath ────────────────────────────────────────────────────────────────────────

  @Test fun `internalNameFromPath recovers the name an unparseable class file cannot report`() {
    val root = tmp.newFolder("interp", "debug")
    val f = File(root, "com/x/Foo\$Bar.class").also {
      it.parentFile.mkdirs()
      it.writeText("junk")
    }
    assertEquals("com/x/Foo\$Bar", internalNameFromPath(f, listOf(root)))
  }

  @Test fun `internalNameFromPath picks the DEEPEST matching root and is null outside them all`() {
    val outer = tmp.newFolder("roots")
    val inner = File(outer, "interp/debug").also { it.mkdirs() }
    val f = File(inner, "com/x/Foo.class").also {
      it.parentFile.mkdirs()
      it.writeText("junk")
    }
    assertEquals("com/x/Foo", internalNameFromPath(f, listOf(outer, inner)))
    assertNull(internalNameFromPath(f, listOf(tmp.newFolder("elsewhere"))))
  }

  // ── buildDeliveryLedger: attribution ────────────────────────────────────────────────────────────

  @Test fun `an inlined lambda is attributed to its OUTER class's file, not the inlined-from library file`() {
    // On real output, `HomeViewModel$special$$inlined$map$1` declares `SafeCollector.common.kt` and a nav
    // host's `…$$inlined$entry$default$1` declares `EntryProvider.kt`: files the user has never opened.
    // Naming those would make the delivering line actively misleading.
    val ledger = buildDeliveryLedger(
      delivered = listOf(
        ClassOrigin("a/HomeViewModel", "HomeViewModel.kt"),
        ClassOrigin("a/HomeViewModel\$special\$\$inlined\$map\$1", "SafeCollector.common.kt"),
      ),
      withheld = emptyList(),
      alreadyLiveClassCount = 0,
    )
    assertEquals(listOf("HomeViewModel.kt"), ledger.deliveredFiles)
    assertEquals(0, ledger.unattributedDeliveredClassCount)
  }

  @Test fun `an inner class with NO SourceFile inherits its outer class's file`() {
    val ledger = buildDeliveryLedger(
      delivered = listOf(
        ClassOrigin("a/NiaAppState", "NiaAppState.kt"),
        ClassOrigin("a/NiaAppState\$hotswanInit\$\$inlined\$map\$1\$2\$1", null),
      ),
      withheld = emptyList(),
      alreadyLiveClassCount = 0,
    )
    assertEquals(listOf("NiaAppState.kt"), ledger.deliveredFiles)
    assertEquals("the inner class must be attributed, not counted as unnamed", 0, ledger.unattributedDeliveredClassCount)
  }

  @Test fun `a class whose outer is NOT in the push keeps its own SourceFile`() {
    val ledger = buildDeliveryLedger(
      delivered = listOf(ClassOrigin("a/Gone\$1", "Real.kt")),
      withheld = emptyList(),
      alreadyLiveClassCount = 0,
    )
    assertEquals(listOf("Real.kt"), ledger.deliveredFiles)
  }

  @Test fun `a class with no SourceFile and no outer in the push is counted, never silently dropped`() {
    val ledger = buildDeliveryLedger(
      delivered = listOf(ClassOrigin("a/Orphan\$1", null), ClassOrigin("a/Named", "Named.kt")),
      withheld = emptyList(),
      alreadyLiveClassCount = 0,
    )
    assertEquals(listOf("Named.kt"), ledger.deliveredFiles)
    assertEquals(1, ledger.unattributedDeliveredClassCount)
    assertEquals(2, ledger.deliveredClassCount)
  }

  @Test fun `delivered files are sorted and de-duplicated`() {
    val ledger = buildDeliveryLedger(
      delivered = listOf(
        ClassOrigin("a/ZKt", "Z.kt"),
        ClassOrigin("a/AKt", "A.kt"),
        ClassOrigin("a/AKt\$x\$1", null),
      ),
      withheld = emptyList(),
      alreadyLiveClassCount = 0,
    )
    assertEquals(listOf("A.kt", "Z.kt"), ledger.deliveredFiles)
  }

  // ── buildDeliveryLedger: the refusal half, and the plus-only guarantee ───────────────────────────

  @Test fun `a refusal is grouped by source file, counted, and carries its mechanism`() {
    val ledger = buildDeliveryLedger(
      delivered = listOf(ClassOrigin("a/OtherKt", "Other.kt")),
      withheld = listOf(
        ClassOrigin("a/HomeKt", "Home.kt") to WithheldReasons.BY_ONLY,
        ClassOrigin("a/HomeKt\$1", null) to WithheldReasons.BY_ONLY,
      ),
      alreadyLiveClassCount = 0,
    )
    assertEquals(1, ledger.withheld.size)
    assertEquals("Home.kt", ledger.withheld[0].sourceFile)
    assertEquals("both classes of the file must be counted on ONE line", 2, ledger.withheld[0].classCount)
    assertEquals(WithheldReasons.BY_ONLY, ledger.withheld[0].reason)
  }

  @Test fun `a refusal whose source cannot be named is still reported, never swallowed`() {
    val ledger = buildDeliveryLedger(
      delivered = emptyList(),
      withheld = listOf(ClassOrigin("a/Unparseable", null) to WithheldReasons.UNREADABLE),
      alreadyLiveClassCount = 0,
    )
    assertEquals(1, ledger.withheld.size)
    assertEquals(1, ledger.withheld[0].classCount)
    assertEquals(WithheldReasons.UNREADABLE, ledger.withheld[0].reason)
  }

  @Test fun `already-live classes are counted, never reported as refusals`() {
    // A warm push: 57 classes were thinned by the already-delivered filters because the app provably
    // holds those exact bytes (the session probe's proof). They are not in the ledger's expectation at all,
    // so however many there are, `withheld` stays empty and no refusal line can be printed. This is the
    // property that makes the assertion safe to run on every push.
    val ledger = buildDeliveryLedger(
      delivered = listOf(ClassOrigin("a/EditedKt", "Edited.kt")),
      withheld = emptyList(),
      alreadyLiveClassCount = 57,
    )
    assertTrue("a fully-thinned warm push must not produce a refusal", ledger.withheld.isEmpty())
    assertEquals(57, ledger.alreadyLiveClassCount)
    assertEquals(listOf("Edited.kt"), ledger.deliveredFiles)
  }

  // ── the marker strings ──────────────────────────────────────────────────────────────────────────

  @Test fun `delivering names the files and accounts for the thinned remainder`() {
    val line = HotReloadMarkers.delivering(
      buildDeliveryLedger(
        delivered = listOf(ClassOrigin("a/AKt", "A.kt"), ClassOrigin("a/BKt", "B.kt")),
        withheld = emptyList(),
        alreadyLiveClassCount = 57,
      ),
    )
    assertEquals(
      "hotReload: delivering — 2 class(es) from 2 source file(s): A.kt, B.kt " +
        "[57 class(es) already live in this app, not re-sent]",
      line,
    )
  }

  @Test fun `delivering caps a long file list so a first push after an install stays readable`() {
    val ledger = buildDeliveryLedger(
      delivered = (1..20).map { ClassOrigin("a/F${"%02d".format(it)}Kt", "F${"%02d".format(it)}.kt") },
      withheld = emptyList(),
      alreadyLiveClassCount = 0,
    )
    val line = HotReloadMarkers.delivering(ledger)
    assertTrue(line, line.contains("20 source file(s): F01.kt,"))
    assertTrue(line, line.endsWith("F12.kt (+8 more)"))
  }

  @Test fun `delivering says so plainly when no source file could be named`() {
    val line = HotReloadMarkers.delivering(
      buildDeliveryLedger(listOf(ClassOrigin("a/X", null)), emptyList(), 0),
    )
    assertEquals(
      "hotReload: delivering — 1 class(es) from no source file could be named " +
        "(none of the class(es) carry a SourceFile attribute)",
      line,
    )
  }

  @Test fun `withheld names every refused file with its count and mechanism`() {
    val line = HotReloadMarkers.withheld(
      listOf(
        WithheldSource("Home.kt", 4, WithheldReasons.BY_ONLY),
        WithheldSource("Card.kt", 1, WithheldReasons.UNREADABLE),
      ),
    )
    assertEquals(
      "hotReload: withheld — 2 source file(s) had class(es) this push did NOT send, so those edits " +
        "are NOT live on the device: Home.kt (4 class(es) — ${WithheldReasons.BY_ONLY}), " +
        "Card.kt (1 class(es) — ${WithheldReasons.UNREADABLE})",
      line,
    )
  }

  @Test fun `both new markers stay clear of every parsed marker head`() {
    // `:plugin`'s parser anchors on ASCII heads; a new line that started with one of them would be
    // parsed as that outcome. Mirrors `HotReloadMarkerContractTest`'s collision rule on this side.
    val heads = listOf(
      "hotReload: applied",
      "hotReload: nothing-applied",
      "hotReload: partial",
      "hotReload: no-classes",
      "hotReload: unrecognized server response:",
      "hotReload: markers=",
    )
    val lines = listOf(
      HotReloadMarkers.delivering(buildDeliveryLedger(listOf(ClassOrigin("a/A", "A.kt")), emptyList(), 0)),
      HotReloadMarkers.withheld(listOf(WithheldSource("A.kt", 1, WithheldReasons.BY_ONLY))),
    )
    for (line in lines) {
      for (head in heads) {
        assertTrue("$line must not start with the parsed head '$head'", !line.startsWith(head))
      }
    }
  }
}
