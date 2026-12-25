package org.aibi.report.template;

import java.util.List;
import java.util.Objects;

import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * openapi {@code ReportTemplate}. Read from JSON by {@link TemplateParser} only, never by binding: Jackson would ignore
 * unknown fields. Written by Jackson, in the normal form of {@link TemplateNormalizer} (数据模型 §3.15).
 *
 * <p>Straight from the parser the cells are in the order sent, and what may be left out is {@code null}; after
 * normalizing only {@link Cell#expand()}, {@link Parent#cellId()} and {@link Group#timeGrain()} may be.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReportTemplate(int templateVersion, int rowCount, int columnCount, List<Source> sources,
        List<Cell> cells) {

    public static final int VERSION = 1;

    public ReportTemplate {
        sources = List.copyOf(sources);
        cells = List.copyOf(cells);
    }

    /** openapi {@code ReportSource}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Source(String id, String name, long datasetId, List<Filter> filters) {

        public Source {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            filters = List.copyOf(filters);
        }
    }

    /**
     * openapi {@code ReportFilter}.
     *
     * @param values each a {@code String}, {@code Long}, {@code BigDecimal} or {@code Boolean}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Filter(long fieldId, FilterOperator operator, List<Object> values) {

        public Filter {
            Objects.requireNonNull(operator, "operator");
            values = List.copyOf(values);
        }

        /** Leaves the values out: they must not reach a log (架构 §2.10). */
        @Override
        public String toString() {
            return "Filter[fieldId=" + fieldId + ", operator=" + operator + ", values=" + values.size() + "]";
        }
    }

    /** openapi {@code ReportCell}; {@code expand} is {@code null} for a cell that does not expand. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Cell(String id, int row, int column, Expand expand, Parent leftParent, Content content) {

        public Cell {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(content, "content");
        }
    }

    public enum Expand { DOWN }

    /** openapi {@code ReportParent}; {@code cellId} is set exactly for {@link Mode#CELL}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Parent(Mode mode, String cellId) {

        public enum Mode { AUTO, NONE, CELL }

        public static final Parent AUTO = new Parent(Mode.AUTO, null);

        public Parent {
            if ((mode == Mode.CELL) != (cellId != null)) {
                throw new IllegalArgumentException("a cell ID exactly for CELL");
            }
        }
    }

    /** openapi {@code ReportCellContent}. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = Text.class, name = "TEXT"),
            @JsonSubTypes.Type(value = Group.class, name = "GROUP"),
            @JsonSubTypes.Type(value = Detail.class, name = "DETAIL"),
            @JsonSubTypes.Type(value = Value.class, name = "VALUE"),
            @JsonSubTypes.Type(value = Aggregate.class, name = "AGGREGATE")})
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public sealed interface Content {
    }

    /** Content that takes its value from a field of a source: everything but {@link Text}. */
    public sealed interface Bound extends Content {

        String sourceId();

        long fieldId();
    }

    public record Text(String text) implements Content {
    }

    /** {@code timeGrain} is {@code null} when none was chosen. */
    public record Group(String sourceId, long fieldId, TimeGrain timeGrain, SortDirection direction) implements Bound {
    }

    public record Detail(String sourceId, long fieldId, List<Sort> sorts) implements Bound {

        public Detail {
            sorts = List.copyOf(sorts);
        }
    }

    public record Value(String sourceId, long fieldId) implements Bound {
    }

    public record Aggregate(String sourceId, long fieldId, Aggregation aggregation) implements Bound {
    }

    /** openapi {@code ReportDetailSort}. */
    public record Sort(long fieldId, SortDirection direction) {
    }
}
