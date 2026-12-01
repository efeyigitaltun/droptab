package com.droptab.app.storage

/** Validates and sanitizes user-selected relative folder paths without allowing traversal. */
object RelativePathSanitizer {
    /** Returns a safe relative directory path, or null for absolute/traversal/control paths. */
    fun sanitizeDirectoryPath(path: String?): String? {
        if (path.isNullOrBlank()) return ""
        if (path.any(Char::isISOControl)) return null
        val normalized = path.replace('\\', '/')
        if (normalized.startsWith('/') || normalized.startsWith("//") ||
            Regex("^[A-Za-z]:").containsMatchIn(normalized)
        ) return null

        val components = normalized.split('/').filter(String::isNotEmpty)
        if (components.any { it == "." || it == ".." }) return null
        val sanitizer = FilenameSanitizer()
        return components
            .map(sanitizer::sanitize)
            .filter(String::isNotBlank)
            .joinToString("/")
    }

    /** `relativeFilePath` includes the leaf file name; this returns only its parent folders. */
    fun sanitizeParentPath(relativeFilePath: String): String? {
        if (relativeFilePath.isBlank() || relativeFilePath.any(Char::isISOControl)) return null
        val normalized = relativeFilePath.replace('\\', '/')
        val components = normalized.split('/')
        if (components.any { it == "." || it == ".." }) return null
        if (normalized.startsWith('/') || Regex("^[A-Za-z]:").containsMatchIn(normalized)) return null
        val parents = components.dropLast(1).filter(String::isNotEmpty)
        return sanitizeDirectoryPath(parents.joinToString("/"))
    }
}
