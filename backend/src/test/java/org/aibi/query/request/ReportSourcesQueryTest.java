package org.aibi.query.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.aibi.query.request.ReportSourcesQuery.Alignment;
import org.aibi.query.request.ReportSourcesQuery.SourceQuery;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.SortDirection;
import org.junit.jupiter.api.Test;

/** What {@link ReportSourcesQuery} refuses: mistakes of the caller (架构 §2.6.7). */
class ReportSourcesQueryTest {

    private static final ReportQuery.Group MONTH = new ReportQuery.Group("a3", 102, TimeGrain.MONTH, SortDirection.ASC);

    @Test
    void acceptsLinkedGroupsOfTheSameGrainAndDirection() {
        ReportSourcesQuery query = query(
                List.of(source("s1", MONTH), source("s2", new ReportQuery.Group("a3", 902, TimeGrain.MONTH,
                        SortDirection.ASC)), source("s3")),
                new Alignment("a3", "s1", List.of("s2")));

        assertThat(query.sources()).extracting(SourceQuery::key).containsExactly("s1", "s2", "s3");
    }

    @Test
    void refusesSourcesThatDoNotGoTogether() {
        refused("no sources", List.of());
        refused("duplicate source s1", List.of(source("s1"), source("s1")));
        refused("different entries", List.of(source("s1"),
                new SourceQuery("s2", new ReportQuery(QueryEntry.REPORT_PREVIEW, 1, List.of(), List.of(), List.of(),
                        false))));
    }

    @Test
    void refusesAlignmentsThatDoNotFitTheSources() {
        List<SourceQuery> sources = List.of(source("s1", MONTH), source("s2", MONTH), source("s3"));

        refused("no source s9", sources, new Alignment("a3", "s9", List.of("s2")));
        refused("no source s9", sources, new Alignment("a3", "s1", List.of("s2", "s9")));
        refused("source s3 has no group a3", sources, new Alignment("a3", "s1", List.of("s3")));
        refused("source s3 has no group a3", sources, new Alignment("a3", "s3", List.of("s1")));
        refused("duplicate alignment of a3", sources, new Alignment("a3", "s1", List.of("s2")),
                new Alignment("a3", "s2", List.of("s1")));
    }

    @Test
    void refusesAnotherGrainOrDirectionThanTheOwners() {
        for (ReportQuery.Group other : List.of(new ReportQuery.Group("a3", 102, TimeGrain.DAY, SortDirection.ASC),
                new ReportQuery.Group("a3", 102, null, SortDirection.ASC),
                new ReportQuery.Group("a3", 102, TimeGrain.MONTH, SortDirection.DESC))) {
            refused("another grain or direction", List.of(source("s1", MONTH), source("s2", other)),
                    new Alignment("a3", "s1", List.of("s2")));
        }
    }

    @Test
    void anAlignmentLinksOtherSourcesOnce() {
        for (List<String> linked : List.of(List.<String>of(), List.of("s1"), List.of("s2", "s2"))) {
            assertThatThrownBy(() -> new Alignment("a3", "s1", linked)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static void refused(String message, List<SourceQuery> sources, Alignment... alignments) {
        assertThatThrownBy(() -> query(sources, alignments)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);
    }

    private static ReportSourcesQuery query(List<SourceQuery> sources, Alignment... alignments) {
        return new ReportSourcesQuery(sources, List.of(alignments), new ReportTimeBudget(Duration.ofSeconds(30)));
    }

    private static SourceQuery source(String key, ReportQuery.Group... groups) {
        return new SourceQuery(key,
                new ReportQuery(QueryEntry.REPORT_DATA, 1, List.of(), List.of(groups), List.of(), false));
    }
}
