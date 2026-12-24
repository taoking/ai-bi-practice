package org.aibi.user;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.aibi.user.api.AuthInfo;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.LoginCheck;
import org.aibi.user.api.UserDirectory;
import org.aibi.user.api.UserProfile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link UserDirectory} backed by {@code app_user}. */
@Service
class DefaultUserDirectory implements UserDirectory {

    private final UserRepository users;
    private final UserQueries queries;
    private final PasswordEncoder passwords;
    /**
     * Compared against when the username does not exist, so an unknown username costs one BCrypt check like a
     * known one (架构 §2.5.2 login step 2). Hash of a random value: no password matches it.
     */
    private final String unknownUserHash;

    DefaultUserDirectory(UserRepository users, UserQueries queries, PasswordEncoder passwords) {
        this.users = users;
        this.queries = queries;
        this.passwords = passwords;
        this.unknownUserHash = passwords.encode(UUID.randomUUID().toString());
    }

    @Override
    public Optional<AuthInfo> findAuthInfo(long id) {
        return users.findById(id).map(u -> new AuthInfo(u.id(), u.role(), u.enabled(), u.sessionEpoch()));
    }

    @Override
    public Optional<UserProfile> findProfile(long id) {
        return users.findById(id).map(DefaultUserDirectory::profile);
    }

    @Override
    public Map<Long, String> findDisplayNames(Collection<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        // Two columns only: the whole aggregate would read password_hash just to show a name.
        return queries.displayNames(ids);
    }

    /** MANDATORY: in a transaction of its own the locks would be gone as soon as this returns. */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<Long, LockedUser> lockForGrant(Collection<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return queries.lockForGrant(ids);
    }

    @Override
    public LoginCheck checkLogin(String username, String rawPassword) {
        // Only names of the US-05 form (ASCII) can exist. Anything else is an unknown username without a lookup:
        // PostgreSQL's lower() folds some non-ASCII letters to ASCII (lower('ADMİN') = 'admin'), so querying it
        // would let one account be tried under many spellings that the rate limit counts separately.
        Optional<User> found = username != null && User.USERNAME.matcher(username).matches()
                ? users.findByUsernameIgnoreCase(username)
                : Optional.empty();
        // Keep one comparison even when the input is outside BCrypt's supported range.
        if (PasswordPolicy.exceedsByteLimit(rawPassword)) {
            passwords.matches("dummy", unknownUserHash);
            return badCredentials(found);
        }
        boolean matches = passwords.matches(rawPassword, found.map(User::passwordHash).orElse(unknownUserHash));
        if (found.isEmpty() || !matches) {
            return badCredentials(found);
        }
        User user = found.get();
        if (!user.enabled()) {
            return new LoginCheck.Disabled(profile(user));
        }
        return new LoginCheck.Accepted(profile(user), user.sessionEpoch());
    }

    private static LoginCheck badCredentials(Optional<User> found) {
        return new LoginCheck.BadCredentials(found.map(DefaultUserDirectory::profile).orElse(null));
    }

    private static UserProfile profile(User user) {
        return new UserProfile(user.id(), user.username(), user.displayName(), user.role());
    }
}
