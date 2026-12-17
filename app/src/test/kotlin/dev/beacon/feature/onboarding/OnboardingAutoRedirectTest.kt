package dev.beacon.feature.onboarding

import dev.beacon.core.api.dto.AppConfig
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phase 3 C — the SSO-only auto-redirect parity rule
 * (auth/+page.svelte:234-246): the single provider key is returned ONLY when
 * the deployment is unambiguously SSO-only — auto_redirect on, exactly one
 * provider, auth enabled, the login form EXPLICITLY false, no LDAP, no
 * trusted-header, not mid-onboarding. Anything else → null (render buttons).
 * Decoded from wire-shaped fixtures, like the rest of the protocol tests.
 */
class OnboardingAutoRedirectTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun decode(oauth: String, features: String = "", extra: String = ""): AppConfig =
        json.decodeFromString(
            """{"status": true, "oauth": $oauth, "features": {$features}$extra}""",
        )

    @Test
    fun singleProviderSsoOnly_autoRedirects() {
        val config = decode(
            """{"providers": {"google": "Google"}, "auto_redirect": true}""",
            features = """"auth": true, "enable_login_form": false, "enable_ldap": false, "auth_trusted_header": false""",
        )
        assertEquals("google", OnboardingViewModel.autoRedirectProvider(config))
    }

    @Test
    fun twoProviders_renderButtons() {
        val config = decode(
            """{"providers": {"google": "Google", "github": "GitHub"}, "auto_redirect": true}""",
            features = """"auth": true, "enable_login_form": false""",
        )
        assertNull(OnboardingViewModel.autoRedirectProvider(config))
    }

    @Test
    fun autoRedirectOff_renderButtons() {
        val config = decode(
            """{"providers": {"google": "Google"}, "auto_redirect": false}""",
            features = """"auth": true, "enable_login_form": false""",
        )
        assertNull(OnboardingViewModel.autoRedirectProvider(config))
    }

    @Test
    fun LoginFormVisible_renderButtons() {
        // The form may be visible (true) OR its key absent (null) — the rule
        // demands an EXPLICIT false, matching the web's === false check.
        val visible = decode(
            """{"providers": {"google": "Google"}, "auto_redirect": true}""",
            features = """"auth": true, "enable_login_form": true""",
        )
        assertNull(OnboardingViewModel.autoRedirectProvider(visible))

        val absent = decode(
            """{"providers": {"google": "Google"}, "auto_redirect": true}""",
            features = """"auth": true""",
        )
        assertNull(OnboardingViewModel.autoRedirectProvider(absent))
    }

    @Test
    fun ldapOrTrustedHeader_renderButtons() {
        val ldap = decode(
            """{"providers": {"google": "Google"}, "auto_redirect": true}""",
            features = """"auth": true, "enable_login_form": false, "enable_ldap": true""",
        )
        assertNull(OnboardingViewModel.autoRedirectProvider(ldap))

        val trusted = decode(
            """{"providers": {"google": "Google"}, "auto_redirect": true}""",
            features = """"auth": true, "enable_login_form": false, "auth_trusted_header": true""",
        )
        assertNull(OnboardingViewModel.autoRedirectProvider(trusted))
    }

    @Test
    fun onboardingFlag_renderButtons() {
        val config = decode(
            """{"providers": {"google": "Google"}, "auto_redirect": true}""",
            features = """"auth": true, "enable_login_form": false""",
            extra = """, "onboarding": true""",
        )
        assertNull(OnboardingViewModel.autoRedirectProvider(config))
    }

    @Test
    fun authDisabled_renderButtons() {
        val config = decode(
            """{"providers": {"google": "Google"}, "auto_redirect": true}""",
            features = """"auth": false, "enable_login_form": false""",
        )
        assertNull(OnboardingViewModel.autoRedirectProvider(config))
    }

    @Test
    fun noOauthBlock_renderButtons() {
        val config = json.decodeFromString<AppConfig>("""{"status": true, "features": {"auth": true}}""")
        assertNull(OnboardingViewModel.autoRedirectProvider(config))
    }
}