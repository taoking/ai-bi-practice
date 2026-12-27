package org.aibi.chart.api;

/** The row count is the query's (combinations for pivots), the column count the file's. */
public record ChartFile(byte[] content, int rowCount, int columnCount, String contentDisposition) {

    public static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
}
