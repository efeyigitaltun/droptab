package com.droptab.app.storage

/** Creates portable, single-component file names and resolves destination collisions. */
class FilenameSanitizer(
    private val fallbackName: String = "unnamed_file",
    private val maxLength: Int = DEFAULT_MAX_LENGTH,
) {
    init {
        require(fallbackName.isNotBlank())
        require(maxLength > 0)
    }

    fun sanitize(input: String?): String {
        val lastPathComponent = input.orEmpty()
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
            .replace(Regex("[<>:\"|?*]"), "_")
            .trim()
            .trim('.')

        val safe = lastPathComponent
            .replace(Regex("\\s+"), " ")
            .takeUnless { it.isBlank() || it == "." || it == ".." }
            .orEmpty()
        val nonReserved = if (isReservedName(safe)) "_$safe" else safe
        return truncate(nonReserved.ifBlank { fallbackName })
            .ifBlank { fallbackName.take(maxLength).ifBlank { "_" } }
    }

    /** Returns a sanitized name whose destination does not already exist. */
    fun uniqueName(input: String?, destinationExists: (String) -> Boolean): String {
        val sanitized = sanitize(input)
        if (!destinationExists(sanitized)) return sanitized

        var suffix = 1L
        while (true) {
            val candidate = withSuffix(sanitized, " ($suffix)")
            if (!destinationExists(candidate)) return candidate
            check(suffix < Long.MAX_VALUE) { "Unable to resolve filename collision" }
            suffix++
        }
    }

    private fun truncate(name: String): String {
        if (name.length <= maxLength) return name
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name.take(maxLength)

        val extension = name.substring(dot)
        if (extension.length >= maxLength) return extension.takeLast(maxLength)
        val stemLength = maxLength - extension.length
        return name.substring(0, stemLength).trimEnd('.') + extension
    }

    private fun withSuffix(name: String, suffix: String): String {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0 && dot < name.lastIndex) name.substring(0, dot) else name
        val extension = if (dot > 0 && dot < name.lastIndex) name.substring(dot) else ""
        val availableStemLength = (maxLength - suffix.length - extension.length).coerceAtLeast(1)
        return stem.take(availableStemLength).trimEnd('.') + suffix + extension
    }

    private fun isReservedName(name: String): Boolean {
        val base = name.substringBefore('.').uppercase()
        return base in WINDOWS_RESERVED_NAMES
    }

    companion object {
        const val DEFAULT_MAX_LENGTH = 255
        private val WINDOWS_RESERVED_NAMES = buildSet {
            addAll(listOf("CON", "PRN", "AUX", "NUL"))
            (1..9).forEach { index ->
                add("COM$index")
                add("LPT$index")
            }
        }
    }
}
