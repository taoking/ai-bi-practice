package archfixture;

import archfixture.report.GoodReport;

/** Violates: no class outside report may use it, not even one that belongs to no module. */
public class RootReportCaller {
    GoodReport report;
}
