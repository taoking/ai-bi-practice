package org.aibi.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Content comparison that decides whether {@code filters} is in the {@code changedFields} of an audit row. */
class DashboardFiltersJsonTest {

    /** Reads like the shared {@code JsonbConverters}. */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private static final DashboardFilter BASE = new DashboardFilter("f", "区域", DashboardFilterType.SELECT, true, 5L,
            41L, List.of(1L, 2L), List.of("a"));

    static Stream<Arguments> defaultValues() {
        return Stream.of(
                Arguments.of(List.of(10L), List.of(10), true),
                Arguments.of(List.of(new BigDecimal("1E+2")), List.of(100), true),
                Arguments.of(List.of(new BigDecimal("1.5")), List.of(new BigDecimal("1.50")), true),
                Arguments.of(List.of(new BigDecimal("0.00")), List.of(0), true),
                Arguments.of(Arrays.asList("2026-01-31", null), Arrays.asList("2026-01-31", null), true),
                // Adjacent decimals that would collapse to the same double.
                Arguments.of(List.of(new BigDecimal("0.12345678901234567801")),
                        List.of(new BigDecimal("0.12345678901234567802")), false),
                Arguments.of(List.of(1L), List.of(2L), false),
                Arguments.of(List.of(1L), List.of("1"), false),
                Arguments.of(List.of(true), List.of(false), false),
                Arguments.of(List.of("a", "b"), List.of("b", "a"), false),
                Arguments.of(List.of("a"), List.of(), false),
                Arguments.of(Arrays.asList("2026-01-31", null), Arrays.asList(null, "2026-01-31"), false));
    }

    @ParameterizedTest
    @MethodSource("defaultValues")
    void comparesDefaultValues(List<Object> left, List<Object> right, boolean same) {
        DashboardFiltersJson a = withDefaults(left);
        DashboardFiltersJson b = withDefaults(right);

        assertThat(a.hasSameContentAs(b)).isEqualTo(same);
        assertThat(b.hasSameContentAs(a)).isEqualTo(same);
    }

    @Test
    void aChangeOfAnyOtherPropertyIsAChange() {
        DashboardFiltersJson base = new DashboardFiltersJson(List.of(BASE));
        assertThat(base.hasSameContentAs(new DashboardFiltersJson(List.of(BASE)))).isTrue();

        DashboardFilterType select = DashboardFilterType.SELECT;
        List<Long> excluded = BASE.excludedChartIds();
        List<Object> values = BASE.defaultValues();
        for (DashboardFilter changed : List.of(
                new DashboardFilter("g", "区域", select, true, 5L, 41L, excluded, values),
                new DashboardFilter("f", "地区", select, true, 5L, 41L, excluded, values),
                new DashboardFilter("f", "区域", DashboardFilterType.DATE_RANGE, true, 5L, 41L, excluded, values),
                new DashboardFilter("f", "区域", select, false, 5L, 41L, excluded, values),
                new DashboardFilter("f", "区域", select, true, 6L, 41L, excluded, values),
                new DashboardFilter("f", "区域", select, true, 5L, 42L, excluded, values),
                new DashboardFilter("f", "区域", select, true, 5L, 41L, List.of(1L), values))) {
            assertThat(base.hasSameContentAs(new DashboardFiltersJson(List.of(changed)))).as(changed.toString())
                    .isFalse();
        }
        assertThat(base.hasSameContentAs(new DashboardFiltersJson(List.of()))).isFalse();
    }

    @Test
    void normalisedFiltersHaveTheSameContentAfterReadingThemBack() {
        DashboardFiltersJson normalised = withDefaults(List.of(10L, new BigDecimal("1.50")));
        DashboardFiltersJson readBack = JSON.readValue(JSON.writeValueAsString(normalised), DashboardFiltersJson.class);

        // Why equals is not enough: 10L comes back as an Integer.
        assertThat(readBack).isNotEqualTo(normalised);
        assertThat(readBack.hasSameContentAs(normalised)).isTrue();
    }

    private static DashboardFiltersJson withDefaults(List<Object> values) {
        return new DashboardFiltersJson(List.of(new DashboardFilter(BASE.id(), BASE.name(), BASE.type(),
                BASE.multiple(), BASE.datasetId(), BASE.fieldId(), BASE.excludedChartIds(), values)));
    }
}
