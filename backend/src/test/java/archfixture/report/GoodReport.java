package archfixture.report;

import archfixture.export.GoodExport;
import archfixture.query.QueryService;
import archfixture.user.api.UserDirectory;

/** Allowed: report uses user.api, the public part of query and export. */
public class GoodReport {
    UserDirectory users;
    QueryService queries;
    GoodExport exporter;
}
