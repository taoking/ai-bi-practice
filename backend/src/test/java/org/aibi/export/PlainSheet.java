package org.aibi.export;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.aibi.common.type.DataType;

/**
 * A sheet without styles and print setup, whose file was recorded in {@code src/test/resources/export/plain} with the
 * exporter of {@code e045b8f}, before those existed. Only uses what that version had, so it can be recorded again.
 */
final class PlainSheet {

    private PlainSheet() {
    }

    static TabularSheet create() {
        TabularCellStyle grouped = new TabularCellStyle(DataType.DECIMAL, null, TabularNumberFormat.decimal(2, true),
                TabularAlign.CENTER);
        List<TabularCell> cells = List.of(
                new TabularCell(1, 1, "标题", new TabularCellStyle(DataType.STRING, null, null, TabularAlign.CENTER)),
                new TabularCell(2, 1, "=1+1", TabularCellStyle.DEFAULT_STRING),
                new TabularCell(2, 2, new BigDecimal("1234.5"), grouped),
                new TabularCell(2, 3, new BigDecimal("1234567890123456789"), TabularCellStyle.DEFAULT_DECIMAL),
                new TabularCell(2, 4, new BigDecimal("1234567890123.4567"), TabularCellStyle.DEFAULT_DECIMAL),
                new TabularCell(4, 1, LocalDate.of(1899, 12, 31), TabularCellStyle.DEFAULT_DATE),
                new TabularCell(4, 2, LocalDate.of(2026, 6, 1), TabularCellStyle.DEFAULT_DATE),
                new TabularCell(4, 3, LocalDateTime.of(2026, 6, 1, 8, 30), TabularCellStyle.DEFAULT_DATETIME),
                new TabularCell(4, 4, true, TabularCellStyle.DEFAULT_BOOLEAN),
                new TabularCell(5, 1, "a\u0001b", TabularCellStyle.DEFAULT_STRING),
                new TabularCell(5, 2, null, grouped));
        return new TabularSheet("月报", 6, 4, Arrays.asList(120, null, 80, 200), cells,
                List.of(TabularMerge.ofSpan(1, 1, 1, 4), TabularMerge.ofSpan(5, 3, 2, 2)),
                List.of("取数时间：2026-06-15 15:00:00", "-说明"));
    }

    /** Every part of an {@code .xlsx} by name, except the properties with the time of writing. */
    static Map<String, String> parts(byte[] xlsx) throws IOException {
        Map<String, String> parts = new TreeMap<>();
        Path file = Files.createTempFile("export", ".xlsx");
        try {
            Files.write(file, xlsx);
            try (ZipFile zip = new ZipFile(file.toFile())) {
                for (ZipEntry entry : Collections.list(zip.entries())) {
                    if (!entry.getName().equals("docProps/core.xml")) {
                        parts.put(entry.getName(),
                                new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }
        } finally {
            Files.delete(file);
        }
        return parts;
    }
}
