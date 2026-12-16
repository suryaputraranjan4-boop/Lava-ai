package com.example.files

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class FileOpResult(
    val success: Boolean,
    val message: String,
)

/**
 * Play-policy-compliant full File Management Engine using Android Storage Access Framework (SAF)
 * persisted directory grants + MediaStore query support.
 *
 * Supports search, list, open, read/analyze (PDF, DOCX, TXT, JSON, XML, HTML, ZIP, etc.),
 * create (including real DOCX & PDF generation), edit/save, rename, copy, move, delete,
 * folder creation, and file-type inspection without requesting prohibited broad storage permissions.
 */
class LavaFileManager(
    private val context: Context,
) {

    fun getPersistedTreeUris(): List<Uri> {
        return runCatching {
            context.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri }
                .distinct()
        }.getOrDefault(emptyList())
    }

    fun hasGrantedFolderAccess(): Boolean = getPersistedTreeUris().isNotEmpty()

    fun getGrantedFolderNames(): List<String> {
        return getPersistedTreeUris().mapNotNull { uri ->
            DocumentFile.fromTreeUri(context, uri)?.name ?: uri.lastPathSegment
        }
    }

    suspend fun execute(
        action: String,
        pathOrQuery: String = "",
        targetPath: String = "",
        content: String = "",
        mimeType: String = "",
    ): FileOpResult = withContext(Dispatchers.IO) {
        val op = action.trim().lowercase(Locale.US)
        when (op) {
            "list", "list_folder", "ls" -> listFolder(pathOrQuery)
            "search", "find" -> searchFiles(pathOrQuery)
            "open" -> openFile(pathOrQuery)
            "read", "analyze", "read_file" -> readAndAnalyzeFile(pathOrQuery)
            "inspect", "info", "type" -> inspectFile(pathOrQuery)
            "create", "create_file" -> createOrWriteFile(pathOrQuery, content, mimeType, overwrite = false)
            "edit", "save", "write", "overwrite" -> createOrWriteFile(pathOrQuery, content, mimeType, overwrite = true)
            "rename" -> renameEntry(pathOrQuery, targetPath)
            "copy" -> copyFile(pathOrQuery, targetPath)
            "move" -> moveFile(pathOrQuery, targetPath)
            "delete", "remove" -> deleteEntry(pathOrQuery)
            "create_folder", "mkdir", "new_folder" -> createFolder(pathOrQuery)
            "zip", "compress", "archive" -> compressFolderToZip(pathOrQuery, targetPath)
            "verify", "verify_file" -> verifyFileIntegrity(pathOrQuery)
            "status", "roots" -> listGrantedRoots()
            else -> FileOpResult(
                false,
                "Unsupported file action '$action'. Supported: list, search, open, read, inspect, create, edit, rename, copy, move, delete, create_folder, zip, verify, roots.",
            )
        }
    }

    private fun listGrantedRoots(): FileOpResult {
        val roots = getPersistedTreeUris()
        if (roots.isEmpty()) {
            return FileOpResult(
                false,
                "No device folders have been granted yet. Open Permissions and tap 'Grant Folder Access' to select Downloads, Documents, or storage folders.",
            )
        }
        val names = roots.mapIndexed { idx, uri ->
            val doc = DocumentFile.fromTreeUri(context, uri)
            "${idx + 1}. ${doc?.name ?: uri.lastPathSegment} (writable=${doc?.canWrite() == true})"
        }
        return FileOpResult(true, "Granted SAF folders:\n${names.joinToString("\n")}")
    }

    private fun listFolder(relativePath: String): FileOpResult {
        val roots = getGrantedRootsOrFail() ?: return noAccessResult()
        val sanitized = sanitizeRelativePath(relativePath)
            ?: return FileOpResult(false, "Invalid folder path '$relativePath'.")

        val targetDir = if (sanitized.isEmpty()) {
            roots.first()
        } else {
            findEntryAcrossRoots(roots, sanitized)?.takeIf { it.isDirectory }
                ?: return FileOpResult(false, "Folder '$sanitized' was not found in granted folders.")
        }

        val children = targetDir.listFiles()
            .sortedWith(compareByDescending<DocumentFile> { it.isDirectory }.thenBy { it.name?.lowercase(Locale.US).orEmpty() })
        if (children.isEmpty()) {
            return FileOpResult(true, "Folder '${targetDir.name ?: "/"}' is empty.")
        }
        val lines = children.take(40).map { f ->
            val kind = if (f.isDirectory) "[DIR]" else "[FILE ${formatBytes(f.length())}]"
            "$kind ${f.name.orEmpty()}"
        }
        val extra = if (children.size > 40) "\n...and ${children.size - 40} more items." else ""
        return FileOpResult(true, "Contents of '${targetDir.name ?: "/"}':\n${lines.joinToString("\n")}$extra")
    }

    private fun searchFiles(query: String): FileOpResult {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return FileOpResult(false, "Provide a filename or keyword to search.")

        val found = mutableListOf<String>()
        val roots = getPersistedTreeUris().mapNotNull { DocumentFile.fromTreeUri(context, it) }
        for (root in roots) {
            val rootName = root.name ?: "Folder"
            searchRecursively(root, rootName, q, found, maxResults = 25, maxDepth = 6)
        }

        // Also query MediaStore Downloads/Files metadata for read-only discovery if SAF returned few hits.
        if (found.size < 25) {
            searchMediaStoreDownloads(q, found, maxTotal = 25)
        }

        if (found.isEmpty()) {
            val note = if (roots.isEmpty()) {
                " No SAF folder is granted yet — grant a folder in Permissions to search all files."
            } else {
                ""
            }
            return FileOpResult(true, "No files matched '$query'.$note")
        }
        return FileOpResult(true, "Files matching '$query':\n${found.joinToString("\n")}")
    }

    private fun openFile(pathOrName: String): FileOpResult {
        val doc = resolveExistingFile(pathOrName)
            ?: return FileOpResult(false, "Could not find file '$pathOrName' in granted folders.")
        val mime = doc.type ?: guessMimeType(doc.name.orEmpty())
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(doc.uri, mime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(intent)
            FileOpResult(true, "Opened '${doc.name}' ($mime).")
        }.getOrElse { err ->
            FileOpResult(false, "Unable to open '${doc.name}': ${err.message}")
        }
    }

    private fun readAndAnalyzeFile(pathOrName: String): FileOpResult {
        val doc = resolveExistingFile(pathOrName)
            ?: return FileOpResult(false, "File '$pathOrName' was not found in granted folders.")
        if (doc.isDirectory) {
            return listFolder(pathOrName)
        }
        val fileName = doc.name.orEmpty()
        val sizeBytes = doc.length()
        if (sizeBytes > MAX_READ_BYTES) {
            return FileOpResult(
                false,
                "File '$fileName' is ${formatBytes(sizeBytes)}, exceeding the ${formatBytes(MAX_READ_BYTES)} analysis limit.",
            )
        }
        val bytes = readAllBytes(doc.uri)
            ?: return FileOpResult(false, "Unable to read bytes from '$fileName'.")
        val detectedType = detectFileType(fileName, doc.type, bytes)

        return when (detectedType) {
            "DOCX" -> {
                val extracted = extractDocxText(bytes)
                if (extracted.isBlank()) {
                    FileOpResult(true, "DOCX '$fileName' (${formatBytes(bytes.size.toLong())}) contains no extractable paragraph text.")
                } else {
                    FileOpResult(true, "DOCX '$fileName' (${formatBytes(bytes.size.toLong())}):\n${extracted.take(3500)}")
                }
            }

            "ZIP" -> {
                val summary = summarizeZipEntries(bytes)
                FileOpResult(true, "ZIP archive '$fileName' (${formatBytes(bytes.size.toLong())}):\n$summary")
            }

            "PDF" -> {
                val pageCount = countPdfPages(doc.uri)
                val extracted = extractPdfText(bytes)
                val pageHeader = if (pageCount > 0) "$pageCount page(s), " else ""
                if (extracted.isBlank()) {
                    FileOpResult(
                        true,
                        "PDF '$fileName' ($pageHeader${formatBytes(bytes.size.toLong())}): no embedded plain-text streams detected (it may be scanned images or compressed font encoding). You can open it on screen and use visual analysis.",
                    )
                } else {
                    FileOpResult(
                        true,
                        "PDF '$fileName' ($pageHeader${formatBytes(bytes.size.toLong())}):\n${extracted.take(3500)}",
                    )
                }
            }

            "TEXT", "JSON", "XML", "HTML", "CSV", "MARKDOWN" -> {
                val text = String(bytes, Charsets.UTF_8)
                FileOpResult(
                    true,
                    "$detectedType file '$fileName' (${formatBytes(bytes.size.toLong())}):\n${text.take(3500)}",
                )
            }

            else -> FileOpResult(
                true,
                "Inspected '$fileName': type=$detectedType, mime=${doc.type ?: "unknown"}, size=${formatBytes(bytes.size.toLong())}. Binary format cannot be displayed as plain text.",
            )
        }
    }

    private fun inspectFile(pathOrName: String): FileOpResult {
        val doc = resolveExistingEntry(pathOrName)
            ?: return FileOpResult(false, "Entry '$pathOrName' was not found in granted folders.")
        if (doc.isDirectory) {
            val count = doc.listFiles().size
            return FileOpResult(true, "Folder '${doc.name}': $count immediate item(s), writable=${doc.canWrite()}.")
        }
        val header = readHeaderBytes(doc.uri, 64)
        val detected = detectFileType(doc.name.orEmpty(), doc.type, header)
        return FileOpResult(
            true,
            "File '${doc.name}': detectedType=$detected, mime=${doc.type ?: guessMimeType(doc.name.orEmpty())}, size=${formatBytes(doc.length())}, writable=${doc.canWrite()}.",
        )
    }

    private fun createOrWriteFile(
        pathOrName: String,
        content: String,
        explicitMime: String,
        overwrite: Boolean,
    ): FileOpResult {
        val roots = getGrantedRootsOrFail() ?: return noAccessResult()
        val sanitized = sanitizeRelativePath(pathOrName)
            ?: return FileOpResult(false, "Invalid file path '$pathOrName'.")
        if (sanitized.isEmpty()) return FileOpResult(false, "Specify a file name to create or edit.")

        val segments = sanitized.split('/').filter { it.isNotBlank() }
        val fileName = segments.last()
        val parentSegments = segments.dropLast(1)

        val root = roots.firstOrNull { it.canWrite() }
            ?: return FileOpResult(false, "Granted folder is read-only. Re-grant folder access with write permission.")

        val parentDir = resolveOrCreateDir(root, parentSegments, createMissing = true)
            ?: return FileOpResult(false, "Could not create or access parent folder for '$sanitized'.")

        val existing = parentDir.findFile(fileName)
        if (existing != null && !overwrite) {
            return FileOpResult(
                false,
                "File '$fileName' already exists. Confirm overwrite or choose a new filename.",
            )
        }

        val mime = explicitMime.ifBlank { guessMimeType(fileName) }
        val targetDoc = existing ?: parentDir.createFile(mime, fileName)
            ?: return FileOpResult(false, "Android storage refused to create '$fileName'.")

        val bytesToWrite = when {
            fileName.endsWith(".docx", ignoreCase = true) -> buildMinimalDocxBytes(content)
            fileName.endsWith(".pdf", ignoreCase = true) -> buildTextPdfBytes(fileName, content)
            else -> content.toByteArray(Charsets.UTF_8)
        }

        val wrote = runCatching {
            context.contentResolver.openOutputStream(targetDoc.uri, "wt")?.use { out ->
                out.write(bytesToWrite)
                out.flush()
            } ?: return@runCatching false
            true
        }.getOrDefault(false)

        return if (wrote) {
            FileOpResult(
                true,
                "${if (existing != null) "Updated" else "Created"} '$fileName' (${formatBytes(bytesToWrite.size.toLong())}).",
            )
        } else {
            FileOpResult(false, "Failed to write content to '$fileName'.")
        }
    }

    private fun renameEntry(pathOrName: String, newName: String): FileOpResult {
        val cleanedNew = newName.trim()
        if (cleanedNew.isEmpty() || cleanedNew.contains('/') || cleanedNew.contains("..")) {
            return FileOpResult(false, "Invalid new name '$newName'.")
        }
        val doc = resolveExistingEntry(pathOrName)
            ?: return FileOpResult(false, "Entry '$pathOrName' not found in granted folders.")
        val oldName = doc.name.orEmpty()
        return if (doc.renameTo(cleanedNew)) {
            FileOpResult(true, "Renamed '$oldName' to '$cleanedNew'.")
        } else {
            FileOpResult(false, "Failed to rename '$oldName' to '$cleanedNew'.")
        }
    }

    private fun copyFile(sourcePath: String, destPath: String): FileOpResult {
        val roots = getGrantedRootsOrFail() ?: return noAccessResult()
        val src = resolveExistingFile(sourcePath)
            ?: return FileOpResult(false, "Source file '$sourcePath' not found.")
        if (src.isDirectory) return FileOpResult(false, "Copying entire directories is not supported in one step; copy individual files.")

        val sanitizedDest = sanitizeRelativePath(destPath)
            ?: return FileOpResult(false, "Invalid destination path '$destPath'.")
        if (sanitizedDest.isEmpty()) return FileOpResult(false, "Provide destination path or filename.")

        val root = roots.firstOrNull { it.canWrite() }
            ?: return FileOpResult(false, "Granted folder is read-only.")
        val existingDestDir = findEntryAcrossRoots(roots, sanitizedDest)?.takeIf { it.isDirectory }
        val (destDir, destName) = if (existingDestDir != null) {
            existingDestDir to (src.name ?: "copied_file")
        } else {
            val parts = sanitizedDest.split('/').filter { it.isNotBlank() }
            val dir = resolveOrCreateDir(root, parts.dropLast(1), createMissing = true)
                ?: return FileOpResult(false, "Could not access destination folder.")
            dir to parts.last()
        }

        val mime = src.type ?: guessMimeType(destName)
        val created = destDir.createFile(mime, destName)
            ?: return FileOpResult(false, "Failed to create destination file '$destName'.")

        val copied = runCatching {
            context.contentResolver.openInputStream(src.uri)?.use { input ->
                context.contentResolver.openOutputStream(created.uri, "wt")?.use { output ->
                    input.copyTo(output)
                    output.flush()
                } ?: return@runCatching false
            } ?: return@runCatching false
            true
        }.getOrDefault(false)

        return if (copied) {
            FileOpResult(true, "Copied '${src.name}' to '$destName'.")
        } else {
            created.delete()
            FileOpResult(false, "Failed while copying '${src.name}'.")
        }
    }

    private fun moveFile(sourcePath: String, destPath: String): FileOpResult {
        val src = resolveExistingFile(sourcePath)
            ?: return FileOpResult(false, "Source file '$sourcePath' not found.")
        val copyRes = copyFile(sourcePath, destPath)
        if (!copyRes.success) return copyRes
        val deleted = src.delete()
        return if (deleted) {
            FileOpResult(true, "Moved '${src.name}' to '$destPath'.")
        } else {
            FileOpResult(false, "Copied '${src.name}' to '$destPath', but could not delete the original file.")
        }
    }

    private fun deleteEntry(pathOrName: String): FileOpResult {
        val doc = resolveExistingEntry(pathOrName)
            ?: return FileOpResult(false, "Entry '$pathOrName' was not found in granted folders.")
        val name = doc.name.orEmpty()
        return if (doc.delete()) {
            FileOpResult(true, "Deleted '$name'.")
        } else {
            FileOpResult(false, "Failed to delete '$name'. Ensure the folder is writable.")
        }
    }

    private fun createFolder(relativePath: String): FileOpResult {
        val roots = getGrantedRootsOrFail() ?: return noAccessResult()
        val sanitized = sanitizeRelativePath(relativePath)
            ?: return FileOpResult(false, "Invalid folder path '$relativePath'.")
        if (sanitized.isEmpty()) return FileOpResult(false, "Specify a folder name to create.")

        val root = roots.firstOrNull { it.canWrite() }
            ?: return FileOpResult(false, "Granted folder is read-only.")
        val segments = sanitized.split('/').filter { it.isNotBlank() }
        val dir = resolveOrCreateDir(root, segments, createMissing = true)
        return if (dir != null) {
            FileOpResult(true, "Folder '${dir.name}' is ready.")
        } else {
            FileOpResult(false, "Failed to create folder '$sanitized'.")
        }
    }

    /**
     * Verifies that a file exists, is non-empty, and is not a partial temporary download.
     */
    private fun verifyFileIntegrity(pathOrName: String): FileOpResult {
        val doc = resolveExistingEntry(pathOrName)
            ?: return FileOpResult(false, "File '$pathOrName' was not found for verification.")
        if (doc.isDirectory) {
            val files = doc.listFiles().filter { it.isFile && it.length() > 0L }
            return if (files.isNotEmpty()) {
                FileOpResult(true, "Verified folder '${doc.name}' contains ${files.size} complete file(s).")
            } else {
                FileOpResult(false, "Folder '${doc.name}' contains no verified non-empty files.")
            }
        }
        val name = doc.name.orEmpty()
        val size = doc.length()
        if (size <= 0L || com.example.execution.VerifiedFileArtifact.hasPartialExtension(name)) {
            return FileOpResult(false, "File '$name' appears incomplete or empty ($size bytes).")
        }
        return FileOpResult(true, "Verified complete file '$name' (${formatBytes(size)}, uri=${doc.uri}).")
    }

    /**
     * Compresses a folder (or single file) inside granted SAF storage into a verified .zip archive.
     */
    private fun compressFolderToZip(sourcePath: String, targetZipPath: String): FileOpResult {
        val roots = getGrantedRootsOrFail() ?: return noAccessResult()
        val src = resolveExistingEntry(sourcePath)
            ?: return FileOpResult(false, "Source '$sourcePath' was not found to compress.")
        val writableRoot = roots.firstOrNull { it.canWrite() }
            ?: return FileOpResult(false, "Granted folder is read-only.")

        val zipName = targetZipPath.trim()
            .ifBlank { "${src.name ?: "archive"}.zip" }
            .let { if (it.endsWith(".zip", ignoreCase = true)) it else "$it.zip" }
        val existingZip = writableRoot.findFile(zipName)
        existingZip?.delete()
        val zipDoc = writableRoot.createFile("application/zip", zipName)
            ?: return FileOpResult(false, "Failed to create ZIP archive '$zipName'.")

        val filesToPack = if (src.isDirectory) {
            src.listFiles().filter { it.isFile && it.length() >= 0L }
        } else {
            listOf(src)
        }
        if (filesToPack.isEmpty()) {
            zipDoc.delete()
            return FileOpResult(false, "No files found inside '${src.name}' to compress.")
        }

        val ok = runCatching {
            context.contentResolver.openOutputStream(zipDoc.uri, "wt")?.use { outStream ->
                ZipOutputStream(outStream).use { zos ->
                    for (entryFile in filesToPack) {
                        val entryName = entryFile.name ?: continue
                        zos.putNextEntry(ZipEntry(entryName))
                        context.contentResolver.openInputStream(entryFile.uri)?.use { input ->
                            input.copyTo(zos)
                        }
                        zos.closeEntry()
                    }
                    zos.finish()
                }
            } ?: return@runCatching false
            zipDoc.length() > 0L
        }.getOrDefault(false)

        return if (ok) {
            FileOpResult(
                true,
                "Compressed ${filesToPack.size} file(s) into '$zipName' (${formatBytes(zipDoc.length())}).",
            )
        } else {
            zipDoc.delete()
            FileOpResult(false, "Failed compressing '${src.name}' into '$zipName'.")
        }
    }

    /**
     * Queries granted SAF folders AND MediaStore Downloads for files matching [nameHint]
     * so [com.example.execution.IntelligentWaitingMonitor] can verify actual downloaded/saved files.
     */
    fun findMatchingVerifiedFiles(
        nameHint: String? = null,
        modifiedAfterMs: Long = 0L,
        maxResults: Int = 12,
    ): List<com.example.execution.VerifiedFileArtifact> {
        val hint = nameHint?.trim()?.lowercase(Locale.US).orEmpty()
        val found = mutableListOf<com.example.execution.VerifiedFileArtifact>()

        val roots = getPersistedTreeUris().mapNotNull { DocumentFile.fromTreeUri(context, it) }
        for (root in roots) {
            collectMatchingDocFiles(root, hint, modifiedAfterMs, found, maxResults, depth = 0)
            if (found.size >= maxResults) break
        }

        if (found.size < maxResults && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val projection = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_MODIFIED,
                )
                val uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                context.contentResolver.query(
                    uri,
                    projection,
                    null,
                    null,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                    val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    while (cursor.moveToNext() && found.size < maxResults) {
                        val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                        if (name.isBlank()) continue
                        if (hint.isNotEmpty() && !name.lowercase(Locale.US).contains(hint)) continue
                        val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                        val modMs = if (modCol >= 0) cursor.getLong(modCol) * 1000L else 0L
                        if (modifiedAfterMs > 0L && modMs > 0L && modMs < modifiedAfterMs) continue
                        val id = if (idCol >= 0) cursor.getLong(idCol) else 0L
                        val itemUri = Uri.withAppendedPath(uri, id.toString()).toString()
                        if (found.none { it.name.equals(name, ignoreCase = true) && it.sizeBytes == size }) {
                            found.add(
                                com.example.execution.VerifiedFileArtifact(
                                    name = name,
                                    uriOrPath = itemUri,
                                    sizeBytes = size,
                                    isPartialTemp = com.example.execution.VerifiedFileArtifact.hasPartialExtension(name),
                                    lastModifiedMs = modMs,
                                )
                            )
                        }
                    }
                }
            }
        }
        return found.sortedByDescending { it.lastModifiedMs }
    }

    fun findLatestDownloadedImageUri(
        minTimestampMs: Long = 0L,
        maxResults: Int = 20,
    ): MediaStoreImageCandidate? {
        val candidates = mutableListOf<MediaStoreImageCandidate>()
        val minSec = if (minTimestampMs > 0L) minTimestampMs / 1000L else 0L
        val relativePathColName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.MediaColumns.RELATIVE_PATH
        } else {
            null
        }
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.MediaColumns.DATE_ADDED)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            if (relativePathColName != null) add(relativePathColName)
        }.toTypedArray()

        fun queryCollection(collectionUri: Uri, imageOnly: Boolean) {
            runCatching {
                context.contentResolver.query(
                    collectionUri,
                    projection,
                    null,
                    null,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                    val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    val addedCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                    val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    val relCol = if (relativePathColName != null) cursor.getColumnIndex(relativePathColName) else -1
                    while (cursor.moveToNext() && candidates.size < maxResults) {
                        val id = if (idCol >= 0) cursor.getLong(idCol) else continue
                        val displayName = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                        val mimeType = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else ""
                        if (displayName.isBlank()) continue
                        if (!imageOnly && !mimeType.startsWith("image/", ignoreCase = true) &&
                            !displayName.lowercase(Locale.US).let {
                                it.endsWith(".png") || it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".webp")
                            }
                        ) {
                            continue
                        }
                        val dateAdded = if (addedCol >= 0) cursor.getLong(addedCol) else 0L
                        val dateModified = if (modCol >= 0) cursor.getLong(modCol) else 0L
                        val relPath = if (relCol >= 0) cursor.getString(relCol).orEmpty() else ""
                        val itemUri = Uri.withAppendedPath(collectionUri, id.toString()).toString()
                        candidates.add(
                            MediaStoreImageCandidate(
                                contentUriString = itemUri,
                                mimeType = mimeType.ifBlank { "image/*" },
                                displayName = displayName,
                                dateAddedSec = dateAdded,
                                dateModifiedSec = dateModified,
                                relativePath = relPath,
                            )
                        )
                    }
                }
            }
        }

        queryCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imageOnly = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && candidates.size < maxResults) {
            queryCollection(MediaStore.Downloads.EXTERNAL_CONTENT_URI, imageOnly = false)
        }
        return selectLatestMediaCandidate(candidates, minTimestampSec = minSec)
    }

    private fun collectMatchingDocFiles(
        dir: DocumentFile,
        hintLower: String,
        modifiedAfterMs: Long,
        out: MutableList<com.example.execution.VerifiedFileArtifact>,
        maxResults: Int,
        depth: Int,
    ) {
        if (depth > 3 || out.size >= maxResults) return
        val children = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
        for (child in children) {
            if (out.size >= maxResults) break
            if (child.isDirectory) {
                collectMatchingDocFiles(child, hintLower, modifiedAfterMs, out, maxResults, depth + 1)
            } else {
                val name = child.name.orEmpty()
                if (name.isBlank()) continue
                if (hintLower.isNotEmpty() && !name.lowercase(Locale.US).contains(hintLower)) continue
                val modMs = child.lastModified()
                if (modifiedAfterMs > 0L && modMs > 0L && modMs < modifiedAfterMs) continue
                out.add(
                    com.example.execution.VerifiedFileArtifact(
                        name = name,
                        uriOrPath = child.uri.toString(),
                        sizeBytes = child.length(),
                        isPartialTemp = com.example.execution.VerifiedFileArtifact.hasPartialExtension(name),
                        lastModifiedMs = modMs,
                    )
                )
            }
        }
    }

    private fun getGrantedRootsOrFail(): List<DocumentFile>? {
        val roots = getPersistedTreeUris().mapNotNull { DocumentFile.fromTreeUri(context, it) }
        return roots.takeIf { it.isNotEmpty() }
    }

    private fun noAccessResult(): FileOpResult = FileOpResult(
        false,
        "File access is not granted yet. Open Permissions and tap 'Grant Folder Access' to pick Downloads, Documents, or a storage folder via Android's official folder picker.",
    )

    private fun resolveExistingFile(pathOrName: String): DocumentFile? {
        val entry = resolveExistingEntry(pathOrName) ?: return null
        return entry
    }

    private fun resolveExistingEntry(pathOrName: String): DocumentFile? {
        val roots = getPersistedTreeUris().mapNotNull { DocumentFile.fromTreeUri(context, it) }
        if (roots.isEmpty()) return null
        val sanitized = sanitizeRelativePath(pathOrName) ?: return null
        if (sanitized.isEmpty()) return roots.first()
        // First try exact relative path
        findEntryAcrossRoots(roots, sanitized)?.let { return it }
        // Fallback: recursive exact/case-insensitive filename match
        val targetName = sanitized.substringAfterLast('/')
        for (root in roots) {
            findByNameRecursive(root, targetName, maxDepth = 5)?.let { return it }
        }
        return null
    }

    private fun findEntryAcrossRoots(roots: List<DocumentFile>, sanitizedPath: String): DocumentFile? {
        val segments = sanitizedPath.split('/').filter { it.isNotBlank() }
        for (root in roots) {
            val effectiveSegments = if (segments.isNotEmpty() && root.name.equals(segments.first(), ignoreCase = true)) {
                segments.drop(1)
            } else {
                segments
            }
            var curr: DocumentFile? = root
            for (seg in effectiveSegments) {
                curr = curr?.listFiles()?.firstOrNull { it.name.equals(seg, ignoreCase = true) }
                if (curr == null) break
            }
            if (curr != null) return curr
        }
        return null
    }

    private fun findByNameRecursive(dir: DocumentFile, name: String, maxDepth: Int): DocumentFile? {
        if (maxDepth < 0 || !dir.isDirectory) return null
        val children = dir.listFiles()
        children.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it }
        for (child in children) {
            if (child.isDirectory) {
                findByNameRecursive(child, name, maxDepth - 1)?.let { return it }
            }
        }
        return null
    }

    private fun resolveOrCreateDir(
        root: DocumentFile,
        segments: List<String>,
        createMissing: Boolean,
    ): DocumentFile? {
        var current = root
        val effective = if (segments.isNotEmpty() && root.name.equals(segments.first(), ignoreCase = true)) {
            segments.drop(1)
        } else {
            segments
        }
        for (seg in effective) {
            val existing = current.listFiles().firstOrNull { it.isDirectory && it.name.equals(seg, ignoreCase = true) }
            current = existing ?: if (createMissing) {
                current.createDirectory(seg) ?: return null
            } else {
                return null
            }
        }
        return current
    }

    private fun searchRecursively(
        dir: DocumentFile,
        prefix: String,
        queryLower: String,
        results: MutableList<String>,
        maxResults: Int,
        maxDepth: Int,
    ) {
        if (maxDepth < 0 || results.size >= maxResults || !dir.isDirectory) return
        for (child in dir.listFiles()) {
            if (results.size >= maxResults) return
            val name = child.name.orEmpty()
            val fullPath = "$prefix/$name"
            if (name.lowercase(Locale.US).contains(queryLower)) {
                val tag = if (child.isDirectory) "[DIR]" else "[${formatBytes(child.length())}]"
                results.add("${results.size + 1}. $tag $fullPath")
            }
            if (child.isDirectory) {
                searchRecursively(child, fullPath, queryLower, results, maxResults, maxDepth - 1)
            }
        }
    }

    private fun searchMediaStoreDownloads(queryLower: String, results: MutableList<String>, maxTotal: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val projection = arrayOf(
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.MIME_TYPE,
            )
            val selection = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                arrayOf("%$queryLower%"),
                "${MediaStore.Downloads.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && results.size < maxTotal) {
                    val name = cursor.getString(0).orEmpty()
                    val size = cursor.getLong(1)
                    results.add("${results.size + 1}. [Downloads ${formatBytes(size)}] $name")
                }
            }
        }
    }

    private fun readAllBytes(uri: Uri): ByteArray? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    }.getOrNull()

    private fun readHeaderBytes(uri: Uri, maxBytes: Int): ByteArray = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(maxBytes)
            val n = input.read(buf)
            if (n > 0) buf.copyOf(n) else ByteArray(0)
        } ?: ByteArray(0)
    }.getOrDefault(ByteArray(0))

    private fun countPdfPages(uri: Uri): Int = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            PdfRenderer(pfd).use { renderer -> renderer.pageCount }
        } ?: 0
    }.getOrDefault(0)

    private fun buildTextPdfBytes(title: String, text: String): ByteArray {
        val doc = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
        val page = doc.startPage(pageInfo)
        val canvas = page.canvas
        canvas.drawColor(Color.WHITE)
        val titlePaint = Paint().apply {
            color = Color.BLACK
            textSize = 16f
            isFakeBoldText = true
            isAntiAlias = true
        }
        val bodyPaint = Paint().apply {
            color = Color.DKGRAY
            textSize = 12f
            isAntiAlias = true
        }
        var y = 48f
        canvas.drawText(title.removeSuffix(".pdf"), 40f, y, titlePaint)
        y += 28f
        val lines = text.lines().flatMap { line -> line.chunked(78).ifEmpty { listOf("") } }
        for (line in lines) {
            if (y > 800f) break
            canvas.drawText(line, 40f, y, bodyPaint)
            y += 18f
        }
        doc.finishPage(page)
        val baos = ByteArrayOutputStream()
        doc.writeTo(baos)
        doc.close()
        return baos.toByteArray()
    }

    companion object {
        private const val MAX_READ_BYTES = 8L * 1024L * 1024L

        data class MediaStoreImageCandidate(
            val contentUriString: String,
            val mimeType: String,
            val displayName: String,
            val dateAddedSec: Long = 0L,
            val dateModifiedSec: Long = 0L,
            val relativePath: String = "",
        )

        fun selectLatestMediaCandidate(
            candidates: List<MediaStoreImageCandidate>,
            minTimestampSec: Long = 0L,
        ): MediaStoreImageCandidate? {
            return candidates
                .asSequence()
                .filter { it.contentUriString.startsWith("content://") }
                .filter { !com.example.execution.VerifiedFileArtifact.hasPartialExtension(it.displayName) }
                .filter { cand ->
                    if (minTimestampSec <= 0L) {
                        true
                    } else {
                        maxOf(cand.dateAddedSec, cand.dateModifiedSec) >= minTimestampSec
                    }
                }
                .sortedWith(
                    compareByDescending<MediaStoreImageCandidate> { maxOf(it.dateAddedSec, it.dateModifiedSec) }
                        .thenByDescending {
                            val rel = it.relativePath.lowercase(Locale.US)
                            val name = it.displayName.lowercase(Locale.US)
                            rel.contains("gemini") || name.contains("gemini")
                        }
                )
                .firstOrNull()
        }

        fun sanitizeRelativePath(raw: String): String? {
            if (raw.contains('\u0000')) return null
            val normalized = raw.replace('\\', '/').trim().trim('/')
            val parts = normalized.split('/').filter { it.isNotEmpty() }
            if (parts.any { it == ".." || it == "." }) return null
            return parts.joinToString("/")
        }

        fun detectFileType(fileName: String, mimeType: String?, bytes: ByteArray): String {
            val lower = fileName.lowercase(Locale.US)
            val isPdfMagic = bytes.size >= 4 &&
                bytes[0] == '%'.code.toByte() &&
                bytes[1] == 'P'.code.toByte() &&
                bytes[2] == 'D'.code.toByte() &&
                bytes[3] == 'F'.code.toByte()
            val isZipMagic = bytes.size >= 2 &&
                bytes[0] == 'P'.code.toByte() &&
                bytes[1] == 'K'.code.toByte()

            return when {
                lower.endsWith(".pdf") || isPdfMagic || mimeType == "application/pdf" -> "PDF"
                lower.endsWith(".docx") || mimeType == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "DOCX"
                lower.endsWith(".zip") || lower.endsWith(".jar") || (isZipMagic && !lower.endsWith(".docx")) -> "ZIP"
                lower.endsWith(".json") || mimeType == "application/json" -> "JSON"
                lower.endsWith(".xml") || mimeType == "application/xml" || mimeType == "text/xml" -> "XML"
                lower.endsWith(".html") || lower.endsWith(".htm") || mimeType == "text/html" -> "HTML"
                lower.endsWith(".csv") || mimeType == "text/csv" -> "CSV"
                lower.endsWith(".md") -> "MARKDOWN"
                lower.endsWith(".txt") || lower.endsWith(".log") || lower.endsWith(".kt") ||
                    lower.endsWith(".java") || lower.endsWith(".py") || lower.endsWith(".yaml") ||
                    lower.endsWith(".yml") || mimeType?.startsWith("text/") == true -> "TEXT"
                else -> "BINARY"
            }
        }

        fun guessMimeType(fileName: String): String {
            val lower = fileName.lowercase(Locale.US)
            return when {
                lower.endsWith(".pdf") -> "application/pdf"
                lower.endsWith(".docx") -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                lower.endsWith(".zip") -> "application/zip"
                lower.endsWith(".json") -> "application/json"
                lower.endsWith(".xml") -> "application/xml"
                lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
                lower.endsWith(".csv") -> "text/csv"
                lower.endsWith(".md") -> "text/markdown"
                else -> "text/plain"
            }
        }

        fun extractDocxText(bytes: ByteArray): String {
            return runCatching {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (entry.name.equals("word/document.xml", ignoreCase = true)) {
                            val xml = zis.readBytes().toString(Charsets.UTF_8)
                            return@use parseWordDocumentXml(xml)
                        }
                        entry = zis.nextEntry
                    }
                    ""
                }
            }.getOrDefault("")
        }

        private fun parseWordDocumentXml(xml: String): String {
            val paragraphs = xml.split(Regex("</w:p>"))
            val result = mutableListOf<String>()
            val textRegex = Regex("<w:t[^>]*>(.*?)</w:t>", setOf(RegexOption.DOT_MATCHES_ALL))
            for (para in paragraphs) {
                val runs = textRegex.findAll(para).map { unescapeXml(it.groupValues[1]) }.joinToString("")
                if (runs.isNotBlank()) result.add(runs.trim())
            }
            return result.joinToString("\n")
        }

        fun buildMinimalDocxBytes(content: String): ByteArray {
            val escapedParagraphs = content.lines().joinToString("") { line ->
                "<w:p><w:r><w:t xml:space=\"preserve\">${escapeXml(line)}</w:t></w:r></w:p>"
            }
            val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$escapedParagraphs</w:body></w:document>"""
            val contentTypesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""
            val relsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

            val baos = ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                writeZipEntry(zos, "[Content_Types].xml", contentTypesXml)
                writeZipEntry(zos, "_rels/.rels", relsXml)
                writeZipEntry(zos, "word/document.xml", documentXml)
            }
            return baos.toByteArray()
        }

        fun summarizeZipEntries(bytes: ByteArray, maxEntries: Int = 30): String {
            val entries = mutableListOf<String>()
            runCatching {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null && entries.size < maxEntries) {
                        val size = if (entry.size >= 0) formatBytes(entry.size) else "?"
                        entries.add("${entries.size + 1}. ${entry.name} ($size)")
                        entry = zis.nextEntry
                    }
                }
            }
            return if (entries.isEmpty()) "Archive is empty or unreadable." else entries.joinToString("\n")
        }

        /**
         * Pure-Kotlin PDF plain-text operator extractor for standard uncompressed PDF text objects.
         */
        fun extractPdfText(bytes: ByteArray): String {
            val raw = String(bytes, Charsets.ISO_8859_1)
            val sb = StringBuilder()
            val tjRegex = Regex("\\(([^()\\\\]*(?:\\\\.[^()\\\\]*)*)\\)\\s*Tj")
            for (match in tjRegex.findAll(raw)) {
                val cleaned = match.groupValues[1]
                    .replace("\\(", "(")
                    .replace("\\)", ")")
                    .replace("\\\\", "\\")
                    .trim()
                if (cleaned.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(cleaned)
                }
                if (sb.length > 3500) break
            }
            return sb.toString().trim()
        }

        private fun writeZipEntry(zos: ZipOutputStream, name: String, text: String) {
            zos.putNextEntry(ZipEntry(name))
            zos.write(text.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        private fun escapeXml(s: String): String = s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

        private fun unescapeXml(s: String): String = s
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")

        fun formatBytes(bytes: Long): String {
            if (bytes < 1024L) return "${bytes}B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.US, "%.1fKB", kb)
            return String.format(Locale.US, "%.1fMB", kb / 1024.0)
        }
    }
}
