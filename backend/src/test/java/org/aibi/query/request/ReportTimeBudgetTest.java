package org.aibi.query.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class ReportTimeBudgetTest {

    @Test
    void goesDownToZeroAndNotBelow() {
        ReportTimeBudget budget = new ReportTimeBudget(Duration.ofSeconds(30));
        assertThat(budget.remaining()).isEqualTo(Duration.ofSeconds(30));

        budget.spend(Duration.ofSeconds(12));
        budget.spend(Duration.ZERO);
        assertThat(budget.remaining()).isEqualTo(Duration.ofSeconds(18));

        budget.spend(Duration.ofSeconds(18));
        assertThat(budget.remaining()).isZero();
        budget.spend(Duration.ofSeconds(1));
        assertThat(budget.remaining()).isZero();
    }

    @Test
    void refusesWhatIsNoTime() {
        assertThatThrownBy(() -> new ReportTimeBudget(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReportTimeBudget(Duration.ofSeconds(1)).spend(Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
