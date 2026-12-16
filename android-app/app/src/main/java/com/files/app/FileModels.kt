package com.files.app.model

import android.net.Uri
import kotlinx.serialization.Serializable

enum class FileCategory(val label: String) {
    IMAGES("Изображения"),
    VIDEOS("Видео"),
    AUDIO("Аудио"),
    DOCUMENTS("Документы"),
    DOWNLOADS("Загрузки"),
    APK("APK"),
    ARCHIVES("Архивы")
}

enum class PreviewKind {
    IMAGE,
    VIDEO,
    AUDIO,
    PDF,
    TEXT,
    UNSUPPORTED
}

enum class SortOption(val label: String) {
    NAME("Имя"),
    SIZE("Размер"),
    DATE("Дата изменения"),
    TYPE("Тип")
}

enum class SortOrder(val label: String) {
    ASC("По возрастанию"),
    DESC("По убыванию")
}

enum class ViewMode {
    LIST,
    GRID
}

enum class ThemeMode(val label: String) {
    SYSTEM("Как в системе"),
    LIGHT("Светлая"),
    DARK("Тёмная")
}

enum class ClipboardAction {
    COPY,
    MOVE
}

data class FileItem(
    val id: String,
    val name: String,
    val path: String,
    val uri: Uri,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val createdMillis: Long?,
    val mimeType: String,
    val extension: String,
    val isHidden: Boolean,
    val childCount: Int? = null,
    val isSafDocument: Boolean = false
) {
    val previewKind: PreviewKind
        get() = when {
            isDirectory -> PreviewKind.UNSUPPORTED
            mimeType.startsWith("image/") || extension in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic") -> PreviewKind.IMAGE
            mimeType.startsWith("video/") || extension in setOf("mp4", "mkv", "webm", "3gp", "mov", "avi") -> PreviewKind.VIDEO
            mimeType.startsWith("audio/") || extension in setOf("mp3", "wav", "ogg", "m4a", "flac", "aac", "opus") -> PreviewKind.AUDIO
            mimeType == "application/pdf" || extension == "pdf" -> PreviewKind.PDF
            mimeType.startsWith("text/") || extension in setOf(
                "txt", "md", "json", "xml", "kt", "java", "py", "js", "ts", "html", "css", "csv", "log", "yaml", "yml", "ini", "conf", "gradle", "kts"
            ) -> PreviewKind.TEXT
            else -> PreviewKind.UNSUPPORTED
        }
}

data class CategorySummary(
    val category: FileCategory,
    val count: Int,
    val totalBytes: Long
)

data class StorageSegment(
    val category: FileCategory,
    val bytes: Long
)

data class StorageVolumeInfo(
    val id: String,
    val label: String,
    val rootPath: String,
    val isRemovable: Boolean,
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long,
    val segments: List<StorageSegment> = emptyList(),
    val safTreeUri: Uri? = null
)

@Serializable
data class TrashEntry(
    val id: String,
    val originalName: String,
    val originalPath: String,
    val trashFilePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val mimeType: String,
    val deletedAtMillis: Long
)

data class BreadcrumbSegment(
    val label: String,
    val path: String,
    val safUri: Uri? = null
)

data class ClipboardState(
    val items: List<FileItem>,
    val action: ClipboardAction
)

data class AppPreferences(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val customSeedColorHex: String? = null,
    val showHiddenFiles: Boolean = false,
    val viewMode: ViewMode = ViewMode.LIST,
    val sortOption: SortOption = SortOption.NAME,
    val sortOrder: SortOrder = SortOrder.ASC,
    val favorites: Set<String> = emptySet(),
    val searchHistory: List<String> = emptyList(),
    val safTreeUris: Set<String> = emptySet()
)
