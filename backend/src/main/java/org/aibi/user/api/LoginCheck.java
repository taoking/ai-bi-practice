package org.aibi.user.api;

import java.util.Objects;

/**
 * Result of {@link UserDirectory#checkLogin} (PRD US-02).
 *
 * <p>The user in {@link BadCredentials} and {@link Disabled} is only for the audit log (CR-005 §3.3). It must not
 * reach the client, the application log or the timing of the response: that would tell whether a username exists
 * (US-04). The one exception in the application log is the ID, never the username, as {@code targetId} of
 * {@code audit.write_failed} (架构 §2.10).
 */
public sealed interface LoginCheck {

    /**
     * Unknown username or wrong password, without saying which. Equal only to a result without a user: match results by
     * type ({@link BadCredentials}), never compare them with this constant.
     */
    LoginCheck BAD_CREDENTIALS = new BadCredentials(null);

    /**
     * Right password, but the account is disabled; without the user. Equal only to a result without a user: match
     * results by type ({@link Disabled}), never compare them with this constant.
     */
    LoginCheck DISABLED = new Disabled(null);

    /**
     * Username and password are right and the account is enabled.
     *
     * @param sessionEpoch {@code app_user.session_epoch} read in the same lookup as the password hash; the
     *                     session must store this value, never one read later (架构 §2.5.2 login step 5)
     */
    record Accepted(UserProfile user, long sessionEpoch) implements LoginCheck {

        public Accepted {
            Objects.requireNonNull(user, "user");
        }
    }

    /**
     * Unknown username or wrong password; callers must answer both the same way.
     *
     * @param user the user the username belongs to, {@code null} when there is none; for the audit log only
     */
    record BadCredentials(UserProfile user) implements LoginCheck {
    }

    /**
     * Right password, but the account is disabled.
     *
     * @param user the disabled user; for the audit log only, {@code null} only in {@link LoginCheck#DISABLED}
     */
    record Disabled(UserProfile user) implements LoginCheck {
    }
}
