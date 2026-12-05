package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.VersionConflictException;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link ChartService} and {@link BasicChartSpecValidator}: ordering of checks (404 → 403 → 409 → 422),
 * write order (root before {@code chart_field_usage}), and constraint-name FK translation (架构 §2.5.4).
 */
class ChartServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-05T12:00:00.123456Z");
    private static final CurrentUser ADMIN = new CurrentUser(1L, Role.ADMIN);
    private static final CurrentUser OWNER = new CurrentUser(2L, Role.EDITOR);
    private static final CurrentUser OTHER_EDITOR = new CurrentUser(3L, Role.EDITOR);

    private ChartRepository repository;
    private ChartQueries queries;
    private ChartFieldUsageWriter fieldUsageWriter;
    private ChartSpecValidator specValidator;
    private DatasetDirectory datasets;
    private UserDirectory users;
    private ChartService service;

    @BeforeEach
    void setUp() {
        repository = mock(ChartRepository.class);
        queries = mock(ChartQueries.class);
        fieldUsageWriter = mock(ChartFieldUsageWriter.class);
        specValidator = mock(ChartSpecValidator.class);
        datasets = mock(DatasetDirectory.class);
        users = mock(UserDirectory.class);
        service = new ChartService(repository, queries, fieldUsageWriter, specValidator, datasets, users,
                new OwnershipGuard(), new ReferenceRegistry(List.of()), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void createValidatesWritesRootBeforeFieldUsageAndTrimsName() {
        JsonNode raw = kpiSpec(10L, 101L);
        var validated = new ChartSpecValidator.ValidatedChartSpec(1, ChartType.KPI, 10L,
                new ChartSpecJson(raw), List.of(101L));
        when(specValidator.validate(raw)).thenReturn(validated);
        when(repository.save(any())).thenAnswer(inv -> {
            Chart c = inv.getArgument(0);
            return new Chart(50L, c.name(), c.description(), c.chartType(), c.datasetId(), c.specVersion(),
                    c.spec(), c.ownerId(), 0L, c.createdAt(), c.updatedAt());
        });
        when(datasets.findNames(List.of(10L))).thenReturn(Map.of(10L, "订单表"));
        when(users.findDisplayNames(List.of(OWNER.id()))).thenReturn(Map.of(OWNER.id(), "编辑者"));

        ChartResponse resp = service.create(new ChartRequests.Create("  销售额  ", "月度统计", raw), OWNER);

        assertThat(resp.id()).isEqualTo(50L);
        assertThat(resp.name()).isEqualTo("销售额");
        assertThat(resp.description()).isEqualTo("月度统计");
        assertThat(resp.chartType()).isEqualTo(ChartType.KPI);
        assertThat(resp.datasetId()).isEqualTo(10L);
        assertThat(resp.datasetName()).isEqualTo("订单表");
        assertThat(resp.ownerName()).isEqualTo("编辑者");
        assertThat(resp.version()).isZero();

        InOrder order = inOrder(repository, fieldUsageWriter);
        order.verify(repository).save(any());
        order.verify(fieldUsageWriter).replace(50L, List.of(101L));
    }

    @Test
    void updateEnforcesOrder404Then403Then409Before422SpecValidation() {
        Chart existing = existingChart(50L, OWNER.id(), 2L);
        JsonNode badSpec = JSON.readTree("{\"specVersion\":99}");

        // 404 before anything else
        when(repository.findById(999L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.update(999L, new ChartRequests.Update("x", null, badSpec, 0L), OTHER_EDITOR))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(api.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.CHART));
                });

        // 403 non-owner before 409 / 422
        when(repository.findById(50L)).thenReturn(Optional.of(existing));
        assertThatThrownBy(() -> service.update(50L, new ChartRequests.Update("x", null, badSpec, 0L), OTHER_EDITOR))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.FORBIDDEN);

        // 409 version conflict before 422 spec validation
        assertThatThrownBy(() -> service.update(50L, new ChartRequests.Update("x", null, badSpec, 1L), OWNER))
                .isInstanceOf(VersionConflictException.class)
                .extracting(e -> ((VersionConflictException) e).currentVersion())
                .isEqualTo(2L);

        verify(specValidator, never()).validate(any());
        verify(repository, never()).save(any());
        verify(fieldUsageWriter, never()).replace(any(Long.class), anyCollection());
    }

    @Test
    void updateDoesNotTouchFieldUsageWhenConcurrentOptimisticLockFails() {
        Chart existing = existingChart(50L, OWNER.id(), 1L);
        JsonNode raw = kpiSpec(10L, 102L);
        when(repository.findById(50L)).thenReturn(Optional.of(existing));
        when(specValidator.validate(raw)).thenReturn(new ChartSpecValidator.ValidatedChartSpec(1, ChartType.KPI, 10L,
                new ChartSpecJson(raw), List.of(102L)));
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("stale"));
        when(queries.findVersion(50L)).thenReturn(Optional.of(2L));

        assertThatThrownBy(() -> service.update(50L, new ChartRequests.Update("改名", null, raw, 1L), ADMIN))
                .isInstanceOf(VersionConflictException.class)
                .extracting(e -> ((VersionConflictException) e).currentVersion())
                .isEqualTo(2L);

        verify(fieldUsageWriter, never()).replace(any(Long.class), anyCollection());
    }

    @Test
    void translatesForeignKeyViolationsByConstraintNameOnWriteAndDelete() {
        JsonNode raw = kpiSpec(10L, 101L);
        var validated = new ChartSpecValidator.ValidatedChartSpec(1, ChartType.KPI, 10L,
                new ChartSpecJson(raw), List.of(101L));
        when(specValidator.validate(raw)).thenReturn(validated);

        // fk_chart_dataset_id -> 422 CHART_SPEC_INVALID (datasetId, DATASET_NOT_FOUND)
        doThrow(fkViolation("23503", "fk_chart_dataset_id")).when(repository).save(any());
        assertThatThrownBy(() -> service.create(new ChartRequests.Create("c", null, raw), OWNER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(api.details()).isEqualTo(
                            new ChartSpecInvalidDetails("datasetId", ChartSpecInvalidDetails.DATASET_NOT_FOUND));
                });

        // fk_chart_owner_id -> 401 UNAUTHENTICATED
        doThrow(fkViolation("23503", "fk_chart_owner_id")).when(repository).save(any());
        assertThatThrownBy(() -> service.create(new ChartRequests.Create("c", null, raw), OWNER))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);

        // fk_chart_field_usage_field_id -> 422 CHART_SPEC_INVALID ("", FIELD_NOT_FOUND)
        doReturn(existingChart(50L, OWNER.id(), 0L)).when(repository).save(any());
        doThrow(fkViolation("23503", "fk_chart_field_usage_field_id"))
                .when(fieldUsageWriter).replace(eq(50L), anyCollection());
        assertThatThrownBy(() -> service.create(new ChartRequests.Create("c", null, raw), OWNER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(api.details()).isEqualTo(
                            new ChartSpecInvalidDetails("", ChartSpecInvalidDetails.FIELD_NOT_FOUND));
                });

        // Delete: fk_dashboard_chart_chart_id -> 409 RESOURCE_IN_USE (no list)
        when(repository.findById(50L)).thenReturn(Optional.of(existingChart(50L, OWNER.id(), 0L)));
        doThrow(fkViolation("23001", "fk_dashboard_chart_chart_id")).when(repository).deleteById(50L);
        assertThatThrownBy(() -> service.delete(50L, OWNER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
                    assertThat(api.details()).isEqualTo(ResourceInUseDetails.UNKNOWN);
                });

        // Unrelated integrity violation propagates as-is
        DataIntegrityViolationException other = fkViolation("23503", "fk_unrelated");
        doThrow(other).when(repository).deleteById(50L);
        assertThatThrownBy(() -> service.delete(50L, OWNER)).isSameAs(other);
    }

    @Test
    void basicSpecValidatorRejectsBadVersionStructurePieAndMissingDataset() {
        BasicChartSpecValidator validator = new BasicChartSpecValidator(datasets);
        when(datasets.findNames(List.of(10L))).thenReturn(Map.of(10L, "orders"));
        when(datasets.findNames(List.of(999L))).thenReturn(Map.of());

        assertSpecError(() -> validator.validate(JSON.readTree("[]")), "", "INVALID_STRUCTURE");
        assertSpecError(() -> validator.validate(JSON.readTree("""
                {"chartType":"KPI","datasetId":10}""")), "specVersion", "INVALID_STRUCTURE");
        assertSpecError(() -> validator.validate(JSON.readTree("""
                {"specVersion":2,"chartType":"KPI","datasetId":10}""")), "specVersion", "SPEC_VERSION_UNSUPPORTED");
        assertSpecError(() -> validator.validate(JSON.readTree("""
                {"specVersion":"1","chartType":"KPI","datasetId":10}""")), "specVersion", "SPEC_VERSION_UNSUPPORTED");
        assertSpecError(() -> validator.validate(JSON.readTree("""
                {"specVersion":1,"chartType":"SCATTER","datasetId":10}""")), "chartType", "INVALID_STRUCTURE");
        assertSpecError(() -> validator.validate(JSON.readTree("""
                {"specVersion":1,"chartType":"PIE","datasetId":10}""")), "chartType", "INVALID_STRUCTURE");
        assertSpecError(() -> validator.validate(JSON.readTree("""
                {"specVersion":1,"chartType":"KPI","datasetId":0}""")), "datasetId", "INVALID_STRUCTURE");
        assertSpecError(() -> validator.validate(JSON.readTree("""
                {"specVersion":1,"chartType":"KPI","datasetId":999}""")), "datasetId", "DATASET_NOT_FOUND");

        var ok = validator.validate(kpiSpec(10L, 101L));
        assertThat(ok.specVersion()).isEqualTo(1);
        assertThat(ok.chartType()).isEqualTo(ChartType.KPI);
        assertThat(ok.datasetId()).isEqualTo(10L);
        assertThat(ok.referencedFieldIds()).containsExactly(101L);
    }

    private static void assertSpecError(Runnable call, String expectedPath, String expectedReason) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(api.details()).isEqualTo(new ChartSpecInvalidDetails(expectedPath, expectedReason));
                });
    }

    private static JsonNode kpiSpec(long datasetId, long fieldId) {
        return JSON.readTree("""
                {"specVersion":1,"chartType":"KPI","datasetId":%d,"measures":[{"fieldId":%d,"aggregation":"SUM"}]}
                """.formatted(datasetId, fieldId));
    }

    private static Chart existingChart(long id, long ownerId, long version) {
        return new Chart(id, "旧图表", "旧描述", ChartType.KPI, 10L, 1, new ChartSpecJson(kpiSpec(10L, 101L)),
                ownerId, version, NOW, NOW);
    }

    private static DataIntegrityViolationException fkViolation(String sqlState, String constraintName) {
        // PostgreSQL wire format for ServerErrorMessage: 'C' = SQLSTATE, 'n' = constraint name, '\0' terminated.
        ServerErrorMessage msg = new ServerErrorMessage("C" + sqlState + "\0n" + constraintName + "\0");
        return new DataIntegrityViolationException("fk violation", new PSQLException(msg));
    }
}
