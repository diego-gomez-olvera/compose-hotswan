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
# AWT/Swing missing-class suppression, shipped from the core jar.
#
# `SwingMainThreadExecutor` (the desktop `MainThreadExecutor`, which posts to the AWT event thread)
# lives in this jar and is statically reachable from the Android path: `Interpreter.dispatch` can
# call `tryDesktopSelfBootstrap()`, whose default classloader helper names
# `SwingMainThreadExecutor::class.java`. The AWT/Swing code never runs on a device (the call is gated
# on `ArtBridgePlatform.sdkInt == 0`), but D8/R8 still resolves those references while dexing a
# consumer app and reports "Missing class java.awt.EventQueue": a warning without minification, a
# build failure with it.
#
# The same rules ship from the :interpreter-runtime AAR (`consumer-rules.pro`), which covers the
# usual Android consumer. They are repeated here because a graph can reach this jar without the AAR
# (a KMP or composite setup, an `androidTarget` depending on the core directly), and rules must
# travel with the artifact that creates the need. AGP/R8 applies `META-INF/proguard/*.pro` from every
# jar on the runtime classpath; the file's basename is module-unique so it cannot collide with
# another HotSwan module's. `-dontwarn` keeps no code, so a consumer that gets both copies is
# unaffected. Keep the two lists identical: `ReleasePackagingContractTest` fails if they diverge.
#
# Scope: exactly the four types `SwingMainThreadExecutor` references. Do not widen this to
# `java.awt.**` or `javax.swing.**`, which would also hide an unintended new desktop-only reference
# on the Android path; extend the list by hand, in both files.
#
# No `-keep` here: the only class this runtime reaches by name, `HotSwanSelfBootstrap`, lives in the
# AAR, whose `consumer-rules.pro` keeps it.
#
# These rules can go once the Android path no longer statically reaches `SwingMainThreadExecutor`,
# for example when `DesktopBootstrap.kt` moves into a desktop-only artifact.
-dontwarn java.awt.EventQueue
-dontwarn java.awt.event.ActionEvent
-dontwarn java.awt.event.ActionListener
-dontwarn javax.swing.Timer
