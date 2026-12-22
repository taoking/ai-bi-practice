package org.aibi.user.api;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/**
 * What other modules may ask the user module (架构 §2.2, §2.3). Password hashes never leave the user module.
 */
public interface UserDirectory {

    /**
     * The fields the session check needs, by primary key (ADR-004 rule 7, 架构 §2.5.2 step 3).
     * Empty when the user does not exist.
     */
    Optional<AuthInfo> findAuthInfo(long id);

    /** The public profile of a user ({@code GET /api/auth/me}); empty when the user does not exist. */
    Optional<UserProfile> findProfile(long id);

    /**
     * Display names by user ID, for {@code ownerName} in lists and details (PRD §2.8, ADR-005 rule 10): one query
     * per call, so a list page costs two queries. IDs without a user are missing from the map.
     */
    Map<Long, String> findDisplayNames(Collection<Long> ids);

    /**
     * Checks a username (case-insensitive) and password with a single lookup (架构 §2.5.2 login step 2).
     * Always runs one password hash comparison, also for unknown usernames, so the response time does not
     * tell whether a username exists. A disabled account is only reported when the password is right.
     * The user in a failed result is for the audit log only, see {@link LoginCheck}.
     */
    LoginCheck checkLogin(String username, String rawPassword);
}
