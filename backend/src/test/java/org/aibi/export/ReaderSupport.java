package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntFunction;

import org.aibi.export.SheetTooLargeException.Limit;
import org.aibi.export.SheetUnreadableException.Reason;

/** Reads with the limits of a report template and checks what comes out, and how fast. */
final class ReaderSupport {

    static final ReadLimits LIMITS = new ReadLimits(200, 50, 2000, 2000, 1000, 524_288, Duration.ofSeconds(5));
    private static final Duration FAST = Duration.ofSeconds(2);
    private static final int ATTEMPTS = 3;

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
        Throwable thrown = assertReadFast(testName(), attempt -> file, book -> catchThrowable(() -> read(book)));
        assertThat(thrown).isInstanceOf(SheetUnreadableException.class);
        SheetUnreadableException refused = (SheetUnreadableException) thrown;
        assertThat(refused.reason()).isEqualTo(reason);
        // nothing of the parser's messages, which quote the file
        assertThat(refused).hasNoCause().hasMessage("Workbook cannot be read: " + reason);
        return refused;
    }

    /** @param row {@code null} if no position is expected */
    static void assertTooLarge(XlsxFile file, Limit limit, int max, Integer row, Integer column) {
        byte[] bytes = file.build();
        Throwable thrown = assertReadFast(testName(), attempt -> bytes, book -> catchThrowable(() -> read(book)));
        assertThat(thrown).isInstanceOf(SheetTooLargeException.class).hasNoCause();
        SheetTooLargeException refused = (SheetTooLargeException) thrown;
        assertThat(List.of(refused.limit(), refused.max())).containsExactly(limit, max);
        assertThat(refused.row()).isEqualTo(row);
        assertThat(refused.column()).isEqualTo(column);
    }

    /**
     * Fails if none of a few reads is fast. One alone can be slow because of whatever else the machine is doing; code
     * that is too slow is so each time.
     *
     * @param file for each attempt; not the same one if something is remembered from one read to the next
     * @param read returns what comes out, also when it is refused, so that a timeout is tried again, too
     */
    static <T> T assertReadFast(String name, IntFunction<byte[]> file, Function<byte[], T> read) {
        List<Duration> taken = new ArrayList<>();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            byte[] bytes = file.apply(attempt);
            long start = System.nanoTime();
            T result = read.apply(bytes);
            taken.add(Duration.ofNanos(System.nanoTime() - start));
            if (Boolean.getBoolean("aibi.printReadTimes")) {
                System.out.println("READ-TIME " + taken.getLast().toMillis() + " ms " + name);
            }
            if (taken.getLast().compareTo(FAST) < 0) {
                return result;
            }
        }
        throw new AssertionError(name + " is not read in less than " + FAST + ": " + taken);
    }

    private static String testName() {
        return StackWalker.getInstance().walk(frames -> frames.map(StackWalker.StackFrame::getMethodName)
                .filter(name -> !name.equals("testName") && !name.startsWith("assert") && !name.startsWith("lambda"))
                .findFirst().orElse("?"));
    }
}
