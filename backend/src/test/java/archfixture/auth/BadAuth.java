package archfixture.auth;

import archfixture.user.UserEntity;

/** Violates: auth uses user internals. */
public class BadAuth {
    UserEntity user;
}
