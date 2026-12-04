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
@file:Suppress("ktlint:standard:filename")

package org.jetbrains.compose.resources

import androidx.compose.runtime.Composable

class StringResource(val key: String)

class DrawableResource(val key: String)

// The `Painter` return type of `painterResource`, a minimal stand-in. (The producer does not gate on the
// return type; only the registrar's resolution pins the real `androidx.compose.ui.graphics.painter.Painter`
// FQN, exercised by the registrar's own stubs, so a local stand-in here keeps the producer test isolated.)
class Painter(val key: String)

@Composable
fun stringResource(resource: StringResource): String = resource.key

@Composable
fun stringResource(resource: StringResource, vararg formatArgs: Any): String = resource.key

@Composable
fun painterResource(resource: DrawableResource): Painter = Painter(resource.key)
