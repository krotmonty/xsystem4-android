package io.github.kichikuou.xsystem4.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OAuthPkceMathTest {

    @Test
    fun s256ChallengeMatchesRfc7636Vector() {
        // RFC 7636 Appendix B test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, OAuthPkceMath.computeCodeChallengeS256(verifier))
    }

    @Test
    fun generatedVerifierAndStateAreUrlSafeAndSufficientlyLong() {
        val verifier = OAuthPkceMath.generateCodeVerifier()
        val state = OAuthPkceMath.generateState()
        assertTrue(verifier.length in 43..128)
        assertTrue(state.length >= 32)
        assertFalse(verifier.contains("="))
        assertFalse(verifier.contains("+"))
        assertFalse(verifier.contains("/"))
    }

    @Test
    fun parseInstalledClientJsonExtractsIdAndSecretWithoutSecretsInRepo() {
        val sample = """
            {
              "installed": {
                "client_id": "123456-fake.apps.googleusercontent.com",
                "client_secret": "GOCSPX-fake-secret-value",
                "auth_uri": "https://accounts.google.com/o/oauth2/auth",
                "token_uri": "https://oauth2.googleapis.com/token",
                "redirect_uris": ["http://localhost"]
              }
            }
        """.trimIndent()
        val parsed = OAuthPkceMath.parseClientConfigJson(sample)
        assertNotNull(parsed)
        assertEquals("123456-fake.apps.googleusercontent.com", parsed!!.clientId)
        assertEquals("GOCSPX-fake-secret-value", parsed.clientSecret)
    }

    @Test
    fun parseLoopbackRequestExtractsCodeAndState() {
        val reqLine = "GET /callback?state=abc123&code=4%2F0AQlEd8_sample&scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive HTTP/1.1"
        val result = OAuthPkceMath.parseLoopbackCallbackRequest(reqLine)
        assertNotNull(result)
        assertEquals("abc123", result!!.state)
        assertEquals("4/0AQlEd8_sample", result.code)
        assertNull(result.error)

        val errLine = "GET /callback?error=access_denied&state=abc123 HTTP/1.1"
        val errResult = OAuthPkceMath.parseLoopbackCallbackRequest(errLine)
        assertNotNull(errResult)
        assertEquals("access_denied", errResult!!.error)
        assertNull(errResult.code)
    }

    @Test
    fun buildAuthUrlContainsPkceAndLoopbackRedirect() {
        val url = OAuthPkceMath.buildAuthorizeUrl(
            clientId = "cid-test",
            redirectUri = "http://127.0.0.1:43210/callback",
            codeChallenge = "chal123",
            state = "st456"
        )
        assertTrue(url.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        assertTrue(url.contains("client_id=cid-test"))
        assertTrue(url.contains("code_challenge=chal123"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("state=st456"))
        assertTrue(url.contains("access_type=offline"))
        assertTrue(url.contains("prompt=consent"))
    }

    @Test
    fun parseClientConfigJsonRejectsNonGoogleOrHttpEndpoints() {
        val evil = """
            {
              "installed": {
                "client_id": "cid",
                "client_secret": "sec",
                "auth_uri": "https://evil.example.com/auth",
                "token_uri": "https://oauth2.googleapis.com/token"
              }
            }
        """.trimIndent()
        assertNull(OAuthPkceMath.parseClientConfigJson(evil))

        val insecure = """
            {
              "installed": {
                "client_id": "cid",
                "auth_uri": "http://accounts.google.com/o/oauth2/auth",
                "token_uri": "https://oauth2.googleapis.com/token"
              }
            }
        """.trimIndent()
        assertNull(OAuthPkceMath.parseClientConfigJson(insecure))
    }

    @Test
    fun escapeHtmlNeutralizesScriptTags() {
        assertEquals("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;", OAuthPkceMath.escapeHtml("<script>alert('x')</script>"))
    }
}
