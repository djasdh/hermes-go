package io.github.djasdh.hermes_go.diagnostics

import org.junit.Assert.*
import org.junit.Test

class TokenRedactorTest {
    @Test fun launchTokensDoNotHideCountsOrPaginationCursors() {
        val readable = "max_token=1024 prompt_token=5 next_token=page-cursor-123 maxOutputToken=1024 nextPageToken=page-cursor-123"
        assertEquals(readable, TokenRedactor.redact(readable))
        assertEquals("$readable token=••• access_token=••• GITHUB_TOKEN=•••",
            TokenRedactor.redact("$readable token=7 access_token=42 GITHUB_TOKEN=synthetic"))
    }

    @Test fun unknownCredentialNamesStayMaskedInLiveLogs() {
        for (name in listOf("VERCEL_TOKEN", "DISCORD_TOKEN", "TELEGRAM_TOKEN", "PYPI_TOKEN",
            "CODECOV_TOKEN", "CSRF_TOKEN", "client_token", "clientToken", "oauth_token",
            "x_auth_token", "gh_token", "bot_token", "ADMIN_TOKEN", "max_access_token")) {
            for (value in listOf("synthetic-value", "x", "7", "123:synthetic+value/x==")) {
                assertEquals(name, "$name=•••", TokenRedactor.redact("$name=$value"))
            }
        }
    }

    @Test fun repeatedTokenQualifiersAtTheLogLineLimit() {
        val count = "min".repeat(664) + "token=xy"
        assertEquals(2000, count.length)
        assertEquals(count, TokenRedactor.redact(count))
        assertEquals(count, LogRedactor.redact(count))
        val credential = "min".repeat(660) + "access_token=xy"
        val expected = credential.substringBefore('=') + "=•••"
        assertEquals(expected, TokenRedactor.redact(credential))
        assertEquals(expected, LogRedactor.redact(credential))
    }
}
