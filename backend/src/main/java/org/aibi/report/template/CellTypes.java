package org.aibi.report.template;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.aibi.common.type.DataType;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.FormulaChecks.CheckedFormula;
import org.aibi.report.formula.FormulaType;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Formula;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;

/** The types of the values that the cells show (openapi {@code ReportResultStyle.dataType}). */
public final class CellTypes {

    private CellTypes() {
    }

    /**
     * @param formulas of the template, checked
     * @return by cell ID, for all cells
     */
    public static Map<String, DataType> of(ReportTemplate template, List<CheckedFormula> formulas,
            Map<Long, DatasetLookup.Dataset> datasets) {
        Map<String, Map<Long, DataType>> fieldsBySource = new HashMap<>(template.sources().size() * 2);
        for (Source source : template.sources()) {
            DatasetLookup.Dataset dataset = datasets.get(source.datasetId());
            if (dataset != null) {
                Map<Long, DataType> fields = new HashMap<>(dataset.fields().size() * 2);
                dataset.fields().forEach(field -> fields.put(field.id(), field.dataType()));
                fieldsBySource.put(source.id(), fields);
            }
        }
        Map<String, FormulaType> formulaTypes = new HashMap<>(formulas.size() * 2);
        formulas.forEach(formula -> formulaTypes.put(formula.cell().id(), formula.type()));
        Map<String, DataType> types = new HashMap<>(template.cells().size() * 2);
        for (Cell cell : template.cells()) {
            types.put(cell.id(), switch (cell.content()) {
                case Text ignored -> DataType.STRING;
                case Group group when group.timeGrain() != null -> DataType.DATE;
                case Aggregate aggregate -> aggregate.aggregation().resultType(fieldType(fieldsBySource, aggregate));
                case Bound bound -> fieldType(fieldsBySource, bound);
                case Formula ignored -> formulaTypes.get(cell.id()).dataType();
            });
        }
        return types;
    }

    private static DataType fieldType(Map<String, Map<Long, DataType>> fieldsBySource, Bound bound) {
        DataType type = fieldsBySource.getOrDefault(bound.sourceId(), Map.of()).get(bound.fieldId());
        if (type == null) {
            throw new IllegalArgumentException("Missing field " + bound.fieldId() + " in source " + bound.sourceId());
        }
        return type;
    }
}
