package org.aibi.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.Set;

import org.aibi.support.Violations;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/** Translation by SQLSTATE and constraint name (架构 §2.5.4, #89). */
class IntegrityViolationsTest {

    @Test
    void foreignKeyIsMatchedByConstraintName() {
        DataIntegrityViolationException e = Violations.foreignKey("fk_dataset_datasource_id");

        assertThat(IntegrityViolations.isForeignKeyViolation(e, "fk_dataset_datasource_id")).isTrue();
        assertThat(IntegrityViolations.isForeignKeyViolation(e, "fk_dataset_owner_id")).isFalse();
        assertThat(IntegrityViolations.isForeignKeyViolation(e, Set.of("fk_a", "fk_dataset_datasource_id"))).isTrue();
        assertThat(IntegrityViolations.constraint(e, IntegrityViolations.FOREIGN_KEY_VIOLATION))
                .contains("fk_dataset_datasource_id");
    }

    @Test
    void onDeleteRestrictViolationIsAlsoMatchedAsForeignKeyByConstraintName() {
        DataIntegrityViolationException e = Violations.restrict("fk_dataset_datasource_id");

        assertThat(IntegrityViolations.isForeignKeyViolation(e, "fk_dataset_datasource_id")).isTrue();
        assertThat(IntegrityViolations.isForeignKeyViolation(e, "fk_dataset_owner_id")).isFalse();
        assertThat(IntegrityViolations.isForeignKeyViolation(e, Set.of("fk_a", "fk_dataset_datasource_id"))).isTrue();
        assertThat(IntegrityViolations.constraint(e, IntegrityViolations.RESTRICT_VIOLATION))
                .contains("fk_dataset_datasource_id");
    }

    @Test
    void otherSqlStateWithTheSameNameIsNoForeignKeyViolation() {
        DataIntegrityViolationException e = Violations.of("23514", "fk_dataset_datasource_id");

        assertThat(IntegrityViolations.isForeignKeyViolation(e, "fk_dataset_datasource_id")).isFalse();
        assertThat(IntegrityViolations.hasSqlState(e, "23514")).isTrue();
    }

    @Test
    void withoutAConstraintNameNothingMatches() {
        DataIntegrityViolationException plain = new DataIntegrityViolationException("x", new SQLException("x", "23503"));
        DataIntegrityViolationException unnamed = Violations.foreignKey(null);

        assertThat(IntegrityViolations.hasSqlState(plain, "23503")).isTrue();
        assertThat(IntegrityViolations.constraint(plain, "23503")).isEmpty();
        assertThat(IntegrityViolations.constraint(unnamed, "23503")).isEmpty();
        assertThat(IntegrityViolations.isForeignKeyViolation(plain, "fk_x")).isFalse();
    }

    @Test
    void batchErrorsAreFoundThroughNextException() {
        DataIntegrityViolationException e = Violations.inBatch("23503", "fk_dataset_field_dataset_id");

        assertThat(IntegrityViolations.isForeignKeyViolation(e, "fk_dataset_field_dataset_id")).isTrue();
    }

    @Test
    void causeLoopsAndNullEndTheSearch() {
        RuntimeException loop = new RuntimeException("loop");
        IllegalStateException other = new IllegalStateException("other", loop);
        loop.initCause(other);

        assertThat(IntegrityViolations.hasSqlState(loop, "23503")).isFalse();
        assertThat(IntegrityViolations.constraint(null, "23503")).isEmpty();
    }

    @Test
    void nullSqlStateIsIgnoredWithoutNpeAndInnerPostgresErrorStillMatches() {
        SQLException nullStateOnly = new SQLException("no state", (String) null);
        assertThat(IntegrityViolations.constraint(nullStateOnly, IntegrityViolations.FOREIGN_KEY_VIOLATION)).isEmpty();
        assertThat(IntegrityViolations.isForeignKeyViolation(nullStateOnly, "fk_dataset_datasource_id")).isFalse();

        SQLException outerNull = new SQLException("wrapper", (String) null,
                Violations.psql(IntegrityViolations.RESTRICT_VIOLATION, "fk_dataset_datasource_id"));
        DataIntegrityViolationException wrapped = new DataIntegrityViolationException("wrapped", outerNull);
        assertThat(IntegrityViolations.isForeignKeyViolation(wrapped, "fk_dataset_datasource_id")).isTrue();
    }

    @Test
    void nextExceptionSelfLoopTerminatesCleanly() {
        SQLException selfLoop = new SQLException("self", "23503");
        selfLoop.setNextException(selfLoop);

        assertThat(IntegrityViolations.hasSqlState(selfLoop, "23503")).isTrue();
        assertThat(IntegrityViolations.isForeignKeyViolation(selfLoop, "fk_x")).isFalse();
    }
}
