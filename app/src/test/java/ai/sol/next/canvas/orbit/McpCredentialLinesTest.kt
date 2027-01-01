// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import org.junit.Assert.assertEquals
import org.junit.Test

class McpCredentialLinesTest {
    @Test
    fun `environment and header values stay hidden through additional delimiters`() {
        assertEquals(
            "GITHUB_PERSONAL_ACCESS_TOKEN=•••••\nAuthorization:••••••••••\nX-Api-Key=•••",
            maskMcpCredentialLines("GITHUB_PERSONAL_ACCESS_TOKEN=a=b:c\nAuthorization: Bearer ab\nX-Api-Key=x:y"),
        )
    }

    @Test
    fun `padding and accidental pasted prose cannot reveal a key`() {
        for (token in listOf("abcdef==", "abc4d=", "Bearer demo:redacted", "not a key=value")) {
            assertEquals("•".repeat(token.length), maskMcpCredentialLines(token))
        }
    }

    @Test
    fun `bare paste and unicode preserve every selection offset and line break`() {
        val draft = "bare\r\n\rKEY=🔐字\nEMPTY=\n"
        val masked = maskMcpCredentialLines(draft)
        assertEquals(draft.length, masked.length)
        assertEquals("••••\r\n\rKEY=•••\n••••••\n", masked)
        assertEquals("", maskMcpCredentialLines(""))
    }
}
