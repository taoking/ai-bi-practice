package archfixture.report;

import archfixture.query.QueryService;
import archfixture.user.api.UserDirectory;

/** Allowed: report uses user.api and the public part of query. */
public class GoodReport {
    UserDirectory users;
    QueryService queries;
}
