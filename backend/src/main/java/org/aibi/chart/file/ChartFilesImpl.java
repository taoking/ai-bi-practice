package org.aibi.chart.file;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.Semaphore;

import org.aibi.chart.api.ChartFile;
import org.aibi.chart.api.ChartFiles;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.export.DownloadName;
import org.aibi.export.ExcelExporter;
import org.aibi.export.TabularSheet;
import org.aibi.query.result.QueryResult;
import org.springframework.stereotype.Component;

@Component
final class ChartFilesImpl implements ChartFiles {

    private final Semaphore writers = new Semaphore(2, true);
    private final ExcelExporter exporter;
    private final ServerTimeZone zone;

    ChartFilesImpl(ExcelExporter exporter, ServerTimeZone zone) {
        this.exporter = exporter;
        this.zone = zone;
    }

    @Override
    public ChartFile write(ChartSnapshot chart, QueryResult result, Instant fetchedAt, List<String> notes) {
        writers.acquireUninterruptibly();
        try {
            TabularSheet sheet = ChartTable.sheet(chart, result, fetchedAt.atZone(zone.zone()), notes);
            return new ChartFile(exporter.exportXlsx(sheet), result.rowCount(), sheet.columnCount(),
                    DownloadName.contentDisposition(chart.name()));
        } finally {
            writers.release();
        }
    }
}
