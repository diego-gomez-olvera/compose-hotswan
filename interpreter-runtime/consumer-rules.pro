# Designed and developed by 2026 skydoves (Jaewoong Eum)
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# The interpreter dispatches by class and method name, so the names it looks up must survive R8 and
# ProGuard in consumer apps. Keep rules for user classes are generated per app by
# `KeepRuleEmitterTask`; this file covers the runtime's own entries.

# AWT/Swing missing-class suppression.
#
# This AAR pulls in `:interpreter-runtime-core` with `api(...)`, so the core's bytecode lands in
# every Android consumer's dex. The core contains `SwingMainThreadExecutor` (the desktop
# `MainThreadExecutor`, which posts to the AWT event thread), and it is statically reachable on
# Android: `Interpreter.dispatch` can call `tryDesktopSelfBootstrap()`, whose default classloader
# helper references `SwingMainThreadExecutor::class.java`. The AWT/Swing code never runs on a device
# (the call is gated on `ArtBridgePlatform.sdkInt == 0`), but D8/R8 still resolves the references and
# reports "Missing class java.awt.EventQueue": a warning without minification, a build failure with
# it. The AAR ships these rules so consumers never have to add them.
#
# Scope: exactly the four types `SwingMainThreadExecutor` references. Do not widen this to
# `java.awt.**` or `javax.swing.**`, which would also hide an unintended new desktop-only reference
# on the Android path. The same list ships from the core jar
# (`META-INF/proguard/hotswan-interpreter-runtime-core.pro`); `ReleasePackagingContractTest` keeps
# the two identical.
#
# These rules can go once the Android path no longer statically reaches `SwingMainThreadExecutor`,
# for example when `DesktopBootstrap.kt` moves into a desktop-only artifact.
-dontwarn java.awt.EventQueue
-dontwarn java.awt.event.ActionEvent
-dontwarn java.awt.event.ActionListener
-dontwarn javax.swing.Timer

# Keep the one entry point reached by string reflection.
#
# `Interpreter.kt` in `:interpreter-runtime-core` calls
#
#   Class.forName("com.skydoves.compose.hotswan.interpreter.runtime.HotSwanSelfBootstrap")
#     .getMethod("selfBootstrapFromProcess")
#
# `HotSwanSelfBootstrap` is the `@file:JvmName` facade of this module's `SelfBootstrap.kt`. R8 sees
# no reference to it and may rename or remove it, and the `runCatching` around the call turns the
# resulting `ClassNotFoundException` or `NoSuchMethodException` into a silent no-op: hot reload stops
# self-bootstrapping with nothing in the log. Both the class name and the method name must survive,
# hence `{ *; }`. This applies whenever HotSwan is in a minified variant, for example with
# `-Photswan.debugOnly=false` or a debug build with `isMinifyEnabled = true`.
-keep class com.skydoves.compose.hotswan.interpreter.runtime.HotSwanSelfBootstrap { *; }
