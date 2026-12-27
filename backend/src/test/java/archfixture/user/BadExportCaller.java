package archfixture.user;

import archfixture.export.GoodExport;

/** Violates: a module other than report and chart uses the export module. */
public class BadExportCaller {
    GoodExport exporter;
}
