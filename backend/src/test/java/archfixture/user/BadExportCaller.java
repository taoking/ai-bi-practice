package archfixture.user;

import archfixture.export.GoodExport;

/** Violates: a module other than report uses the export module. */
public class BadExportCaller {
    GoodExport exporter;
}
