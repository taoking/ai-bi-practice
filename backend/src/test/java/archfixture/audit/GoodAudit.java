package archfixture.audit;

import archfixture.common.audit.AuditRecorder;
import archfixture.user.api.UserDirectory;

/** Allowed: audit uses common and user.api. */
public class GoodAudit implements AuditRecorder {
    UserDirectory users;
}
