package org.aibi.report.template;

import java.util.ArrayList;
import java.util.List;

/**
 * Steps 4 to 7 of the checks (openapi {@code ReportTemplate}), after the grants for the datasets. So far only what
 * PostgreSQL cannot store; the rest is #533, until then other mistakes in the meaning of a template can be saved.
 */
public final class TemplateValidator {

    private TemplateValidator() {
    }

    /** @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID} */
    public static void validate(ReportTemplate template) {
        List<ReportProblem> problems = new ArrayList<>();
        for (int i = 0; i < template.sources().size(); i++) {
            ReportTemplate.Source source = template.sources().get(i);
            for (int j = 0; j < source.filters().size(); j++) {
                List<Object> values = source.filters().get(j).values();
                for (int k = 0; k < values.size(); k++) {
                    if (values.get(k) instanceof String text && text.indexOf('\u0000') >= 0) {
                        problems.add(ReportProblem.ofSource("sources[" + i + "].filters[" + j + "].values[" + k + "]",
                                source.id(), ReportInvalidReason.VALUE_TYPE_MISMATCH,
                                "来源“" + source.name() + "”的筛选值包含不允许的字符"));
                    }
                }
            }
        }
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }
}
