// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.github

// Legacy device credentials have no provable owner. Never silently grant them
// to the first account to sign in after an upgrade.
internal fun canRestoreGitHubLink(storedOwner: String?, currentOwner: String, mobile: Boolean): Boolean =
    if (currentOwner.isBlank()) !mobile && storedOwner.isNullOrEmpty()
    else storedOwner == currentOwner

// Bound both the masked editor and the request header. Never silently truncate a credential.
internal const val GITHUB_TOKEN_INPUT_LIMIT = 1024

/** The models editor accepts a copied Bearer header. Only untouched empty input can reuse a saved key. */
internal fun gitHubModelTokenOrNull(raw: CharSequence): String? {
    if (raw.isEmpty()) return ""
    if (raw.length > GITHUB_TOKEN_INPUT_LIMIT) return null
    val pasted = raw.toString().trim()
    val token = if (pasted.startsWith("Bearer ", ignoreCase = true)) pasted.substring(7).trim() else pasted
    val unquoted = when {
        token.length < 2 -> token
        token.first() == token.last() && token.first() in "\"'" -> token.substring(1, token.lastIndex)
        token.first() == '“' && token.last() == '”' -> token.substring(1, token.lastIndex)
        else -> token
    }
    return gitHubTokenOrNull(unquoted)
}

/** Keep the IME's original edit intact. Normalize only when taking a submission snapshot. */
internal fun gitHubTokenOrNull(raw: CharSequence?): String? {
    if (raw == null || raw.length !in 16..GITHUB_TOKEN_INPUT_LIMIT) return null
    val token = raw.toString().trim()
    return token.takeIf { it.length >= 16 && it.all { c -> c in '!'..'~' } }
}
