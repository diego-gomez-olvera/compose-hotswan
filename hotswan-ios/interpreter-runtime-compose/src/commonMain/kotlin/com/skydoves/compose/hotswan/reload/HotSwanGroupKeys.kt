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

/**
 * A compiler contract, never read at runtime. The op-stream producer puts this on a composable it converted to name
 * the elements whose groups it keyed: five ints each, `[kind, startOffset, endOffset, index, key]`. After Compose
 * lowers the module, the HotSwan compiler plugin rewrites the group key Compose gave each element to `key` and
 * removes this annotation, so the compiled and the interpreted body open their groups under one key and the first
 * switch between them keeps the state under those groups. Kind 5 names an inline callee's content, around which
 * Compose opens no group: the plugin inserts one under `key`, which the interpreted content opens too. Kind 6 is such
 * a content whose layout the producer cannot promise: the plugin inserts the group under a key derived from `key`,
 * one the interpreted content never opens.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class HotSwanGroupKeys(val anchors: IntArray)
