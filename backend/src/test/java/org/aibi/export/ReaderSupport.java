package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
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
        return (SheetUnreadableException) assertReadFast(testName(), attempt -> file, outcome -> {
            // nothing of the parser's messages, which quote the file
            assertThat(outcome.thrown()).isInstanceOf(SheetUnreadableException.class).hasNoCause()
                    .hasMessage("Workbook cannot be read: " + reason);
            assertThat(((SheetUnreadableException) outcome.thrown()).reason()).isEqualTo(reason);
        }).thrown();
    }

    /** @param row {@code null} if no position is expected */
    static void assertTooLarge(XlsxFile file, Limit limit, int max, Integer row, Integer column) {
        byte[] bytes = file.build();
        assertReadFast(testName(), attempt -> bytes, outcome -> {
            assertThat(outcome.thrown()).isInstanceOf(SheetTooLargeException.class).hasNoCause();
            SheetTooLargeException refused = (SheetTooLargeException) outcome.thrown();
            assertThat(List.of(refused.limit(), refused.max())).containsExactly(limit, max);
            assertThat(refused.row()).isEqualTo(row);
            assertThat(refused.column()).isEqualTo(column);
        });
    }

    /** One of them is {@code null}. */
    record Outcome(ReadSheet sheet, Throwable thrown) {

        private static Outcome of(byte[] file) {
            try {
                return new Outcome(read(file), null);
            } catch (Throwable e) {
                return new Outcome(null, e);
            }
        }

        private boolean isTimeout() {
            return thrown instanceof SheetUnreadableException refused && refused.reason() == Reason.TOO_COMPLEX;
        }
    }

    /**
     * Fails if none of a few reads is fast. One alone can be slow because of whatever else the machine is doing; code
     * that is too slow is so each time.
     *
     * @param file  for each attempt; not the same one if something is remembered from one read to the next
     * @param check of each outcome, also of a slow read, which can hide nothing but a timeout
     */
    static Outcome assertReadFast(String name, IntFunction<byte[]> file, Consumer<Outcome> check) {
        List<Duration> taken = new ArrayList<>();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            byte[] bytes = file.apply(attempt);
            long start = System.nanoTime();
            Outcome outcome = Outcome.of(bytes);
            taken.add(Duration.ofNanos(System.nanoTime() - start));
            if (Boolean.getBoolean("aibi.printReadTimes")) {
                System.out.println("READ-TIME " + taken.getLast().toMillis() + " ms " + name);
            }
            boolean isFast = taken.getLast().compareTo(FAST) < 0;
            if (isFast || !outcome.isTimeout()) {
                check.accept(outcome);
            }
            if (isFast) {
                return outcome;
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
