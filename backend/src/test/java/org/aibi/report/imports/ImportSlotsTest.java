package org.aibi.report.imports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.List;
import java.util.function.Supplier;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

class ImportSlotsTest {

    private final ImportSlots slots = new ImportSlots();

    /** Nested calls hold their slots at the same time, without any threads. */
    private int free() {
        int free = 0;
        Supplier<Integer> work = () -> 0;
        while (catchThrowable(nested(work)::get) == null) {
            free++;
            work = nested(work);
        }
        return free;
    }

    private Supplier<Integer> nested(Supplier<Integer> work) {
        return () -> slots.run(work);
    }

    @Test
    void twoAtTheSameTimeAndTheThirdIsRefusedAtOnce() {
        assertThat(free()).isEqualTo(2);

        Throwable refused = slots.run(() -> slots.run(() -> catchThrowable(() -> slots.run(() -> 1))));

        assertThat(refused).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.IMPORT_BUSY));
        assertThat(free()).isEqualTo(2);
    }

    @Test
    void theSlotComesBackWhateverHappens() {
        for (Throwable thrown : List.of(new ApiException(ErrorCode.REPORT_IMPORT_INVALID),
                new IllegalStateException(), new OutOfMemoryError(), new StackOverflowError())) {
            assertThat(catchThrowable(() -> slots.run(() -> {
                throw sneaky(thrown);
            }))).isSameAs(thrown);
            assertThat(free()).as("after %s", thrown).isEqualTo(2);
        }
        assertThat(slots.run(() -> "done")).isEqualTo("done");
        assertThat(free()).isEqualTo(2);
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneaky(Throwable thrown) throws E {
        throw (E) thrown;
    }
}
