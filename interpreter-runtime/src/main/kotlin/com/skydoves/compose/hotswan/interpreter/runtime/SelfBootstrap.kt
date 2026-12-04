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
@file:JvmName("HotSwanSelfBootstrap")

package com.skydoves.compose.hotswan.interpreter.runtime

import android.app.Application

/**
 * Android self-bootstrap, called reflectively by the platform-neutral core (`Interpreter.bootstrapDispatcher`)
 * when an instrumented class dispatches before [HotSwanV2Initializer] has run (for example from an earlier
 * androidx.startup initializer). Installs the baseline for the live process Application; a no-op if there is
 * none yet or it is already installed.
 *
 * Kept in its own file so loading this class pulls in only `android.app.Application`, not the androidx
 * classes `HotSwanRootKt` references. The JVM name and signature are pinned by `HotSwanRootSelfBootstrapTest`.
 * Not a supported public API.
 */
@OptIn(HotSwanV2PoCApi::class)
public fun selfBootstrapFromProcess() {
  currentApplicationOrNull()?.installInterpreterBaseline()
}

/** Reflective `ActivityThread.currentApplication()`; already set inside androidx.startup initializers. */
private fun currentApplicationOrNull(): Application? = try {
  Class.forName("android.app.ActivityThread")
    .getMethod("currentApplication")
    .invoke(null) as? Application
} catch (_: Throwable) {
  null
}
