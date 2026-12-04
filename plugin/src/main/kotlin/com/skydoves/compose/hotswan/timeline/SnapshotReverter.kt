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
package com.skydoves.compose.hotswan.timeline

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem

object SnapshotReverter {

  fun revertToSnapshot(entry: SnapshotEntry, project: Project): Boolean {
    if (!canRevert(entry)) return false

    val fileDocManager = FileDocumentManager.getInstance()
    val lfs = LocalFileSystem.getInstance()

    // Collect documents to update
    val updates = mutableListOf<Pair<Document, String>>()
    for ((filePath, content) in entry.fileContents) {
      val vFile = lfs.refreshAndFindFileByPath(filePath) ?: continue
      val doc = fileDocManager.getDocument(vFile) ?: continue
      if (doc.text == content) continue // already matches: skip
      updates.add(doc to content)
    }

    if (updates.isEmpty()) return true // all files already match

    WriteCommandAction.runWriteCommandAction(project, "Revert to Snapshot #${entry.id}", null, {
      for ((doc, content) in updates) {
        doc.setText(content)
      }
    })

    // Save all documents → triggers VFS events → FileChangeWatcher → auto hot reload
    fileDocManager.saveAllDocuments()
    return true
  }

  fun canRevert(entry: SnapshotEntry): Boolean = entry.fileContents.isNotEmpty()

  fun hasUnsavedConflicts(entry: SnapshotEntry): Boolean {
    if (!canRevert(entry)) return false
    val fileDocManager = FileDocumentManager.getInstance()
    val lfs = LocalFileSystem.getInstance()
    for ((filePath, content) in entry.fileContents) {
      val vFile = lfs.refreshAndFindFileByPath(filePath) ?: continue
      val doc = fileDocManager.getDocument(vFile) ?: continue
      if (doc.text != content) return true
    }
    return false
  }
}
