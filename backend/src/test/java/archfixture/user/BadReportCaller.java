package archfixture.user;

import archfixture.report.GoodReport;

/** Violates: a module uses the report module. */
public class BadReportCaller {
    GoodReport report;
}
