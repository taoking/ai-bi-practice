package org.aibi.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.query.request.QueryEntry;
import org.aibi.support.VisibilityCase;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Who may see a dashboard (架构 §2.18.1). {@link DashboardVisibilityIT} runs the same cases through SQL. */
@ExtendWith(OutputCaptureExtension.class)
class DashboardAccessTest {

    static List<VisibilityCase> cases() {
        return VisibilityCase.ALL;
    }

    @ParameterizedTest
    @MethodSource("cases")
    void canSee(VisibilityCase c) {
        assertThat(DashboardAccess.canSee(new CurrentUser(7, c.role()), c.visibility(), c.owner() ? 7 : 8, c.onList()))
                .isEqualTo(c.visible());
    }

    @ParameterizedTest
    @MethodSource("cases")
    void requireVisibleRefusesAndLogsWithoutNames(VisibilityCase c, CapturedOutput output) {
        CurrentUser user = new CurrentUser(7, c.role());
        long ownerId = c.owner() ? 7 : 8;
        for (QueryEntry entry : new QueryEntry[]{null, QueryEntry.DASHBOARD_CHART_DATA}) {
            String line = "resource.visibility_denied resourceType=DASHBOARD resourceId=42 entry="
                    + (entry == null ? "-" : entry);
            if (c.visible()) {
                DashboardAccess.requireVisible(user, 42, c.visibility(), ownerId, c.onList(), entry);
                assertThat(output.getAll()).doesNotContain(line);
            } else {
                assertThatThrownBy(() -> DashboardAccess.requireVisible(user, 42, c.visibility(), ownerId, c.onList(),
                        entry)).isInstanceOfSatisfying(ApiException.class, e -> {
                            assertThat(e.code()).isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);
                            assertThat(e.getMessage()).isEqualTo("你没有权限查看这个仪表盘");
                            assertThat(e.details()).isNull();
                        });
                assertThat(output.getAll()).containsOnlyOnce(line);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    void aReferenceKeepsEverythingButTheNameOfAnInvisibleDashboard(VisibilityCase c) {
        long ownerId = c.owner() ? 7 : 8;

        assertThat(DashboardAccess.toResourceRef(new CurrentUser(7, c.role()), 42, "薪资", c.visibility(), ownerId, "所有者",
                c.onList())).isEqualTo(new ResourceRef(ResourceType.DASHBOARD, 42,
                        c.visible() ? "薪资" : "（无权查看的仪表盘）", ownerId, "所有者", c.visible()));
    }
}
