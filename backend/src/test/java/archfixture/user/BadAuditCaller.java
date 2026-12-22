package archfixture.user;

import archfixture.audit.GoodAudit;

/** Violates: a module uses the audit module instead of common.audit. */
public class BadAuditCaller {
    GoodAudit audit;
}
