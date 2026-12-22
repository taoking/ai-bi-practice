package archfixture.audit;

import archfixture.user.UserEntity;

/** Violates: audit uses user internals. */
public class BadAudit {
    UserEntity user;
}
