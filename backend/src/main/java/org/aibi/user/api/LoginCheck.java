package org.aibi.user.api;

import java.util.Objects;

/** Result of {@link UserDirectory#checkLogin} (PRD US-02). */
public sealed interface LoginCheck {

    /** Unknown username or wrong password; the two are deliberately not told apart. */
    LoginCheck BAD_CREDENTIALS = new BadCredentials();

    /** Right password, but the account is disabled. */
    LoginCheck DISABLED = new Disabled();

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

    record BadCredentials() implements LoginCheck {
    }

    record Disabled() implements LoginCheck {
    }
}
