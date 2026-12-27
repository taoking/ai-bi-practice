package archfixture.dashboard;

import archfixture.export.GoodExport;

/** Violates: a dashboard exports its charts through chart.api, not with the export module itself. */
public class BadExportCaller {
    GoodExport exporter;
}
