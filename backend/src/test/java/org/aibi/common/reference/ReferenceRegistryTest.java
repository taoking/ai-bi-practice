package org.aibi.common.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

/** 架构 §2.3, 数据模型 §6, PRD US-72: merging the referrers of several providers. */
class ReferenceRegistryTest {

    @Test
    void mergesProvidersByTypeThenIdAndAddsTotals() {
        Provider charts = new Provider(ReferencedType.DATASOURCE, 7, refs(ResourceType.CHART, 9, 3));
        Provider datasets = new Provider(ReferencedType.DATASOURCE, 2, refs(ResourceType.DATASET, 5, 1));
        Provider dashboards = new Provider(ReferencedType.DATASOURCE, 1, refs(ResourceType.DASHBOARD, 4));
        ReferenceRegistry registry = new ReferenceRegistry(List.of(charts, dashboards, datasets));

        References found = registry.find(ReferencedType.DATASOURCE, 42);

        assertThat(found.total()).isEqualTo(10);
        assertThat(found.references()).extracting(ResourceRef::type, ResourceRef::id).containsExactly(
                tuple(ResourceType.DATASET, 1L),
                tuple(ResourceType.DATASET, 5L),
                tuple(ResourceType.CHART, 3L),
                tuple(ResourceType.CHART, 9L),
                tuple(ResourceType.DASHBOARD, 4L));
        assertThat(charts.calls).containsExactly("42/" + ReferenceRegistry.LIMIT);
        assertThat(datasets.calls).containsExactly("42/" + ReferenceRegistry.LIMIT);
    }

    @Test
    void onlyProvidersOfTheReferencedTypeAreAsked() {
        Provider ofUser = new Provider(ReferencedType.USER, 1, refs(ResourceType.DATASOURCE, 1));
        Provider ofDatasource = new Provider(ReferencedType.DATASOURCE, 1, refs(ResourceType.DATASET, 2));
        ReferenceRegistry registry = new ReferenceRegistry(List.of(ofUser, ofDatasource));

        References found = registry.find(ReferencedType.USER, 5);

        assertThat(found.total()).isEqualTo(1);
        assertThat(found.references()).extracting(ResourceRef::id).containsExactly(1L);
        assertThat(ofDatasource.calls).isEmpty();
    }

    @Test
    void cutToFiftyAfterSortingTotalKeepsEveryone() {
        // Each provider returns its first 50 (limit); together 80, of which the first 50 by type order stay.
        Provider charts = new Provider(ReferencedType.DATASOURCE, 120, range(ResourceType.CHART, 1, 50));
        Provider datasets = new Provider(ReferencedType.DATASOURCE, 30, range(ResourceType.DATASET, 101, 30));
        ReferenceRegistry registry = new ReferenceRegistry(List.of(charts, datasets));

        References found = registry.find(ReferencedType.DATASOURCE, 1);

        assertThat(found.total()).isEqualTo(150);
        assertThat(found.references()).hasSize(ReferenceRegistry.LIMIT);
        assertThat(found.references().subList(0, 30)).allMatch(r -> r.type() == ResourceType.DATASET);
        assertThat(found.references().subList(30, 50)).extracting(ResourceRef::id)
                .containsExactlyElementsOf(LongStream.rangeClosed(1, 20).boxed().toList());
    }

    @Test
    void noProvidersMeansUnreferenced() {
        ReferenceRegistry registry = new ReferenceRegistry(List.of());

        assertThat(registry.find(ReferencedType.DATASET, 1).isEmpty()).isTrue();
        assertThatCode(() -> registry.requireUnreferenced(ReferencedType.DATASET, 1, "x")).doesNotThrowAnyException();
    }

    @Test
    void requireUnreferencedThrowsResourceInUseWithDetails() {
        ReferenceRegistry registry = new ReferenceRegistry(List.of(
                new Provider(ReferencedType.USER, 3, refs(ResourceType.DATASOURCE, 8, 2))));

        ApiException ex = catchThrowableOfType(ApiException.class,
                () -> registry.requireUnreferenced(ReferencedType.USER, 1, "改为禁用"));

        assertThat(ex.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
        assertThat(ex.getMessage()).isEqualTo("改为禁用");
        assertThat(ex.details()).isInstanceOfSatisfying(ResourceInUseDetails.class, details -> {
            assertThat(details.total()).isEqualTo(3);
            assertThat(details.references()).extracting(ResourceRef::id).containsExactly(2L, 8L);
        });
    }

    @Test
    void requireUnreferencedWithoutMessageUsesTheDefault() {
        ReferenceRegistry registry = new ReferenceRegistry(List.of(
                new Provider(ReferencedType.USER, 1, refs(ResourceType.DATASOURCE, 1))));

        ApiException ex = catchThrowableOfType(ApiException.class,
                () -> registry.requireUnreferenced(ReferencedType.USER, 1, null));

        assertThat(ex.getMessage()).isEqualTo(ErrorCode.RESOURCE_IN_USE.defaultMessage());
    }

    @Test
    void unreferencedPasses() {
        ReferenceRegistry registry = new ReferenceRegistry(List.of(
                new Provider(ReferencedType.USER, 0, List.of())));

        assertThatCode(() -> registry.requireUnreferenced(ReferencedType.USER, 1, null)).doesNotThrowAnyException();
    }

    private static List<ResourceRef> refs(ResourceType type, long... ids) {
        List<ResourceRef> refs = new ArrayList<>();
        for (long id : ids) {
            refs.add(new ResourceRef(type, id, type + "-" + id, 1, "Owner"));
        }
        return refs;
    }

    private static List<ResourceRef> range(ResourceType type, long first, int count) {
        return refs(type, LongStream.range(first, first + count).toArray());
    }

    /** Returns fixed referrers in the given (unsorted) order and records its calls. */
    private static final class Provider implements ReferenceProvider {

        private final ReferencedType type;
        private final long total;
        private final List<ResourceRef> refs;
        final List<String> calls = new ArrayList<>();

        Provider(ReferencedType type, long total, List<ResourceRef> refs) {
            this.type = type;
            this.total = total;
            this.refs = refs;
        }

        @Override
        public ReferencedType referencedType() {
            return type;
        }

        @Override
        public References find(long referencedId, int limit) {
            calls.add(referencedId + "/" + limit);
            return new References(refs, total);
        }
    }
}
