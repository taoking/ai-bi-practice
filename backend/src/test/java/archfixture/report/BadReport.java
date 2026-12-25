package archfixture.report;

import archfixture.datasource.DatasourceService;

/** Violates: report uses the datasource module instead of going through query and dataset.api. */
public class BadReport {
    DatasourceService datasources;
}
