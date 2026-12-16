package com.files.app.data

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.files.app.model.CategorySummary
import com.files.app.model.FileCategory
import com.files.app.model.FileItem
import com.files.app.model.SortOption
import com.files.app.model.SortOrder
import com.files.app.model.StorageSegment
import com.files.app.model.StorageVolumeInfo
import com.files.app.model.TrashEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

class FileRepository(
    private val context: Context,
    private val preferencesRepository: PreferencesRepository
) {
    private val trashDir: File by lazy {
        File(context.filesDir, "trash").apply { if (!exists()) mkdirs() }
    }
    private val trashManifestFile: File by lazy {
        File(context.filesDir, "trash_manifest.json")
    }

    fun getInternalRootPath(): String = Environment.getExternalStorageDirectory().absolutePath

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    suspend fun getStorageVolumes(safTreeUris: Set<String>): List<StorageVolumeInfo> = withContext(Dispatchers.IO) {
        val volumes = mutableListOf<StorageVolumeInfo>()
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val categoryTotals = getCategorySummaries().associate { it.category to it.totalBytes }

        val internalRoot = Environment.getExternalStorageDirectory()
        val internalStat = runCatching { StatFs(internalRoot.absolutePath) }.getOrNull()
        val internalTotal = internalStat?.totalBytes ?: 0L
        val internalFree = internalStat?.availableBytes ?: 0L
        val internalUsed = (internalTotal - internalFree).coerceAtLeast(0L)

        val internalSegments = listOf(
            StorageSegment(FileCategory.IMAGES, categoryTotals[FileCategory.IMAGES] ?: 0L),
            StorageSegment(FileCategory.VIDEOS, categoryTotals[FileCategory.VIDEOS] ?: 0L),
            StorageSegment(FileCategory.AUDIO, categoryTotals[FileCategory.AUDIO] ?: 0L),
            StorageSegment(FileCategory.DOCUMENTS, categoryTotals[FileCategory.DOCUMENTS] ?: 0L),
            StorageSegment(FileCategory.APK, categoryTotals[FileCategory.APK] ?: 0L),
            StorageSegment(FileCategory.ARCHIVES, categoryTotals[FileCategory.ARCHIVES] ?: 0L),
        ).filter { it.bytes > 0L }

        volumes.add(
            StorageVolumeInfo(
                id = "internal",
                label = "Внутренняя память",
                rootPath = internalRoot.absolutePath,
                isRemovable = false,
                totalBytes = internalTotal,
                freeBytes = internalFree,
                usedBytes = internalUsed,
                segments = internalSegments
            )
        )

        storageManager.storageVolumes.filter { it.isRemovable }.forEachIndexed { idx, volume ->
            val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) volume.directory else null
            if (dir != null && dir.exists()) {
                val stat = runCatching { StatFs(dir.absolutePath) }.getOrNull()
                val total = stat?.totalBytes ?: 0L
                val free = stat?.availableBytes ?: 0L
                volumes.add(
                    StorageVolumeInfo(
                        id = "sd_$idx",
                        label = volume.getDescription(context) ?: "SD-карта",
                        rootPath = dir.absolutePath,
                        isRemovable = true,
                        totalBytes = total,
                        freeBytes = free,
                        usedBytes = (total - free).coerceAtLeast(0L)
                    )
                )
            }
        }

        safTreeUris.forEachIndexed { idx, uriStr ->
            val uri = Uri.parse(uriStr)
            val doc = DocumentFile.fromTreeUri(context, uri)
            if (doc != null && doc.exists()) {
                volumes.add(
                    StorageVolumeInfo(
                        id = "saf_$idx",
                        label = doc.name ?: "Внешняя папка (SAF)",
                        rootPath = uriStr,
                        isRemovable = true,
                        totalBytes = 0L,
                        freeBytes = 0L,
                        usedBytes = 0L,
                        safTreeUri = uri
                    )
                )
            }
        }

        volumes
    }

    suspend fun getRecentFiles(limit: Int = 20): List<FileItem> = withContext(Dispatchers.IO) {
        val result = mutableListOf<FileItem>()
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.MIME_TYPE
        )
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Files.getContentUri("external")
        }
        val selection = "${MediaStore.Files.FileColumns.SIZE} > 0 AND ${MediaStore.Files.FileColumns.MIME_TYPE} IS NOT NULL"
        val sortOrder = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"

        runCatching {
            context.contentResolver.query(collection, projection, selection, null, sortOrder)?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Files.FileColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                val sizeCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val modCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
                val addCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATE_ADDED)
                val mimeCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                if (idCol < 0 || dataCol < 0) return@use

                while (cursor.moveToNext() && result.size < limit) {
                    val id = cursor.getLong(idCol)
                    val path = cursor.getString(dataCol) ?: continue
                    val name = (if (nameCol >= 0) cursor.getString(nameCol) else null) ?: File(path).name
                    if (name.startsWith(".")) continue
                    val mime = (if (mimeCol >= 0) cursor.getString(mimeCol) else null) ?: "application/octet-stream"
                    val ext = name.substringAfterLast('.', "").lowercase()
                    val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else File(path).length()
                    val modified = if (modCol >= 0) cursor.getLong(modCol) * 1000L else File(path).lastModified()
                    val created = if (addCol >= 0) cursor.getLong(addCol) * 1000L else null
                    result.add(
                        FileItem(
                            id = "ms_$id",
                            name = name,
                            path = path,
                            uri = ContentUris.withAppendedId(collection, id),
                            isDirectory = false,
                            sizeBytes = size,
                            lastModifiedMillis = modified,
                            createdMillis = created,
                            mimeType = mime,
                            extension = ext,
                            isHidden = false
                        )
                    )
                }
            }
        }
        result
    }

    suspend fun getCategorySummaries(): List<CategorySummary> = withContext(Dispatchers.IO) {
        FileCategory.entries.map { category ->
            val files = getFilesByCategory(category, showHidden = false)
            CategorySummary(
                category = category,
                count = files.size,
                totalBytes = files.sumOf { it.sizeBytes }
            )
        }
    }

    suspend fun getFilesByCategory(
        category: FileCategory,
        showHidden: Boolean
    ): List<FileItem> = withContext(Dispatchers.IO) {
        if (category == FileCategory.DOWNLOADS) {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return@withContext if (downloadsDir.exists() && downloadsDir.canRead()) {
                listDirectory(downloadsDir.absolutePath, showHidden, SortOption.DATE, SortOrder.DESC)
                    .getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }

        val items = mutableListOf<FileItem>()
        val collection = when (category) {
            FileCategory.IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            FileCategory.VIDEOS -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            FileCategory.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
            } else {
                MediaStore.Files.getContentUri("external")
            }
        }

        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE
        )

        runCatching {
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val addCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                if (idCol < 0 || dataCol < 0) return@use

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val path = cursor.getString(dataCol) ?: continue
                    val name = (if (nameCol >= 0) cursor.getString(nameCol) else null) ?: File(path).name
                    val isHidden = name.startsWith(".")
                    if (!showHidden && isHidden) continue
                    val ext = name.substringAfterLast('.', "").lowercase()
                    val mime = (if (mimeCol >= 0) cursor.getString(mimeCol) else null) ?: guessMimeType(ext)
                    val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else File(path).length()
                    if (size <= 0L) continue

                    val matches = when (category) {
                        FileCategory.IMAGES, FileCategory.VIDEOS, FileCategory.AUDIO -> true
                        FileCategory.DOCUMENTS -> ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "rtf", "odt")
                        FileCategory.APK -> ext == "apk"
                        FileCategory.ARCHIVES -> ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz")
                        FileCategory.DOWNLOADS -> false
                    }
                    if (!matches) continue

                    items.add(
                        FileItem(
                            id = "${category.name}_$id",
                            name = name,
                            path = path,
                            uri = ContentUris.withAppendedId(collection, id),
                            isDirectory = false,
                            sizeBytes = size,
                            lastModifiedMillis = if (modCol >= 0) cursor.getLong(modCol) * 1000L else File(path).lastModified(),
                            createdMillis = if (addCol >= 0) cursor.getLong(addCol) * 1000L else null,
                            mimeType = mime,
                            extension = ext,
                            isHidden = isHidden
                        )
                    )
                }
            }
        }
        items
    }

    suspend fun listDirectory(
        directoryPath: String,
        showHidden: Boolean,
        sortOption: SortOption,
        sortOrder: SortOrder
    ): Result<List<FileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(directoryPath)
            if (!dir.exists()) throw IOException("Папка не найдена: $directoryPath")
            if (!dir.canRead()) throw SecurityException("Нет разрешения на чтение папки: ${dir.name}")

            val children = dir.listFiles() ?: throw SecurityException("Доступ к содержимому ограничен системой")
            val mapped = children.mapNotNull { file ->
                val hidden = file.isHidden || file.name.startsWith(".")
                if (!showHidden && hidden) return@mapNotNull null
                file.toFileItem()
            }
            sortFiles(mapped, sortOption, sortOrder)
        }
    }

    suspend fun listSafDirectory(
        treeOrDocUri: Uri,
        showHidden: Boolean,
        sortOption: SortOption,
        sortOrder: SortOrder
    ): Result<List<FileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val doc = DocumentFile.fromTreeUri(context, treeOrDocUri)
                ?: throw IOException("Не удалось открыть SAF-директорию")
            val children = doc.listFiles().mapNotNull { child ->
                val name = child.name ?: return@mapNotNull null
                val hidden = name.startsWith(".")
                if (!showHidden && hidden) return@mapNotNull null
                val ext = if (child.isDirectory) "" else name.substringAfterLast('.', "").lowercase()
                FileItem(
                    id = child.uri.toString(),
                    name = name,
                    path = child.uri.toString(),
                    uri = child.uri,
                    isDirectory = child.isDirectory,
                    sizeBytes = child.length(),
                    lastModifiedMillis = child.lastModified(),
                    createdMillis = null,
                    mimeType = child.type ?: if (child.isDirectory) "inode/directory" else guessMimeType(ext),
                    extension = ext,
                    isHidden = hidden,
                    isSafDocument = true
                )
            }
            sortFiles(children, sortOption, sortOrder)
        }
    }

    suspend fun createFolder(parentPath: String, folderName: String): Result<FileItem> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = folderName.trim()
            if (cleanName.isEmpty()) throw IllegalArgumentException("Введите название папки")
            val target = File(parentPath, cleanName)
            if (target.exists()) throw IOException("Папка с таким именем уже существует")
            if (!target.mkdirs()) throw SecurityException("Не удалось создать папку — проверьте права доступа")
            target.toFileItem()
        }
    }

    suspend fun renameItem(item: FileItem, newName: String): Result<FileItem> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = newName.trim()
            if (clean.isEmpty()) throw IllegalArgumentException("Название не может быть пустым")
            if (item.isSafDocument) {
                val doc = DocumentFile.fromSingleUri(context, item.uri)
                    ?: throw IOException("Файл недоступен")
                if (!doc.renameTo(clean)) throw IOException("Не удалось переименовать SAF-документ")
                return@runCatching item.copy(
                    id = doc.uri.toString(),
                    name = clean,
                    path = doc.uri.toString(),
                    uri = doc.uri
                )
            }
            val src = File(item.path)
            val dst = File(src.parentFile, clean)
            if (dst.exists()) throw IOException("Файл с таким именем уже существует")
            if (!src.renameTo(dst)) throw SecurityException("Не удалось переименовать объект")
            dst.toFileItem()
        }
    }

    suspend fun copyOrMove(
        items: List<FileItem>,
        targetDirectoryPath: String,
        move: Boolean
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val targetDir = File(targetDirectoryPath)
            if (!targetDir.exists() || !targetDir.isDirectory) {
                throw IOException("Целевая папка недоступна")
            }
            var count = 0
            for (item in items) {
                val src = File(item.path)
                if (!src.exists()) continue
                val dest = uniqueDestination(targetDir, src.name)
                if (move) {
                    if (!src.renameTo(dest)) {
                        src.copyRecursively(dest, overwrite = false)
                        src.deleteRecursively()
                    }
                } else {
                    src.copyRecursively(dest, overwrite = false)
                }
                count++
            }
            count
        }
    }

    suspend fun moveToTrash(items: List<FileItem>): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val manifest = loadTrashManifest().toMutableList()
            var moved = 0
            for (item in items) {
                if (item.isSafDocument) {
                    val doc = DocumentFile.fromSingleUri(context, item.uri)
                    if (doc?.delete() == true) moved++
                    continue
                }
                val src = File(item.path)
                if (!src.exists()) continue
                val entryId = UUID.randomUUID().toString()
                val trashedFile = File(trashDir, "${entryId}_${src.name}")
                val success = src.renameTo(trashedFile) || run {
                    src.copyRecursively(trashedFile, overwrite = true)
                    src.deleteRecursively()
                }
                if (success) {
                    manifest.add(
                        0,
                        TrashEntry(
                            id = entryId,
                            originalName = item.name,
                            originalPath = item.path,
                            trashFilePath = trashedFile.absolutePath,
                            isDirectory = item.isDirectory,
                            sizeBytes = item.sizeBytes,
                            mimeType = item.mimeType,
                            deletedAtMillis = System.currentTimeMillis()
                        )
                    )
                    moved++
                }
            }
            saveTrashManifest(manifest)
            moved
        }
    }

    suspend fun getTrashEntries(): List<TrashEntry> = withContext(Dispatchers.IO) {
        loadTrashManifest().filter { File(it.trashFilePath).exists() }
    }

    suspend fun restoreFromTrash(entry: TrashEntry): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val trashed = File(entry.trashFilePath)
            if (!trashed.exists()) throw IOException("Файл в корзине отсутствует")
            val original = File(entry.originalPath)
            original.parentFile?.mkdirs()
            val destination = if (original.exists()) {
                uniqueDestination(original.parentFile ?: Environment.getExternalStorageDirectory(), entry.originalName)
            } else {
                original
            }
            if (!trashed.renameTo(destination)) {
                trashed.copyRecursively(destination, overwrite = false)
                trashed.deleteRecursively()
            }
            val updated = loadTrashManifest().filterNot { it.id == entry.id }
            saveTrashManifest(updated)
        }
    }

    suspend fun deletePermanently(entry: TrashEntry): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            File(entry.trashFilePath).deleteRecursively()
            val updated = loadTrashManifest().filterNot { it.id == entry.id }
            saveTrashManifest(updated)
        }
    }

    suspend fun emptyTrash(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            trashDir.listFiles()?.forEach { it.deleteRecursively() }
            saveTrashManifest(emptyList())
        }
    }

    suspend fun searchFiles(
        query: String,
        rootPath: String,
        categoryFilter: FileCategory?,
        extensionFilter: String?,
        showHidden: Boolean
    ): List<FileItem> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().lowercase()
        val cleanExt = extensionFilter?.trim()?.removePrefix(".")?.lowercase().orEmpty()
        val results = mutableListOf<FileItem>()
        val root = File(rootPath)
        if (!root.exists() || !root.canRead()) return@withContext emptyList()

        root.walkTopDown()
            .onEnter { dir ->
                val hidden = dir.isHidden || dir.name.startsWith(".")
                (showHidden || !hidden) && dir.canRead()
            }
            .forEach { file ->
                if (results.size >= 250) return@forEach
                if (file == root) return@forEach
                val hidden = file.isHidden || file.name.startsWith(".")
                if (!showHidden && hidden) return@forEach

                val matchesName = cleanQuery.isEmpty() || file.name.lowercase().contains(cleanQuery)
                val ext = if (file.isDirectory) "" else file.extension.lowercase()
                val matchesExt = cleanExt.isEmpty() || ext == cleanExt
                val matchesCat = categoryFilter == null || matchesCategory(file, ext, categoryFilter)

                if (matchesName && matchesExt && matchesCat) {
                    results.add(file.toFileItem())
                }
            }
        results
    }

    suspend fun readTextContent(item: FileItem, maxChars: Int = 200_000): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (item.isSafDocument || item.uri.scheme == "content") {
                context.contentResolver.openInputStream(item.uri)?.bufferedReader()?.use { reader ->
                    val text = reader.readText()
                    if (text.length > maxChars) text.take(maxChars) else text
                } ?: throw IOException("Не удалось открыть файл")
            } else {
                val file = File(item.path)
                val text = file.readText()
                if (text.length > maxChars) text.take(maxChars) else text
            }
        }
    }

    fun getFileItemForPath(path: String): FileItem? {
        val f = File(path)
        return if (f.exists()) f.toFileItem() else null
    }

    fun buildShareIntent(items: List<FileItem>): Intent {
        val uris = ArrayList(items.map { resolveShareUri(it) })
        return if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = items.first().mimeType
                putExtra(Intent.EXTRA_STREAM, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    fun buildOpenWithIntent(item: FileItem): Intent {
        val uri = resolveShareUri(item)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun resolveShareUri(item: FileItem): Uri {
        return if (item.uri.scheme == "content") {
            item.uri
        } else {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                File(item.path)
            )
        }
    }

    private fun sortFiles(
        list: List<FileItem>,
        option: SortOption,
        order: SortOrder
    ): List<FileItem> {
        val comparator = when (option) {
            SortOption.NAME -> compareBy<FileItem> { it.name.lowercase() }
            SortOption.SIZE -> compareBy<FileItem> { it.sizeBytes }
            SortOption.DATE -> compareBy<FileItem> { it.lastModifiedMillis }
            SortOption.TYPE -> compareBy<FileItem> { it.extension.lowercase() }.thenBy { it.name.lowercase() }
        }
        val ordered = if (order == SortOrder.ASC) comparator else comparator.reversed()
        return list.sortedWith(compareByDescending<FileItem> { it.isDirectory }.then(ordered))
    }

    private fun File.toFileItem(): FileItem {
        val ext = if (isDirectory) "" else extension.lowercase()
        val created = runCatching {
            Files.readAttributes(toPath(), BasicFileAttributes::class.java).creationTime().toMillis()
        }.getOrNull()
        val childCount = if (isDirectory) list()?.size else null
        return FileItem(
            id = absolutePath,
            name = name,
            path = absolutePath,
            uri = Uri.fromFile(this),
            isDirectory = isDirectory,
            sizeBytes = if (isDirectory) 0L else length(),
            lastModifiedMillis = lastModified(),
            createdMillis = created,
            mimeType = if (isDirectory) "inode/directory" else guessMimeType(ext),
            extension = ext,
            isHidden = isHidden || name.startsWith("."),
            childCount = childCount
        )
    }

    private fun matchesCategory(file: File, ext: String, category: FileCategory): Boolean {
        if (file.isDirectory) return false
        return when (category) {
            FileCategory.IMAGES -> ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "bmp")
            FileCategory.VIDEOS -> ext in setOf("mp4", "mkv", "webm", "3gp", "mov", "avi")
            FileCategory.AUDIO -> ext in setOf("mp3", "wav", "ogg", "m4a", "flac", "aac", "opus")
            FileCategory.DOCUMENTS -> ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "rtf")
            FileCategory.DOWNLOADS -> file.absolutePath.contains("/Download", ignoreCase = true)
            FileCategory.APK -> ext == "apk"
            FileCategory.ARCHIVES -> ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2")
        }
    }

    private fun guessMimeType(ext: String): String {
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun uniqueDestination(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var index = 1
        while (candidate.exists()) {
            val nextName = if (ext.isEmpty()) "$base ($index)" else "$base ($index).$ext"
            candidate = File(dir, nextName)
            index++
        }
        return candidate
    }

    private fun loadTrashManifest(): List<TrashEntry> {
        if (!trashManifestFile.exists()) return emptyList()
        return runCatching {
            Json.decodeFromString<List<TrashEntry>>(trashManifestFile.readText())
        }.getOrDefault(emptyList())
    }

    private fun saveTrashManifest(entries: List<TrashEntry>) {
        trashManifestFile.writeText(Json.encodeToString(entries))
    }
}
