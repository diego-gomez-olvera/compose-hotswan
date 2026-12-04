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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm.ClassFileAsmUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * Cross-build original-shape detector tests.
 *
 * Proves: a super/interface change of a class present in both builds is
 * classified restart-required, while a body/structural/clinit edit (same
 * original super + interfaces; only field/method counts change) is not, and
 * a first-build / brand-new class is never restart.
 */
class ShapeFingerprintTest {

  private fun S(sup: String, vararg ifaces: String) =
    ShapeFingerprint.Shape(sup, ifaces.toList())

  // ---- ASM-synthesised class bytes: exercise the real original-shape readers ----

  private fun classBytes(
    name: String,
    superName: String,
    interfaces: Array<String>,
    extraField: Boolean = false,
    extraMethod: Boolean = false,
  ): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, superName, interfaces)
    if (extraField) cw.visitField(Opcodes.ACC_PRIVATE, "added", "I", null, null).visitEnd()
    if (extraMethod) {
      val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "added", "()V", null, null)
      mv.visitCode()
      mv.visitInsn(Opcodes.RETURN)
      mv.visitMaxs(0, 1)
      mv.visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test fun `readSuperName and readInterfaces reflect the ORIGINAL declared shape`() {
    val b = classBytes("com/x/Foo", "com/x/Base", arrayOf("com/x/Marker", "com/x/Other"))
    assertEquals("com/x/Base", ClassFileAsmUtils.readSuperName(b))
    assertEquals(listOf("com/x/Marker", "com/x/Other"), ClassFileAsmUtils.readInterfaces(b))
    val noIface = classBytes("com/x/Bar", "java/lang/Object", emptyArray())
    assertEquals("java/lang/Object", ClassFileAsmUtils.readSuperName(noIface))
    assertEquals(emptyList<String>(), ClassFileAsmUtils.readInterfaces(noIface))
  }

  // ---- serialize/parse round-trip & tolerance ----

  @Test fun `serialize then parse round-trips deterministically`() {
    val shapes = mapOf(
      "com/x/B" to S("com/x/Base", "com/x/I2", "com/x/I1"),
      "com/x/A" to S("java/lang/Object"),
    )
    val text = ShapeFingerprint.serialize(shapes)
    // deterministic: A before B, interfaces sorted
    assertTrue(text.indexOf("com/x/A") < text.indexOf("com/x/B"))
    val back = ShapeFingerprint.parse(text)
    assertEquals("com/x/Base", back["com/x/B"]!!.superName)
    assertEquals(listOf("com/x/I1", "com/x/I2"), back["com/x/B"]!!.sortedInterfaces)
    assertEquals(emptyList<String>(), back["com/x/A"]!!.interfaces)
  }

  @Test fun `parse tolerates null blank and garbage (never wedges a false restart)`() {
    assertEquals(emptyMap<String, ShapeFingerprint.Shape>(), ShapeFingerprint.parse(null))
    assertEquals(emptyMap<String, ShapeFingerprint.Shape>(), ShapeFingerprint.parse("   "))
    assertEquals(emptyMap<String, ShapeFingerprint.Shape>(), ShapeFingerprint.parse("# only a header\n??\n"))
  }

  // ---- the core detector contract ----

  @Test fun `superclass change of an EXISTING class is restart-required`() {
    val prior = mapOf("com/x/Screen" to S("java/lang/Object"))
    val now = mapOf("com/x/Screen" to S("com/x/NewBase"))
    val findings = ShapeFingerprint.diff(prior, now)
    assertEquals(1, findings.size)
    assertEquals("com/x/Screen", findings[0].className)
    assertTrue(findings[0].reason.contains("superclass"))
  }

  @Test fun `interface removed from an EXISTING class is restart-required`() {
    val prior = mapOf("com/x/Screen" to S("java/lang/Object", "com/x/Marker"))
    val now = mapOf("com/x/Screen" to S("java/lang/Object"))
    val findings = ShapeFingerprint.diff(prior, now)
    assertEquals(1, findings.size)
    assertTrue(findings[0].reason.contains("removed"))
  }

  @Test fun `interface added to an EXISTING class is restart-required (conservative)`() {
    val prior = mapOf("com/x/Screen" to S("java/lang/Object"))
    val now = mapOf("com/x/Screen" to S("java/lang/Object", "com/x/Marker"))
    val findings = ShapeFingerprint.diff(prior, now)
    assertEquals(1, findings.size)
    assertTrue(findings[0].reason.contains("added"))
  }

  @Test fun `body, structural-composable add-remove, clinit edit are NOT restart (same super and ifaces)`() {
    // The original super + interface list is unchanged by a body / structural-
    // @Composable add-remove / <clinit> / cache / literal edit; only field /
    // method bodies/counts change, which the detector deliberately ignores.
    val before = classBytes("com/x/DetailsHeaderKt", "java/lang/Object", arrayOf("com/x/I"))
    val afterBodyEdit = classBytes(
      "com/x/DetailsHeaderKt",
      "java/lang/Object",
      arrayOf("com/x/I"),
      extraField = true,
      extraMethod = true,
    )
    val prior = mapOf(
      "com/x/DetailsHeaderKt" to ShapeFingerprint.Shape(
        ClassFileAsmUtils.readSuperName(before)!!,
        ClassFileAsmUtils.readInterfaces(before),
      ),
    )
    val now = mapOf(
      "com/x/DetailsHeaderKt" to ShapeFingerprint.Shape(
        ClassFileAsmUtils.readSuperName(afterBodyEdit)!!,
        ClassFileAsmUtils.readInterfaces(afterBodyEdit),
      ),
    )
    assertEquals(emptyList<ShapeFingerprint.RestartFinding>(), ShapeFingerprint.diff(prior, now))
  }

  @Test fun `first build (empty prior) is never restart`() {
    val now = mapOf("com/x/Screen" to S("com/x/NewBase", "com/x/Marker"))
    assertEquals(emptyList<ShapeFingerprint.RestartFinding>(), ShapeFingerprint.diff(emptyMap(), now))
  }

  @Test fun `brand-new class (only in current) is never restart`() {
    val prior = mapOf("com/x/Old" to S("java/lang/Object"))
    val now = mapOf(
      "com/x/Old" to S("java/lang/Object"),
      "com/x/BrandNew" to S("com/x/SomeBase", "com/x/Marker"),
    )
    assertEquals(emptyList<ShapeFingerprint.RestartFinding>(), ShapeFingerprint.diff(prior, now))
  }

  @Test fun `deleted class (only in prior) is never restart`() {
    val prior = mapOf(
      "com/x/Kept" to S("java/lang/Object"),
      "com/x/Gone" to S("com/x/Base"),
    )
    val now = mapOf("com/x/Kept" to S("java/lang/Object"))
    assertEquals(emptyList<ShapeFingerprint.RestartFinding>(), ShapeFingerprint.diff(prior, now))
  }

  @Test fun `interface reorder only is NOT a change`() {
    val prior = mapOf("com/x/S" to S("java/lang/Object", "com/x/A", "com/x/B"))
    val now = mapOf("com/x/S" to S("java/lang/Object", "com/x/B", "com/x/A"))
    assertEquals(emptyList<ShapeFingerprint.RestartFinding>(), ShapeFingerprint.diff(prior, now))
  }

  // ---- marker render/parse round-trip (the RESTART_REQUIRED reason channel) ----

  @Test fun `marker round-trips into a joined reason string`() {
    val findings = listOf(
      ShapeFingerprint.RestartFinding("com/x/A", "superclass of A changed Object -> Base"),
      ShapeFingerprint.RestartFinding("com/x/B", "interface(s) removed from B: com.x.Marker"),
    )
    val marker = ShapeFingerprint.renderMarker(findings)
    val reason = ShapeFingerprint.parseMarkerReason(marker)!!
    assertTrue(reason.contains("superclass of A changed"))
    assertTrue(reason.contains("interface(s) removed from B"))
    assertTrue(reason.contains("; "))
  }

  @Test fun `marker parse of empty or header-only is null`() {
    assertNull(ShapeFingerprint.parseMarkerReason(null))
    assertNull(ShapeFingerprint.parseMarkerReason(""))
    assertNull(ShapeFingerprint.parseMarkerReason("# HotSwan v2 #67 restart-required marker\n"))
  }

  // ---- object members turning static or instance (`@JvmStatic`, #48) ----

  private fun objectBytes(statics: Map<String, Boolean>): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "demo/Flags", null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "INSTANCE", "Ldemo/Flags;", null, null).visitEnd()
    for ((name, static) in statics) {
      val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or (if (static) Opcodes.ACC_STATIC else 0), name, "()Z", null, null)
      mv.visitCode()
      mv.visitInsn(Opcodes.ICONST_1)
      mv.visitInsn(Opcodes.IRETURN)
      mv.visitMaxs(1, 1)
      mv.visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun objectShape(statics: Map<String, Boolean>) =
    ShapeFingerprint.Shape("java/lang/Object", emptyList(), ClassFileAsmUtils.readObjectMethodStatics(objectBytes(statics)))

  @Test fun `an object method turning static or instance is a restart, a new or removed one is not`() {
    val prior = mapOf("demo/Flags" to objectShape(mapOf("enabled" to false, "gone" to true)))
    val flipped = ShapeFingerprint.diff(prior, mapOf("demo/Flags" to objectShape(mapOf("enabled" to true, "added" to true))))
    assertEquals(listOf("demo/Flags"), flipped.map { it.className })
    assertTrue(flipped.single().reason, "enabled()Z" in flipped.single().reason)
    val kept = ShapeFingerprint.diff(prior, mapOf("demo/Flags" to objectShape(mapOf("enabled" to false, "added" to true))))
    assertEquals(emptyList<ShapeFingerprint.RestartFinding>(), kept)
  }

  @Test fun `the object method column round-trips, and a file without it parses as before`() {
    val shapes = mapOf("demo/Flags" to objectShape(mapOf("enabled" to true, "factor" to false)))
    assertEquals(shapes, ShapeFingerprint.parse(ShapeFingerprint.serialize(shapes)))
    assertEquals(mapOf("enabled()Z" to true, "factor()Z" to false), shapes.getValue("demo/Flags").objectMethods)
    val old = "# HotSwan v2 #67 original-shape fingerprint v1\ndemo/Flags\tjava/lang/Object\t\n"
    assertEquals(mapOf("demo/Flags" to S("java/lang/Object")), ShapeFingerprint.parse(old))
  }

  @Test fun `a class that is not an object records no methods`() {
    assertEquals(emptyMap<String, Boolean>(), ClassFileAsmUtils.readObjectMethodStatics(classBytes("demo/Plain", "java/lang/Object", emptyArray(), extraMethod = true)))
  }
}
