package dev.beacon.core.chat

import java.net.URI

/**
 * The web client's webpage attachment input accepts one or more absolute
 * HTTP(S) URLs, one per line. Keep this small and platform-independent so the
 * validation can be covered by ordinary JVM tests.
 *
 * Proof: src/lib/components/chat/MessageInput/AttachWebpageModal.svelte:20-35
 * and src/lib/utils/index.ts:1049-1059 in the open-webui clone.
 */
object WebpageUrls {
    fun isValidHttpUrl(value: String): Boolean {
        val candidate = value.trim()
        if (candidate.isEmpty()) return false
        return runCatching {
            val uri = URI(candidate)
            val http = uri.scheme.equals("http", ignoreCase = true) ||
                uri.scheme.equals("https", ignoreCase = true)
            http && !uri.rawAuthority.isNullOrBlank()
        }.getOrDefault(false)
    }

    /** Trim, discard invalid lines, and de-duplicate while preserving order. */
    fun parse(input: String): List<String> = input.lineSequence()
        .map { it.trim() }
        .filter { isValidHttpUrl(it) }
        .distinct()
        .toList()
}
