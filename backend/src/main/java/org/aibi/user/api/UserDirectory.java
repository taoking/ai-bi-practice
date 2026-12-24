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
     * Locks the users against deletion until the end of the caller's transaction and returns them by ID, in ID order
     * (架构 §2.14.5, CR-007 §6.3). IDs that could not be locked, because the user does not exist or was deleted while
     * this call waited, are missing from the map. Duplicate IDs count once.
     *
     * <p>Role changes, disabling and other updates of the users are not held up. Role and {@code enabled} are
     * returned as stored and not checked here. They are a snapshot from the start of the statement: a role change or
     * disabling that others commit while this call waits for a lock does not show. Only that the users exist, and
     * cannot be deleted before the transaction ends, is certain.
     *
     * <p>Lock all users of an operation with one call and before writing rows that reference them: the fixed order
     * is what prevents deadlocks with a concurrent delete.
     *
     * @throws org.springframework.transaction.IllegalTransactionStateException without a transaction of the caller,
     *         also for no IDs: the locks would be released before this method returns
     */
    Map<Long, LockedUser> lockForGrant(Collection<Long> ids);

    /**
     * Checks a username (case-insensitive) and password with a single lookup (架构 §2.5.2 login step 2).
     * Always runs one password hash comparison, also for unknown usernames, so the response time does not
     * tell whether a username exists. A disabled account is only reported when the password is right.
     * The user in a failed result is for the audit log only, see {@link LoginCheck}.
     */
    LoginCheck checkLogin(String username, String rawPassword);
}
