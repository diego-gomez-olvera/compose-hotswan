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
package com.skydoves.compose.hotswan.preview

/**
 * Configures per-preview screenshot capture behavior for [captureAllPreviews].
 *
 * Place this annotation alongside [@Preview][androidx.compose.ui.tooling.preview.Preview]
 * to override the default render delay for previews that need extra time
 * (e.g., composables that load network images).
 *
 * ```kotlin
 * @Preview
 * @PreviewScreenshot(renderDelay = 5000)
 * @Composable
 * fun NetworkImagePreview() {
 *     AsyncImage(url = "https://example.com/image.png")
 * }
 * ```
 *
 * Tag previews to capture only specific groups:
 *
 * ```kotlin
 * @Preview
 * @PreviewScreenshot(tags = ["smoke", "detail"])
 * @Composable
 * fun DetailHeaderPreview() { ... }
 * ```
 *
 * Then `./gradlew captureAllPreviews -Photswan.preview.tags=smoke` captures only previews tagged
 * `smoke`. With no `-P` filter, all previews are captured (the default).
 *
 * It can also be placed on a custom multipreview annotation (an annotation class itself
 * meta-annotated with `@Preview`). Every function that uses that annotation then inherits its
 * tags, so a reusable annotation can bake in a capture group:
 *
 * ```kotlin
 * @Preview
 * @PreviewScreenshot(tags = ["smoke"])
 * annotation class SmokePreview
 *
 * @SmokePreview               // inherits tags = ["smoke"]
 * @Composable
 * fun HomeSmokePreview() { ... }
 * ```
 *
 * A function may combine inherited and direct tags; the captured set is their union.
 *
 * @param renderDelay Milliseconds to wait after launching the preview before
 *   capturing the screenshot. Overrides the global [renderDelayMs] setting.
 *   Default is 0, which means "use the global setting".
 * @param tags Group labels for selective capture. `captureAllPreviews` with
 *   `-Photswan.preview.tags=<a,b>` captures only previews whose tags include any of the requested
 *   labels. Empty (default) means the preview is captured only in an unfiltered (capture-all) run.
 *   When set on a multipreview annotation class, the labels are inherited by every function that
 *   uses that annotation.
 */
// BINARY retention (not SOURCE) so the build-time `captureAllPreviews` scanner can read tags from
// the compiled `.class` via ASM, uniformly for direct @Preview and custom multipreview functions.
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
public annotation class PreviewScreenshot(
  val renderDelay: Long = 0,
  val tags: Array<String> = [],
)
