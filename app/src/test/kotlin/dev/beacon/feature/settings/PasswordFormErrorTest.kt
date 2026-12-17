package dev.beacon.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B12 password-form validation (pure). The new password must be present and
 * match the confirmation; the CURRENT password is verified server-side
 * (auths.py:340-346), not here.
 */
class PasswordFormErrorTest {

    @Test
    fun `a blank new password is rejected`() {
        assertEquals("Enter a new password.", passwordFormError("", "secret"))
        assertEquals("Enter a new password.", passwordFormError("   ", "secret"))
    }

    @Test
    fun `a mismatched confirmation is rejected`() {
        assertEquals("The passwords don't match.", passwordFormError("secret", "secrat"))
    }

    @Test
    fun `a matching non-blank pair is submittable`() {
        assertNull(passwordFormError("secret", "secret"))
    }
}