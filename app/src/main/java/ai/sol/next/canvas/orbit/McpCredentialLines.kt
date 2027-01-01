// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

/** Keep names, separators and line breaks at their original UTF-16 offsets for the IME. */
internal fun maskMcpCredentialLines(text: String): String {
    val masked = CharArray(text.length) { '•' }
    var start = 0
    var inValue = false
    var nameValid = true
    for ((index, char) in text.withIndex()) {
        when {
            char == '\r' || char == '\n' -> {
                masked[index] = char
                start = index + 1
                inValue = false
                nameValid = true
            }
            !inValue && (char == '=' || char == ':') -> {
                // An entire pasted bearer string or a base64 token ending in
                // padding must not be revealed as a variable name.
                val next = text.getOrNull(index + 1)
                if (nameValid && index > start && next != null && next != '=' && next != '\r' && next != '\n') {
                    for (i in start..index) masked[i] = text[i]
                }
                inValue = true
            }
            !inValue && char !in 'A'..'Z' && char !in 'a'..'z' && char !in '0'..'9' &&
                char != '_' && char != '-' -> nameValid = false
        }
    }
    return masked.concatToString()
}
