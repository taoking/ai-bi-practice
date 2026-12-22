package archfixture;

import archfixture.audit.GoodAudit;

/** Violates: no class outside audit may use it, not even one that belongs to no module. */
public class RootAuditCaller {
    GoodAudit audit;
}
