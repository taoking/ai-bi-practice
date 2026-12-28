package org.aibi.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.NotFoundDetails.ResourceType;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.support.Violations;

class VisibilityViolationsTest {

    @ParameterizedTest
    @EnumSource(value = ResourceType.class, names = {"CHART", "DASHBOARD", "REPORT"})
    void translatesOnlyTheMissingUserOrResource(ResourceType type) {
        String resource = type.name().toLowerCase(Locale.ROOT);
        String prefix = "fk_" + resource + "_visibility_user_";
        assertThat(VisibilityViolations.translate(Violations.inBatch("23503", prefix + "user_id")))
                .isInstanceOfSatisfying(ValidationFailedException.class, e -> assertThat(e.fieldErrors())
                        .containsExactly(new FieldErrorItem("userIds", "NOT_FOUND", "用户不存在")));
        assertThat(VisibilityViolations.translate(Violations.foreignKey(prefix + resource + "_id")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(e.details()).isEqualTo(new NotFoundDetails(type));
                });
    }

    @Test
    void preservesUnknownConstraintsAndOtherSqlStates() {
        var unknown = Violations.foreignKey("fk_other_visibility_user_user_id");
        var otherState = Violations.of("23505", "fk_chart_visibility_user_user_id");
        assertThat(VisibilityViolations.translate(unknown)).isSameAs(unknown);
        assertThat(VisibilityViolations.translate(otherState)).isSameAs(otherState);
    }
}
