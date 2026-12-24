package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.aibi.common.security.Role;
import org.aibi.user.api.LoginCheck;
import org.aibi.user.api.UserProfile;
import org.junit.jupiter.api.Test;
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
    private final UserQueries queries = mock(UserQueries.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);

    @ParameterizedTest
    @ValueSource(strings = {"ADMİN", "admın", "ａdmin", "ad min", "ad", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "admin\u0000"})
    void nonUsernameInputIsAnUnknownUserWithoutLookup(String username) {
        when(passwords.encode(anyString())).thenReturn("{bcrypt}unknown");
        when(passwords.matches(anyString(), anyString())).thenReturn(true);
        DefaultUserDirectory directory = new DefaultUserDirectory(users, queries, passwords);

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
        DefaultUserDirectory directory = new DefaultUserDirectory(users, queries, passwords);

        assertThat(directory.checkLogin(username, "Admin-pass-1")).isInstanceOfSatisfying(LoginCheck.Accepted.class,
                accepted -> assertThat(accepted.sessionEpoch()).isEqualTo(2));
    }

    @Test
    void acceptsMatchingPasswordAtUtf8ByteLimit() {
        String password = "密".repeat(22) + "Abc123";
        when(users.findByUsernameIgnoreCase("admin")).thenReturn(Optional.of(new User(1L, "admin", "Admin",
                Role.ADMIN, true, "{bcrypt}admin", null, 2, 0L, null, null)));
        when(passwords.matches(password, "{bcrypt}admin")).thenReturn(true);
        DefaultUserDirectory directory = new DefaultUserDirectory(users, queries, passwords);

        assertThat(directory.checkLogin("admin", password)).isInstanceOf(LoginCheck.Accepted.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "disabled", "unknown"})
    void overByteLimitAlwaysFailsAfterOneComparison(String username) {
        if (!username.equals("unknown")) {
            when(users.findByUsernameIgnoreCase(username)).thenReturn(Optional.of(new User(1L, username, "User",
                    Role.ADMIN, username.equals("active"), "{bcrypt}user", null, 2, 0L, null, null)));
        }
        when(passwords.encode(anyString())).thenReturn("{bcrypt}unknown");
        when(passwords.matches(anyString(), anyString())).thenReturn(true);
        DefaultUserDirectory directory = new DefaultUserDirectory(users, queries, passwords);

        // The user is for the audit log only; the result is the same kind for all three.
        assertThat(directory.checkLogin(username, "密".repeat(22) + "Abc1234")).isEqualTo(username.equals("unknown")
                ? LoginCheck.BAD_CREDENTIALS
                : new LoginCheck.BadCredentials(new UserProfile(1, username, "User", Role.ADMIN)));
        verify(passwords, times(1)).matches(anyString(), anyString());
    }

    /** CR-005 §3.3: a failed login says which user it was for, as stored, and nothing when there is none. */
    @Test
    void failedLoginCarriesTheKnownUserForTheAuditLog() {
        when(passwords.encode(anyString())).thenReturn("{bcrypt}unknown");
        when(passwords.matches("Right-pass-1", "{bcrypt}hash")).thenReturn(true);
        when(users.findByUsernameIgnoreCase("ALICE")).thenReturn(Optional.of(new User(3L, "alice", "Alice",
                Role.EDITOR, true, "{bcrypt}hash", null, 2, 0L, null, null)));
        when(users.findByUsernameIgnoreCase("bob")).thenReturn(Optional.of(new User(4L, "bob", "Bob",
                Role.VIEWER, false, "{bcrypt}hash", null, 2, 0L, null, null)));
        DefaultUserDirectory directory = new DefaultUserDirectory(users, queries, passwords);
        UserProfile alice = new UserProfile(3, "alice", "Alice", Role.EDITOR);
        UserProfile bob = new UserProfile(4, "bob", "Bob", Role.VIEWER);

        assertThat(directory.checkLogin("ALICE", "Wrong-pass-1")).isEqualTo(new LoginCheck.BadCredentials(alice));
        assertThat(directory.checkLogin("bob", "Wrong-pass-1")).isEqualTo(new LoginCheck.BadCredentials(bob));
        assertThat(directory.checkLogin("bob", "Right-pass-1")).isEqualTo(new LoginCheck.Disabled(bob));
        assertThat(directory.checkLogin("nobody", "Right-pass-1")).isEqualTo(LoginCheck.BAD_CREDENTIALS);
        assertThat(((LoginCheck.BadCredentials) LoginCheck.BAD_CREDENTIALS).user()).isNull();
    }

    /** PR #80 review: display names come from a two-column query, the aggregate (with password_hash) is not read. */
    @Test
    void displayNamesDoNotLoadTheAggregate() {
        when(queries.displayNames(List.of(1L, 2L))).thenReturn(Map.of(1L, "Admin"));
        DefaultUserDirectory directory = new DefaultUserDirectory(users, queries, passwords);

        assertThat(directory.findDisplayNames(List.of(1L, 2L))).containsExactly(Map.entry(1L, "Admin"));
        verify(users, never()).findAllById(any());
        verify(users, never()).findById(any());
    }

    @Test
    void noIdsNoQuery() {
        DefaultUserDirectory directory = new DefaultUserDirectory(users, queries, passwords);

        assertThat(directory.findDisplayNames(List.of())).isEmpty();
        assertThat(directory.lockForGrant(List.of())).isEmpty();
        verifyNoInteractions(queries, users);
    }
}
