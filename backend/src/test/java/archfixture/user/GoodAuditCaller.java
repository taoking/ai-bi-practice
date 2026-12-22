package archfixture.user;

import archfixture.common.audit.AuditRecorder;

/** Allowed: business modules write the audit log through the interface in common.audit. */
public class GoodAuditCaller {
    AuditRecorder audit;
}
