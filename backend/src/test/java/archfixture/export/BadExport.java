package archfixture.export;

import archfixture.user.api.UserDirectory;

/** Violates: export depends on a business module instead of common only. */
public class BadExport {
    UserDirectory users;
}
