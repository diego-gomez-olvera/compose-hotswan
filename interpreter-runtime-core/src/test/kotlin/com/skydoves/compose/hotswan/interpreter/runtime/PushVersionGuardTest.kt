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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import com.skydoves.compose.hotswan.protocol.Version
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64

/**
 * A push compiled by another HotSwan than the one that built this app is refused at the socket, before a class is
 * applied. Pushers from 2.2.0 on refuse first, off the heartbeat's version; this is what refuses the older ones, which
 * state their version in `compilerPluginVersion` but never ask the app (a plugin downgraded while a newer build is
 * installed).
 */
class PushVersionGuardTest {

  private object DroppingMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = Unit
    override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
  }

  @Before fun resetGlobalLatches() {
    ReloadCrashBackstop.resetForTest()
  }

  /** A facade the table registers, so "applied" is visible as a lookup. */
  private fun facadeBytes(name: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, 7).visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** One reload frame stating [version], over a real socket into a listening server; its decoded reply. */
  private fun push(table: ClassTable, version: String): Messages.InterpreterReloadResponse {
    val server = HotSwanV2Server(
      InterpreterDispatcher(table, StubArtBridge()),
      javaClass.classLoader!!,
      basePort = ServerSocket(0).use { it.localPort },
      mainThread = DroppingMainThread,
    )
    server.start()
    try {
      assertTrue("server must actually be listening", server.isBound)
      return Socket(InetAddress.getLoopbackAddress(), server.boundPort).use { socket ->
        socket.soTimeout = 10_000
        socket.getOutputStream().apply {
          write(
            Protocol.encodeInterpreterReloadRequest(
              Messages.InterpreterReloadRequest(
                buildId = "hotswan-gradle-test",
                compilerPluginVersion = version,
                interpClasses = mapOf(NAME to Base64.getEncoder().encodeToString(facadeBytes(NAME))),
              ),
            ),
          )
          flush()
        }
        val input = DataInputStream(socket.getInputStream())
        assertEquals(Protocol.FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE, input.readByte())
        val payload = ByteArray(input.readInt()).also { input.readFully(it) }
        Protocol.decodeInterpreterReloadResponseFromPayload(payload)
      }
    } finally {
      server.stop()
    }
  }

  @Test fun `a push from another HotSwan is refused before any class is applied`() {
    val table = ClassTable()
    val reply = push(table, "2.1.0-other")
    val failed = reply as? Messages.InterpreterReloadResponse.Failed ?: throw AssertionError("expected Failed, got $reply")
    assertTrue(failed.message, failed.message.contains("HotSwan 2.1.0-other compiled this push"))
    assertTrue(failed.message, failed.message.contains("built with HotSwan ${Version.LIBRARY_VERSION}"))
    assertTrue(failed.message, failed.message.contains("nothing was changed"))
    assertNull("nothing may be applied", table.findInterpretedClass(NAME))
  }

  @Test fun `a push from this HotSwan, or from a tool that states no version, is applied`() {
    for (version in listOf(Version.LIBRARY_VERSION, "")) {
      val table = ClassTable()
      val reply = push(table, version)
      assertTrue("'$version': $reply", reply is Messages.InterpreterReloadResponse.Ok)
      assertNotNull("'$version' must be applied", table.findInterpretedClass(NAME))
    }
  }

  @Test fun `switched off, a push from another HotSwan is applied`() {
    val key = "hotswan.versionGuard"
    val saved = System.getProperty(key)
    try {
      System.setProperty(key, "false")
      val table = ClassTable()
      val reply = push(table, "2.1.0-other")
      assertTrue("$reply", reply is Messages.InterpreterReloadResponse.Ok)
      assertNotNull(table.findInterpretedClass(NAME))
    } finally {
      if (saved == null) System.clearProperty(key) else System.setProperty(key, saved)
    }
  }

  private companion object {
    const val NAME = "com/app/ColorKt"
  }
}
