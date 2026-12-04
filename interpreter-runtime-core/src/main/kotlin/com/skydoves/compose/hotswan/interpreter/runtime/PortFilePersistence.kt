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
 * How [HotSwanV2Server] publishes its bound port so the IDE can find it.
 *
 * On Android the server scans a port range so several apps can coexist, so the IDE cannot assume a
 * fixed port: [AndroidPortFilePersistence] writes the bound port to `<filesDir>/hotswan_v2_port`,
 * which the `hotReload<Variant>` task reads with `adb run-as <pkg> cat files/hotswan_v2_port`. A
 * desktop app binds exactly [com.skydoves.compose.hotswan.protocol.Protocol.DEFAULT_DESKTOP_PORT],
 * so it needs no discovery file ([NoOpPortFilePersistence]). The interface keeps the server free of
 * `android.content.Context`.
 */
public interface PortFilePersistence {
  /** Persists [port] where the IDE can find it. Returns true if a discovery record was written. */
  public fun writePort(port: Int): Boolean

  /** Best-effort removal of any record written by [writePort]; called when the server stops. */
  public fun deletePort()
}

/** The desktop default: the server binds and serves without publishing anything. */
public object NoOpPortFilePersistence : PortFilePersistence {
  override fun writePort(port: Int): Boolean = false
  override fun deletePort() {}
}
