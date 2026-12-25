package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ReportSlots} (CR-008 §5.6, 架构 §2.15.6). */
class ReportSlotsTest {

    @Test
    void globalAndPerDatasourceLimitsRejectImmediatelyWithQueryBusy() {
        ReportSlots slots = new ReportSlots(4, 2, 5);
        assertThat(slots.perDatasourceLimit()).isEqualTo(2);

        try (var l1 = slots.acquire(List.of(10L));
             var l2 = slots.acquire(List.of(10L))) {
            // 3rd on datasource 10 fails immediately.
            ApiException busy = catchThrowableOfType(ApiException.class, () -> slots.acquire(List.of(10L)));
            assertThat(busy).isNotNull();
            assertThat(busy.code()).isEqualTo(ErrorCode.QUERY_BUSY);

            // Another datasource still gets up to 2 slots (reaching global 4).
            try (var l3 = slots.acquire(List.of(20L));
                 var l4 = slots.acquire(List.of(20L))) {
                ApiException globalBusy = catchThrowableOfType(ApiException.class, () -> slots.acquire(List.of(30L)));
                assertThat(globalBusy).isNotNull();
                assertThat(globalBusy.code()).isEqualTo(ErrorCode.QUERY_BUSY);

                // Even a queryless report is refused when global is full.
                ApiException querylessBusy = catchThrowableOfType(ApiException.class, () -> slots.acquire(List.of()));
                assertThat(querylessBusy).isNotNull();
                assertThat(querylessBusy.code()).isEqualTo(ErrorCode.QUERY_BUSY);
            }
            // After l3 and l4 are released, datasource 30 succeeds again.
            try (var l5 = slots.acquire(List.of(30L))) {
                assertThat(l5).isNotNull();
            }
        }
    }

    @Test
    void perDatasourceLimitDropsAutomaticallyWhenPoolIsSmaller() {
        // poolMaxSize=5, configured=2 -> min(2, 4) = 2
        assertThat(new ReportSlots(4, 2, 5).perDatasourceLimit()).isEqualTo(2);
        // poolMaxSize=2, configured=2 -> min(2, 1) = 1
        ReportSlots smallPool = new ReportSlots(4, 2, 2);
        assertThat(smallPool.perDatasourceLimit()).isEqualTo(1);
        try (var l1 = smallPool.acquire(List.of(1L))) {
            ApiException busy = catchThrowableOfType(ApiException.class, () -> smallPool.acquire(List.of(1L)));
            assertThat(busy).isNotNull();
            assertThat(busy.code()).isEqualTo(ErrorCode.QUERY_BUSY);
        }
        // poolMaxSize=1 -> max(1, min(2, 0)) = 1 (never 0, never fails startup)
        assertThat(new ReportSlots(4, 2, 1).perDatasourceLimit()).isEqualTo(1);
        // poolMaxSize=10, configured=3 -> min(3, 9) = 3
        assertThat(new ReportSlots(4, 3, 10).perDatasourceLimit()).isEqualTo(3);
    }

    @Test
    void failedMultiDatasourceAcquireReleasesGlobalAndEarlierDatasourceSlots() {
        ReportSlots slots = new ReportSlots(2, 1, 5);
        try (var hold20 = slots.acquire(List.of(20L))) {
            // Asking for [20, 10] sorts to [10, 20]: acquires global + ds 10, fails on ds 20 -> must release ds 10 & global.
            ApiException busy = catchThrowableOfType(ApiException.class, () -> slots.acquire(List.of(20L, 10L)));
            assertThat(busy).isNotNull();
            assertThat(busy.code()).isEqualTo(ErrorCode.QUERY_BUSY);

            // Both global (1 remaining) and ds 10 (1 remaining) must still be free.
            try (var check10 = slots.acquire(List.of(10L))) {
                assertThat(check10).isNotNull();
            }
        }
    }

    @Test
    void querylessReportsOnlyHoldGlobalSlotsAndCloseIsIdempotent() {
        ReportSlots slots = new ReportSlots(2, 1, 5);
        var l1 = slots.acquire(List.of());
        var l2 = slots.acquire(List.of());
        assertThat(catchThrowableOfType(ApiException.class, () -> slots.acquire(List.of())).code())
                .isEqualTo(ErrorCode.QUERY_BUSY);

        // Closing l1 twice must only release 1 permit, not 2.
        l1.close();
        l1.close();
        try (var l3 = slots.acquire(List.of(1L))) {
            assertThat(catchThrowableOfType(ApiException.class, () -> slots.acquire(List.of())).code())
                    .isEqualTo(ErrorCode.QUERY_BUSY);
        }
        l2.close();
    }
}
