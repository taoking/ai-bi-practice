package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.aibi.common.security.Role;
import org.aibi.user.api.LoginCheck;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * PR #63 review: only US-05 usernames (ASCII) are looked up. PostgreSQL's {@code lower('ADMİN')} is
 * {@code 'admin'} while Java keys it as {@code admi̇n}, so looking such names up would let one account be tried
 * under spellings the rate limit counts separately. They are unknown usernames: no query, same BCrypt cost.
 */
class DefaultUserDirectoryTest {

    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);

    @ParameterizedTest
    @ValueSource(strings = {"ADMİN", "admın", "ａdmin", "ad min", "ad", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "admin\u0000"})
    void nonUsernameInputIsAnUnknownUserWithoutLookup(String username) {
        when(passwords.encode(anyString())).thenReturn("{bcrypt}unknown");
        when(passwords.matches(anyString(), anyString())).thenReturn(true);
        DefaultUserDirectory directory = new DefaultUserDirectory(users, passwords);

        LoginCheck check = directory.checkLogin(username, "Admin-pass-1");

        assertThat(check).isEqualTo(LoginCheck.BAD_CREDENTIALS);
        verify(users, never()).findByUsernameIgnoreCase(anyString());
        // Still one hash comparison, like a real lookup.
        verify(passwords, times(1)).matches("Admin-pass-1", "{bcrypt}unknown");
    }

    @ParameterizedTest
    @ValueSource(strings = {"admin", "ADMIN", "Admin"})
    void asciiSpellingsAreLookedUp(String username) {
        when(passwords.encode(anyString())).thenReturn("{bcrypt}unknown");
        when(passwords.matches("Admin-pass-1", "{bcrypt}admin")).thenReturn(true);
        when(users.findByUsernameIgnoreCase(username)).thenReturn(Optional.of(new User(1L, "admin", "Admin",
                Role.ADMIN, true, "{bcrypt}admin", null, 2, 0L, null, null)));
        DefaultUserDirectory directory = new DefaultUserDirectory(users, passwords);

        assertThat(directory.checkLogin(username, "Admin-pass-1")).isInstanceOfSatisfying(LoginCheck.Accepted.class,
                accepted -> assertThat(accepted.sessionEpoch()).isEqualTo(2));
    }
}
