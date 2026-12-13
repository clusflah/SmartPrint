package com.smartprint.app.document

/**
 * Parses human-friendly page range expressions (1-based) such as:
 * "", "all", "1-3", "1, 3, 5-8", "2-"
 * into sorted, distinct 0-based page indices.
 */
object PageRangeParser {

    fun parse(expression: String, totalPages: Int): Result<List<Int>> {
        if (totalPages <= 0) return Result.success(emptyList())
        val trimmed = expression.trim()
        if (trimmed.isEmpty() || trimmed.equals("all", ignoreCase = true) || trimmed == "全部") {
            return Result.success((0 until totalPages).toList())
        }

        val normalized = trimmed
            .replace('，', ',')
            .replace('、', ',')
            .replace('—', '-')
            .replace('–', '-')
            .replace('~', '-')

        val pages = linkedSetOf<Int>()
        val tokens = normalized.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) {
            return Result.success((0 until totalPages).toList())
        }

        for (token in tokens) {
            if ('-' in token) {
                val parts = token.split('-')
                if (parts.size != 2) {
                    return Result.failure(IllegalArgumentException("页码格式有误: \"$token\""))
                }
                val start = parts[0].trim().ifEmpty { "1" }.toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("无效起始页: \"$token\""))
                val end = parts[1].trim().ifEmpty { totalPages.toString() }.toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("无效结束页: \"$token\""))
                if (start < 1 || end < 1 || start > totalPages || end > totalPages) {
                    return Result.failure(IllegalArgumentException("页码超出范围 (1~$totalPages): \"$token\""))
                }
                val range = if (start <= end) start..end else start downTo end
                for (p in range) pages.add(p - 1)
            } else {
                val pageNum = token.toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("无效页码: \"$token\""))
                if (pageNum < 1 || pageNum > totalPages) {
                    return Result.failure(IllegalArgumentException("页码超出范围 (1~$totalPages): $pageNum"))
                }
                pages.add(pageNum - 1)
            }
        }

        return Result.success(pages.toList())
    }
}
