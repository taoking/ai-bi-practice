package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Duration;
import java.util.List;

import org.aibi.export.SheetTooLargeException.Limit;
import org.aibi.export.SheetUnreadableException.Reason;

/** Reads with the limits of a report template and checks what comes out, and how fast. */
final class ReaderSupport {

    static final ReadLimits LIMITS = new ReadLimits(200, 50, 2000, 2000, 1000, 524_288, Duration.ofSeconds(5));
    static final Duration FAST = Duration.ofSeconds(2);

    private ReaderSupport() {
    }

    static ReadSheet read(byte[] file) {
        return new ExcelReader().read(file, LIMITS);
    }

    static ReadSheet read(XlsxFile file) {
        return read(file.build());
    }

    static SheetUnreadableException assertUnreadable(XlsxFile file, Reason reason) {
        return assertUnreadable(file.build(), reason);
    }

    static SheetUnreadableException assertUnreadable(byte[] file, Reason reason) {
        long start = System.nanoTime();
        SheetUnreadableException refused = catchThrowableOfType(SheetUnreadableException.class, () -> read(file));
        assertFast(start);
        assertThat(refused).isNotNull();
        assertThat(refused.reason()).isEqualTo(reason);
        // nothing of the parser's messages, which quote the file
        assertThat(refused).hasNoCause().hasMessage("Workbook cannot be read: " + reason);
        return refused;
    }

    /** @param row {@code null} if no position is expected */
    static void assertTooLarge(XlsxFile file, Limit limit, int max, Integer row, Integer column) {
        byte[] bytes = file.build();
        long start = System.nanoTime();
        SheetTooLargeException refused = catchThrowableOfType(SheetTooLargeException.class, () -> read(bytes));
        assertFast(start);
        assertThat(refused).isNotNull().hasNoCause();
        assertThat(List.of(refused.limit(), refused.max())).containsExactly(limit, max);
        assertThat(refused.row()).isEqualTo(row);
        assertThat(refused.column()).isEqualTo(column);
    }

    private static void assertFast(long start) {
        Duration taken = Duration.ofNanos(System.nanoTime() - start);
        if (Boolean.getBoolean("aibi.printReadTimes")) {
            String test = StackWalker.getInstance().walk(frames -> frames.map(StackWalker.StackFrame::getMethodName)
                    .filter(name -> !name.startsWith("assert") && !name.startsWith("lambda")).findFirst().orElse("?"));
            System.out.println("READ-TIME " + taken.toMillis() + " ms " + test);
        }
        assertThat(taken).isLessThan(FAST);
    }
}
