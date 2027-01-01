package org.aibi.report.imports;

import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.springframework.stereotype.Component;

/**
 * How many uploaded files are read at the same time. A small file can take all of the time limit and a lot of memory
 * (ADR-009), so this is what protects the other users. Separate from the slots for showing reports, which an import must
 * not use up.
 */
@Component
class ImportSlots {

    static final int COUNT = 2;

    private final Semaphore free = new Semaphore(COUNT);

    /**
     * Runs {@code work} at once or not at all, and gives the slot back whatever it ends with.
     *
     * @throws ApiException 503 {@code IMPORT_BUSY} when none is free
     */
    <T> T run(Supplier<T> work) {
        if (!free.tryAcquire()) {
            throw new ApiException(ErrorCode.IMPORT_BUSY);
        }
        try {
            return work.get();
        } finally {
            free.release();
        }
    }
}
