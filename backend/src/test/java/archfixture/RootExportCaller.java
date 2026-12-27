package archfixture;

import archfixture.export.GoodExport;

/** Violates: no class outside report, chart and export may use export, not even one in the root package. */
public class RootExportCaller {
    GoodExport exporter;
}
