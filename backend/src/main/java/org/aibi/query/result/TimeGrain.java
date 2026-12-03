package org.aibi.query.result;

/** Time grain of a dimension, same values as {@code TimeGrain} in openapi.yaml (US-23). Weeks start on Monday. */
public enum TimeGrain {
    DAY, WEEK, MONTH, QUARTER, YEAR
}
