package org.aibi.export;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.function.LongSupplier;

import org.aibi.export.SheetUnreadableException.Reason;

/** Ends the reading of a file that takes too long. Has to be asked: before each read and at each XML event. */
final class Deadline {

    private final LongSupplier nanoTime;
    private final long start;
    private final long timeout;

    /** Starts now. */
    Deadline(LongSupplier nanoTime, Duration timeout) {
        this.nanoTime = nanoTime;
        this.start = nanoTime.getAsLong();
        this.timeout = timeout.toNanos();
    }

    void check() {
        if (nanoTime.getAsLong() - start > timeout) {
            throw new SheetUnreadableException(Reason.TOO_COMPLEX);
        }
    }

    /** Checks before each read. */
    InputStream guard(InputStream in) {
        return new FilterInputStream(in) {
            @Override
            public int read() throws IOException {
                check();
                return super.read();
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                check();
                return super.read(buffer, offset, length);
            }
        };
    }
}
