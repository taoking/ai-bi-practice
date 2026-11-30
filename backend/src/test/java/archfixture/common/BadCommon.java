package archfixture.common;

import archfixture.user.UserEntity;

/** Violates: common depends on a business module. */
public class BadCommon {
    UserEntity user;
}
