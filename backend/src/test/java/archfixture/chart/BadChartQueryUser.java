package archfixture.chart;

import archfixture.query.plan.SqlSmuggler;

/** Violates: chart uses a non-public part of query. */
public class BadChartQueryUser {
    SqlSmuggler smuggler;
}
