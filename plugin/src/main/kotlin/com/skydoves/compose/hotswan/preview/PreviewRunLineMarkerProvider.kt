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

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.util.IconLoader
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil

/**
 * Shows a ▶ gutter icon next to @Preview composable functions.
 * Click to run that Preview in isolation on the connected device.
 *
 * Uses text-based detection (no Kotlin PSI dependency) to avoid
 * K2 mode incompatibility issues.
 */
class PreviewRunLineMarkerProvider : LineMarkerProvider {

  override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
    // We only care about leaf elements that are the 'fun' keyword
    if (element.text != "fun") return null
    if (element.parent == null) return null

    // Check that the file is a .kt file
    val file = element.containingFile ?: return null
    if (!file.name.endsWith(".kt")) return null

    // Walk backward from 'fun' to see if there's a @Preview annotation
    var prev: PsiElement? = element.prevSibling
    var foundPreview = false
    var depth = 0
    while (prev != null && depth < 20) {
      when (prev) {
        is PsiWhiteSpace, is PsiComment -> { /* skip */ }
        else -> {
          val text = prev.text
          if (text.contains("@Preview")) {
            foundPreview = true
            break
          }
          // Stop if we hit something that's not an annotation
          if (!text.startsWith("@") && !text.startsWith("private") &&
            !text.startsWith("internal") && !text.startsWith("public")
          ) {
            break
          }
        }
      }
      prev = prev.prevSibling
      depth++
    }

    if (!foundPreview) return null

    // Extract function name: the next non-whitespace sibling after 'fun' should be the name
    var next: PsiElement? = element.nextSibling
    while (next is PsiWhiteSpace) next = next.nextSibling
    val functionName = next?.text?.takeWhile { it.isLetterOrDigit() || it == '_' }
    if (functionName.isNullOrEmpty()) return null

    // Build FQ name from package + file class + function name
    val packageName = extractPackageName(file.text)
    val fileClassName = file.name.removeSuffix(".kt") + "Kt"
    val fqName = if (packageName.isNotEmpty()) "$packageName.$fileClassName.$functionName" else "$fileClassName.$functionName"

    val icon = IconLoader.getIcon("/icons/hotswan.svg", PreviewRunLineMarkerProvider::class.java)

    return LineMarkerInfo(
      element,
      element.textRange,
      icon,
      { "Run '$functionName' with HotSwan" },
      { _, elt ->
        PreviewLauncher.launch(elt.project, fqName, functionName)
      },
      GutterIconRenderer.Alignment.RIGHT,
      { "Run '$functionName' with HotSwan" },
    )
  }

  private fun extractPackageName(fileText: String): String {
    val match = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE).find(fileText)
    return match?.groupValues?.get(1) ?: ""
  }
}
