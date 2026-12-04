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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import platform.posix.Dl_info
import platform.posix.dladdr

/**
 * The path of the Mach-O image this file was compiled into, or null.
 *
 * `dladdr` on the address of [hotSwanImageAnchor], a function that lives in this image, names the
 * containing image directly whatever the packaging: Xcode 16 Debug builds relink the app's Kotlin
 * into `<App>.debug.dylib` (`ENABLE_DEBUG_DYLIB=YES`), and the same code can also sit in the main
 * executable, an embedded dynamic framework or a merged binary.
 *
 * The app's entry facade comes from the same KMP framework as this code, so callers look in this
 * image first instead of scanning the class names of every loaded image.
 *
 * `internal` so the runtime smoke test can assert it names a real, loaded, class-bearing image.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun hotSwanOwnImagePath(): String? = memScoped {
    val info = alloc<Dl_info>()
    if (dladdr(staticCFunction(::hotSwanImageAnchor), info.ptr) == 0) return@memScoped null
    info.dli_fname?.toKString()
}

/** Address-only anchor for [hotSwanOwnImagePath]; never called. */
private fun hotSwanImageAnchor() = Unit

