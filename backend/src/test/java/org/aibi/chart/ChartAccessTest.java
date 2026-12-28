package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;
import org.aibi.support.VisibilityCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Who may see a chart (架构 §2.18.1). {@link ChartVisibilityIT} runs the same cases through SQL. */
class ChartAccessTest {

    static List<VisibilityCase> cases() {
        return VisibilityCase.ALL;
    }

    @Test
    void theCasesAreAllCombinations() {
        assertThat(VisibilityCase.ALL.stream().map(c -> List.of(c.role(), c.owner(), c.onList(), c.visibility())))
                .doesNotHaveDuplicates().hasSize(Role.values().length * 2 * 2 * ResourceVisibility.values().length);
    }

    @ParameterizedTest
    @MethodSource("cases")
    void canSee(VisibilityCase c) {
        assertThat(ChartAccess.canSee(new CurrentUser(7, c.role()), c.visibility(), c.owner() ? 7 : 8, c.onList()))
                .isEqualTo(c.visible());
    }

    @ParameterizedTest
    @MethodSource("cases")
    void aReferenceKeepsEverythingButTheNameOfAnInvisibleChart(VisibilityCase c) {
        long ownerId = c.owner() ? 7 : 8;

        assertThat(ChartAccess.toResourceRef(new CurrentUser(7, c.role()), 42, "薪资", c.visibility(), ownerId, "所有者",
                c.onList())).isEqualTo(new ResourceRef(ResourceType.CHART, 42, c.visible() ? "薪资" : "（无权查看的图表）", ownerId,
                "所有者", c.visible()));
    }
}
