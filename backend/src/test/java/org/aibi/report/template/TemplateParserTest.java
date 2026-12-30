package org.aibi.report.template;

import static org.aibi.report.template.ReportInvalidReason.DUPLICATE;
import static org.aibi.report.template.ReportInvalidReason.INVALID_STRUCTURE;
import static org.aibi.report.template.ReportInvalidReason.OUT_OF_GRID;
import static org.aibi.report.template.ReportInvalidReason.PARENT_NOT_FOUND;
import static org.aibi.report.template.ReportInvalidReason.SOURCE_NOT_FOUND;
import static org.aibi.report.template.ReportInvalidReason.TEMPLATE_VERSION_UNSUPPORTED;
import static org.aibi.report.template.ReportInvalidReason.TOO_MANY_CONDITIONS;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.aibi.common.error.ApiException;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Steps 1 and 2 of openapi {@code ReportTemplate}. */
class TemplateParserTest {

    private static final String TEXT = "'content':{'type':'TEXT','text':'x'}";

    private static List<ReportProblem> problems(JsonNode template) {
        return Templates.problems(() -> TemplateParser.parse(template));
    }

    private static ReportProblem onlyProblem(JsonNode template) {
        List<ReportProblem> problems = problems(template);
        assertThat(problems).hasSize(1);
        return problems.getFirst();
    }

    private static String cell(String id, int row, int column) {
        return "{'id':'" + id + "','row':" + row + ",'column':" + column + "," + TEXT + "}";
    }

    // ---- step 1 ------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"2", "0", "'1'", "null", "1.5", "true", "[]"})
    void anotherVersionIsToldAloneWhateverElseIsWrong(String version) {
        ReportProblem problem = onlyProblem(Templates.json("{'templateVersion':" + version + ",'nonsense':1}"));

        assertThat(problem.reason()).isEqualTo(TEMPLATE_VERSION_UNSUPPORTED);
        assertThat(problem.path()).isEqualTo("templateVersion");
    }

    @Test
    void aMissingVersionIsAMissingField() {
        ObjectNode template = Templates.withCells("");
        template.remove("templateVersion");

        ReportProblem problem = onlyProblem(template);

        assertThat(problem.reason()).isEqualTo(INVALID_STRUCTURE);
        assertThat(problem.path()).isEqualTo("templateVersion");
    }

    @Test
    void sizesOverTheLimitAreTooLargeAndAtTheLimitFine() {
        ObjectNode template = Templates.withCells("").put("rowCount", 200).put("columnCount", 50);
        assertThat(TemplateParser.parse(template).rowCount()).isEqualTo(200);

        assertThat(Templates.tooLarge(() -> TemplateParser.parse(template.deepCopy().put("rowCount", 201))))
                .isEqualTo(new ReportTooLargeDetails(Limit.TEMPLATE_ROWS, 200, null));
        assertThat(Templates.tooLarge(() -> TemplateParser.parse(template.deepCopy().put("columnCount", 51))))
                .isEqualTo(new ReportTooLargeDetails(Limit.TEMPLATE_COLUMNS, 50, null));
        // Before the structure: the unknown field is not told.
        assertThat(Templates.tooLarge(() -> TemplateParser.parse(template.deepCopy().put("rowCount", 201).put("x", 1))))
                .extracting(ReportTooLargeDetails::limit).isEqualTo(Limit.TEMPLATE_ROWS);
    }

    @Test
    void cellsOverTheLimitAreTooLargeAndAtTheLimitFine() {
        String atLimit = IntStream.range(0, 2000).mapToObj(i -> cell("c" + i, i / 50 + 1, i % 50 + 1))
                .collect(Collectors.joining(","));
        assertThat(TemplateParser.parse(large(atLimit)).cells()).hasSize(2000);
        assertThat(Templates.tooLarge(() -> TemplateParser.parse(large(atLimit + "," + cell("more", 100, 1)))))
                .isEqualTo(new ReportTooLargeDetails(Limit.TEMPLATE_CELLS, 2000, null));
    }

    private static ObjectNode large(String cells) {
        return Templates.withCells(cells).put("rowCount", 200).put("columnCount", 50);
    }

    // ---- step 2: structure -------------------------------------------------------------------------

    @Test
    void theTemplateMustBeAnObject() {
        for (JsonNode node : new JsonNode[] {null, JsonNodeFactory.instance.nullNode(),
                JsonNodeFactory.instance.arrayNode(), JsonNodeFactory.instance.stringNode("{}")}) {
            assertThat(onlyProblem(node)).extracting(ReportProblem::path, ReportProblem::reason)
                    .containsExactly("", INVALID_STRUCTURE);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            rowCount    | 0
            rowCount    | 'x'
            rowCount    | 1.5
            rowCount    | null
            columnCount | -1
            sources     | null
            sources     | {}
            cells       | null
            cells       | 'x'
            page        | null
            parameters  | null
            parameters  | {}
            """, quoteCharacter = '"')
    void badFieldsOfTheTemplateItself(String key, String value) {
        ObjectNode template = Templates.withCells("");
        template.set(key, Templates.JSON.readTree(value.replace('\'', '"')));

        assertThat(onlyProblem(template)).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId)
                .containsExactly(key, INVALID_STRUCTURE, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rowCount", "columnCount", "sources", "cells"})
    void missingFieldsOfTheTemplateItself(String key) {
        ObjectNode template = Templates.withCells("");
        template.remove(key);

        assertThat(onlyProblem(template)).extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(key, INVALID_STRUCTURE);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            'name':'a','datasetId':1                                                               | sources[0].id
            'id':'a b','name':'a','datasetId':1                                                    | sources[0].id
            'id':'','name':'a','datasetId':1                                                       | sources[0].id
            'id':'s','datasetId':1                                                                 | sources[0].name
            'id':'s','name':'  ','datasetId':1                                                     | sources[0].name
            'id':'s','name':5,'datasetId':1                                                        | sources[0].name
            'id':'s','name':'a'                                                                    | sources[0].datasetId
            'id':'s','name':'a','datasetId':'1'                                                    | sources[0].datasetId
            'id':'s','name':'a','datasetId':0                                                      | sources[0].datasetId
            'id':'s','name':'a','datasetId':1,'links':null                                         | sources[0].links
            'id':'s','name':'a','datasetId':1,'links':{}                                           | sources[0].links
            'id':'s','name':'a','datasetId':1,'links':['a1']                                       | sources[0].links[0]
            'id':'s','name':'a','datasetId':1,'filters':null                                       | sources[0].filters
            'id':'s','name':'a','datasetId':1,'filters':[1]                                        | sources[0].filters[0]
            'id':'s','name':'a','datasetId':1,'filters':[{'operator':'EQ'}]                        | sources[0].filters[0].fieldId
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1}]                            | sources[0].filters[0].operator
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'LIKE'}]          | sources[0].filters[0].operator
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','values':1}] | sources[0].filters[0].values
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','values':[1,null]}] | sources[0].filters[0].values[1]
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','values':[{}]}] | sources[0].filters[0].values[0]
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','values':[1e999]}] | sources[0].filters[0].values[0]
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','values':[[1]]}] | sources[0].filters[0].values[0]
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','values':[1e2000]}] | sources[0].filters[0].values[0]
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','values':[-1e2000]}] | sources[0].filters[0].values[0]
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','values':[1e-2000]}] | sources[0].filters[0].values[0]
            'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'EQ','parameter':'p'}] | sources[0].filters[0].parameter
            """)
    void badSources(String source, String path) {
        assertThat(onlyProblem(Templates.withSource("{" + source + "}")))
                .extracting(ReportProblem::path, ReportProblem::reason).containsExactly(path, INVALID_STRUCTURE);
    }

    @Test
    void sourceProblemsNameTheSource() {
        assertThat(onlyProblem(Templates.withSource("{'id':'s9','name':'a'}")).sourceId()).isEqualTo("s9");
        assertThat(onlyProblem(Templates.withSource("5"))).extracting(ReportProblem::path, ReportProblem::sourceId)
                .containsExactly("sources[0]", null);
    }

    @Test
    void sourceNamesAndTextsAreMeasuredInCodePoints() {
        String emoji = "\uD83D\uDE00";
        ObjectNode template = Templates.withCells(cell("c1", 1, 1));
        ((ObjectNode) template.at("/sources/0")).put("name", "  " + emoji.repeat(64) + "  ");
        ((ObjectNode) template.at("/cells/0/content")).put("text", emoji.repeat(1000));
        TemplateParser.parse(template);

        ((ObjectNode) template.at("/sources/0")).put("name", emoji.repeat(65));
        ((ObjectNode) template.at("/cells/0/content")).put("text", emoji.repeat(1001));
        assertThat(problems(template)).extracting(ReportProblem::path)
                .containsExactly("sources[0].name", "cells[0].content.text");
    }

    /** What a cell says besides its position, and the path of the problem below {@code cells[0]}. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            'content':{'type':'TEXT','text':'x'},'border':'THIN'                                         | border
            'content':{'type':'TEXT','text':'x'},'rowSpan':0                                             | rowSpan
            'content':{'type':'TEXT','text':'x'},'rowSpan':201                                           | rowSpan
            'content':{'type':'TEXT','text':'x'},'columnSpan':1.5                                        | columnSpan
            'content':{'type':'TEXT','text':'x'},'columnSpan':51                                         | columnSpan
            'content':{'type':'TEXT','text':'x'},'columnSpan':null                                       | columnSpan
            'content':{'type':'TEXT','text':'x'},'expand':'UP'                                           | expand
            'content':{'type':'TEXT','text':'x'},'upParent':null                                         | upParent
            'content':{'type':'TEXT','text':'x'},'upParent':{'mode':'CELL'}                              | upParent.cellId
            'content':{'type':'TEXT','text':'x'},'upParent':{'mode':'NONE','cellId':'c1'}                | upParent.cellId
            'content':{'type':'TEXT','text':'x'},'style':null                                            | style
            'content':{'type':'TEXT','text':'x'},'style':{'color':'red'}                                 | style.color
            'content':{'type':'TEXT','text':'x'},'style':{'align':'MIDDLE'}                              | style.align
            'content':{'type':'TEXT','text':'x'},'style':{'numberFormat':{}}                             | style.numberFormat.type
            'content':{'type':'TEXT','text':'x'},'style':{'numberFormat':{'type':'DATE'}}                | style.numberFormat.type
            'content':{'type':'TEXT','text':'x'},'style':{'numberFormat':{'type':'AUTO','decimals':0}}   | style.numberFormat.decimals
            'content':{'type':'TEXT','text':'x'},'style':{'numberFormat':{'type':'INTEGER','decimals':0}} | style.numberFormat.decimals
            'content':{'type':'TEXT','text':'x'},'style':{'numberFormat':{'type':'DECIMAL','decimals':9}} | style.numberFormat.decimals
            'content':{'type':'TEXT','text':'x'},'style':{'numberFormat':{'type':'PERCENT','decimals':-1}} | style.numberFormat.decimals
            'content':{'type':'TEXT','text':'x'},'style':{'numberFormat':{'type':'PERCENT','grouping':1}} | style.numberFormat.grouping
            'content':{'type':'TEXT','text':'x'},'expand':null                                           | expand
            'content':{'type':'TEXT','text':'x'},'leftParent':null                                       | leftParent
            'content':{'type':'TEXT','text':'x'},'leftParent':'c1'                                       | leftParent
            'content':{'type':'TEXT','text':'x'},'leftParent':{}                                         | leftParent.mode
            'content':{'type':'TEXT','text':'x'},'leftParent':{'mode':'LEFT'}                            | leftParent.mode
            'content':{'type':'TEXT','text':'x'},'leftParent':{'mode':'CELL'}                            | leftParent.cellId
            'content':{'type':'TEXT','text':'x'},'leftParent':{'mode':'CELL','cellId':'%'}               | leftParent.cellId
            'content':{'type':'TEXT','text':'x'},'leftParent':{'mode':'AUTO','cellId':'c1'}              | leftParent.cellId
            'content':{'type':'TEXT','text':'x'},'leftParent':{'mode':'NONE','row':1}                    | leftParent.row
            'expand':'DOWN'                                                                              | content
            'content':[]                                                                                 | content
            'content':{'text':'x'}                                                                       | content.type
            'content':{'type':'CHART','text':'x'}                                                        | content.type
            'content':{'type':'FORMULA'}                                                                 | content.expression
            'content':{'type':'FORMULA','expression':1}                                                  | content.expression
            'content':{'type':'FORMULA','expression':'1','sourceId':'s1'}                                | content.sourceId
            'content':{'type':'text','text':'x'}                                                         | content.type
            'content':{'type':'TEXT'}                                                                    | content.text
            'content':{'type':'TEXT','text':1}                                                           | content.text
            'content':{'type':'TEXT','text':'x','fieldId':1}                                             | content.fieldId
            'content':{'type':'GROUP','fieldId':1}                                                       | content.sourceId
            'content':{'type':'GROUP','sourceId':'s1'}                                                   | content.fieldId
            'content':{'type':'GROUP','sourceId':'s1','fieldId':1,'timeGrain':'HOUR'}                    | content.timeGrain
            'content':{'type':'GROUP','sourceId':'s1','fieldId':1,'timeGrain':null}                      | content.timeGrain
            'content':{'type':'GROUP','sourceId':'s1','fieldId':1,'direction':'UP'}                      | content.direction
            'content':{'type':'GROUP','sourceId':'s1','fieldId':1,'aggregation':'SUM'}                   | content.aggregation
            'content':{'type':'DETAIL','sourceId':'s1','fieldId':1,'sorts':{}}                           | content.sorts
            'content':{'type':'DETAIL','sourceId':'s1','fieldId':1,'sorts':[{'fieldId':1}]}              | content.sorts[0].direction
            'content':{'type':'DETAIL','sourceId':'s1','fieldId':1,'sorts':[{'direction':'ASC'}]}        | content.sorts[0].fieldId
            'content':{'type':'DETAIL','sourceId':'s1','fieldId':1,'direction':'ASC'}                    | content.direction
            'content':{'type':'VALUE','sourceId':'s1','fieldId':1,'timeGrain':'DAY'}                     | content.timeGrain
            'content':{'type':'AGGREGATE','sourceId':'s1','fieldId':1}                                   | content.aggregation
            'content':{'type':'AGGREGATE','sourceId':'s1','fieldId':1,'aggregation':'MEDIAN'}            | content.aggregation
            """)
    void badCells(String rest, String path) {
        assertThat(onlyProblem(Templates.withCells("{'id':'c1','row':2,'column':3," + rest + "}")))
                .extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId)
                .containsExactly("cells[0]." + path, INVALID_STRUCTURE, "c1");
    }

    private static ObjectNode withFormula(String expression) {
        ObjectNode template = Templates.withCells("{'id':'f','row':2,'column':3,'content':{'type':'FORMULA'}},"
                + cell("later", 1, 1));
        ((ObjectNode) template.at("/cells/0/content")).put("expression", expression);
        return template;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            1 +                    | FORMULA_SYNTAX
            ``                     | FORMULA_SYNTAX
            {gone} + {later} +     | FORMULA_SYNTAX
            {later} + {gone}       | REFERENCE_NOT_FOUND
            RUNNING({later},{gone})| REFERENCE_NOT_FOUND
            """)
    void aFormulaIsReadFirstAndThenItsReferencesAreLookedUp(String expression, ReportInvalidReason reason) {
        assertThat(onlyProblem(withFormula(expression)))
                .extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId)
                .containsExactly("cells[0].content.expression", reason, "f");
        TemplateParser.parse(withFormula("{later} + 1"));
    }

    /** The position is that of the name in the user interface: A1 has two characters, a deleted cell keeps its ID. */
    @Test
    void theMessageOfAMissingReferenceSaysWhere() {
        assertThat(onlyProblem(withFormula("{later} + {gone}")).message())
                .isEqualTo("C2 的公式第 6 个字符处引用的格子不存在，可能已经删掉了，请重新选择");
        assertThat(onlyProblem(withFormula("{later} + {gone} + ?")).message()).contains("第 15 个字符");
    }

    /** Which cell has the missing ID is not known, and it may be this one. */
    @Test
    void aMissingReferenceIsNotToldWhileAnotherCellHasNoReadableId() {
        ObjectNode template = withFormula("{gone}");
        ((ObjectNode) template.at("/cells/1")).remove("id");

        assertThat(onlyProblem(template)).extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("cells[1].id", INVALID_STRUCTURE);
    }

    @Test
    void aFormulaWithANulCharacterOrOfAHugeSizeIsNoStructure() {
        assertThat(onlyProblem(withFormula("\"a\u0000")).reason()).isEqualTo(INVALID_STRUCTURE);
        assertThat(onlyProblem(withFormula("1".repeat(TemplateParser.MAX_EXPRESSION_LENGTH + 1))).reason())
                .isEqualTo(INVALID_STRUCTURE);
        assertThat(onlyProblem(withFormula("1".repeat(TemplateParser.MAX_EXPRESSION_LENGTH))).reason())
                .isEqualTo(ReportInvalidReason.FORMULA_SYNTAX);
    }

    @Test
    void cellsWithoutAReadablePositionOrId() {
        List<ReportProblem> problems = problems(Templates.withCells("5,{'id':'c1','row':0,'column':1," + TEXT + "},"
                + "{'row':1,'column':2," + TEXT + "}"));

        // By row and column, last those without.
        assertThat(problems).extracting(ReportProblem::path)
                .containsExactly("cells[2].id", "cells[0]", "cells[1].row");
        assertThat(problems).extracting(ReportProblem::cellId).containsExactly(null, null, "c1");
        assertThat(problems.getFirst().message()).contains("B1");
        assertThat(problems.get(1).message()).contains("第 1 个格子");
    }

    @Test
    void anUnknownKeyIsNotRepeatedWhenItCouldBeAnything() {
        String key = "k".repeat(5000);
        ObjectNode template = Templates.withCells("");
        template.put(key, 1);

        ReportProblem problem = onlyProblem(template);

        assertThat(problem.path()).isEmpty();
        assertThat(problem.message()).doesNotContain("kkk");
    }

    @Test
    void moreThanThreeSortKeysAndTheSameTwice() {
        String sorts = "{'id':'c1','row':1,'column':1,'expand':'DOWN','content':{'type':'DETAIL','sourceId':'s1',"
                + "'fieldId':1,'sorts':[%s]}}";
        String four = IntStream.rangeClosed(1, 4).mapToObj(i -> "{'fieldId':" + i + ",'direction':'ASC'}")
                .collect(Collectors.joining(","));
        assertThat(onlyProblem(Templates.withCells(sorts.formatted(four))))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("cells[0].content.sorts", INVALID_STRUCTURE);
        assertThat(onlyProblem(Templates.withCells(sorts.formatted(
                "{'fieldId':7,'direction':'ASC'},{'fieldId':7,'direction':'DESC'}"))))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("cells[0].content.sorts[1].fieldId", DUPLICATE);
        // None at all is SORT_REQUIRED, a later step.
        TemplateParser.parse(Templates.withCells(sorts.formatted("")));
    }

    // ---- step 2: duplicates, positions, references ---------------------------------------------------

    @Test
    void atMostTenSourcesWithIdsAndNamesOfTheirOwn() {
        String ten = IntStream.rangeClosed(1, 10).mapToObj(i -> "{'id':'s" + i + "','name':'n" + i + "','datasetId':1}")
                .collect(Collectors.joining(","));
        assertThat(TemplateParser.parse(Templates.withSource(ten)).sources()).hasSize(10);

        assertThat(problems(Templates.withSource(ten + ",{'id':'s1','name':' n2 ','datasetId':1}")))
                .extracting(problem -> problem.path() + " " + problem.reason())
                .containsExactly("sources INVALID_STRUCTURE", "sources[10].id DUPLICATE", "sources[10].name DUPLICATE");
    }

    // ---- links: checked once the cells are known ----------------------------------------------------

    /** Cell g is a GROUP of s1, h one of s2, t a text; s2 has these links. */
    private static ObjectNode linked(String links) {
        return Templates.withSources("{'id':'s1','name':'a','datasetId':1},{'id':'s2','name':'b','datasetId':2,'links':["
                + links + "]}", GROUP.formatted("g", 1, "s1") + "," + GROUP.formatted("h", 2, "s2") + "," + cell("t", 3, 1));
    }

    private static final String GROUP = "{'id':'%s','row':%d,'column':1,'expand':'DOWN',"
            + "'content':{'type':'GROUP','sourceId':'%s','fieldId':1,'direction':'ASC'}}";

    @Test
    void linksAreRead() {
        assertThat(TemplateParser.parse(linked("{'fieldId':7,'cellId':'g'}")).sources().get(1).links())
                .containsExactly(new ReportTemplate.SourceLink(7, "g"));
        assertThat(TemplateParser.parse(linked("")).sources().get(1).links()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            {'cellId':'g'}                                      | links[0].fieldId | INVALID_STRUCTURE |
            {'fieldId':0,'cellId':'g'}                          | links[0].fieldId | INVALID_STRUCTURE |
            {'fieldId':7}                                       | links[0].cellId  | INVALID_STRUCTURE |
            {'fieldId':7,'cellId':'g','x':1}                    | links[0].x       | INVALID_STRUCTURE |
            {'fieldId':7,'cellId':'g'},{'fieldId':8,'cellId':'g'} | links[1].cellId  | DUPLICATE         |
            {'fieldId':7,'cellId':'nope'}                       | links[0].cellId  | LINK_INVALID      |
            {'fieldId':7,'cellId':'t'}                          | links[0].cellId  | LINK_INVALID      | t
            {'fieldId':7,'cellId':'g'},{'fieldId':7,'cellId':'h'} | links[1].cellId  | LINK_INVALID      | h
            """)
    void badLinks(String links, String path, ReportInvalidReason reason, String related) {
        assertThat(onlyProblem(linked(links))).extracting(ReportProblem::path, ReportProblem::reason,
                ReportProblem::sourceId, ReportProblem::cellId, ReportProblem::relatedCellId)
                .containsExactly("sources[1]." + path, reason, "s2", null, related);
    }

    @Test
    void atMostTwentyLinks() {
        String groups = IntStream.rangeClosed(1, 21).mapToObj(i -> GROUP.formatted("g" + i, i, "s1"))
                .collect(Collectors.joining(","));
        for (int count : new int[] {20, 21}) {
            ObjectNode template = Templates.withSources("{'id':'s1','name':'a','datasetId':1},{'id':'s2','name':'b',"
                    + "'datasetId':2,'links':[" + IntStream.rangeClosed(1, count)
                            .mapToObj(i -> "{'fieldId':7,'cellId':'g" + i + "'}").collect(Collectors.joining(",")) + "]}",
                    groups).put("rowCount", 21);
            if (count == 20) {
                assertThat(TemplateParser.parse(template).sources().get(1).links()).hasSize(20);
            } else {
                assertThat(onlyProblem(template)).extracting(ReportProblem::path, ReportProblem::reason)
                        .containsExactly("sources[1].links", INVALID_STRUCTURE);
            }
        }
    }

    /** One mistake, one problem: whether the link is right cannot be told from a cell that is broken itself. */
    @Test
    void aLinkToABrokenOrAmbiguousCellIsNoProblemOfItsOwn() {
        ObjectNode broken = linked("{'fieldId':7,'cellId':'g'}");
        ((ObjectNode) broken.at("/cells/0/content")).remove("fieldId");
        assertThat(onlyProblem(broken).path()).isEqualTo("cells[0].content.fieldId");

        ObjectNode twice = linked("{'fieldId':7,'cellId':'t'}");
        ((ObjectNode) twice.at("/cells/0")).put("id", "t");
        assertThat(onlyProblem(twice).path()).isEqualTo("cells[2].id");

        ObjectNode unnamed = linked("{'fieldId':7,'cellId':'g'}");
        ((ObjectNode) unnamed.at("/cells/0")).remove("id");
        assertThat(onlyProblem(unnamed).path()).isEqualTo("cells[0].id");
    }

    @Test
    void duplicateCellIdsAndPositions() {
        assertThat(onlyProblem(Templates.withCells(cell("c1", 1, 1) + "," + cell("c1", 1, 2))))
                .extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId)
                .containsExactly("cells[1].id", DUPLICATE, "c1");
        assertThat(onlyProblem(Templates.withCells(cell("c1", 1, 1) + "," + cell("c2", 1, 1))))
                .extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId,
                        ReportProblem::relatedCellId)
                .containsExactly("cells[1]", DUPLICATE, "c2", "c1");
    }

    /** Reported at the later one in the list, with the first by row and column of those it covers. */
    @Test
    void mergedCellsThatOverlap() {
        String merged = cell("m", 2, 2).replace("'column':2", "'column':2,'rowSpan':2,'columnSpan':3");

        assertThat(onlyProblem(Templates.withCells(merged + "," + cell("inside", 3, 4) + "," + cell("beside", 3, 5)
                + "," + cell("below", 4, 2)))).satisfies(problem -> {
                    assertThat(problem).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId,
                            ReportProblem::relatedCellId).containsExactly("cells[1]", DUPLICATE, "inside", "m");
                    assertThat(problem.message()).contains("D3").contains("B2");
                });
        assertThat(onlyProblem(Templates.withCells(cell("b", 3, 3) + "," + cell("a", 2, 4) + "," + merged)))
                .extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId,
                        ReportProblem::relatedCellId).containsExactly("cells[2]", DUPLICATE, "m", "a");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            {'mode':'ROWS','to':4}           | from
            {'mode':'ROWS','from':0,'to':4}  | from
            {'mode':'ROWS','from':1,'to':11} | to
            {'mode':'ROWS','from':5,'to':4}  | to
            """)
    void anOutOfGridHeaderEndIsReportedEvenWhenTheRangeIsInvalid(String headerRows, String invalidKey) {
        ObjectNode template = Templates.withCells("").put("rowCount", 3);
        template.putObject("page").set("headerRows", Templates.json(headerRows));

        List<ReportProblem> errors = problems(template);
        assertThat(errors).extracting(ReportProblem::path)
                .containsExactly("page.headerRows." + invalidKey, "page.headerRows.to");
        assertThat(errors).extracting(ReportProblem::reason).containsExactly(INVALID_STRUCTURE, OUT_OF_GRID);
    }

    @Test
    void columnWidths() {
        assertThat(widthProblems("{'column':1,'width':40},{'column':5,'width':800}")).isEmpty();
        assertThat(widthProblems("{'column':1,'width':39},{'column':2,'width':801},{'column':0,'width':100},"
                + "{'column':51,'width':100},{'column':3},{'column':4,'width':100,'unit':'px'},5"))
                .containsExactlyInAnyOrder("columnWidths[0].width INVALID_STRUCTURE", "columnWidths[1].width INVALID_STRUCTURE",
                        "columnWidths[2].column INVALID_STRUCTURE", "columnWidths[3].column INVALID_STRUCTURE",
                        "columnWidths[4].width INVALID_STRUCTURE", "columnWidths[5].unit INVALID_STRUCTURE",
                        "columnWidths[6] INVALID_STRUCTURE");
        assertThat(widthProblems("{'column':2,'width':100},{'column':2,'width':120},{'column':6,'width':100}"))
                .containsExactly("columnWidths[1].column DUPLICATE", "columnWidths[2].column OUT_OF_GRID");
        assertThat(widthProblems(IntStream.range(0, 51).mapToObj(i -> "{'column':1,'width':100}")
                .collect(Collectors.joining(",")))).first().isEqualTo("columnWidths INVALID_STRUCTURE");

        ObjectNode notAList = Templates.withCells("");
        notAList.putObject("columnWidths");
        assertThat(onlyProblem(notAList)).extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("columnWidths", INVALID_STRUCTURE);
    }

    private static List<String> widthProblems(String widths) {
        ObjectNode template = Templates.withCells("");
        template.set("columnWidths", Templates.json("{'a':[" + widths + "]}").get("a"));
        try {
            TemplateParser.parse(template);
            return List.of();
        } catch (ApiException e) {
            return ((ReportInvalidDetails) e.details()).problems().stream()
                    .map(problem -> problem.path() + " " + problem.reason()).toList();
        }
    }

    @Test
    void mergedCellsMustEndInsideTheGridToo() {
        String wide = cell("c1", 1, 4).replace("'column':4", "'column':4,'columnSpan':%d");
        TemplateParser.parse(Templates.withCells(wide.formatted(2)));
        assertThat(onlyProblem(Templates.withCells(wide.formatted(3))).reason()).isEqualTo(OUT_OF_GRID);
        String tall = cell("c1", 5, 1).replace("'column':1", "'column':1,'rowSpan':2");
        assertThat(onlyProblem(Templates.withCells(tall)).reason()).isEqualTo(OUT_OF_GRID);
        // The largest row number there can be, and more: no overflow.
        assertThat(onlyProblem(Templates.withCells(tall.replace("'row':5", "'row':2147483647"))).reason())
                .isEqualTo(OUT_OF_GRID);
    }

    @Test
    void cellsOutsideTheGrid() {
        String huge = cell("c3", 1, 1).replace("'row':1", "'row':99999999999");

        assertThat(problems(Templates.withCells(cell("c1", 6, 1) + "," + cell("c2", 1, 6) + "," + huge + ","
                + cell("c4", 5, 5))))
                .extracting(problem -> problem.cellId() + " " + problem.path() + " " + problem.reason())
                .containsExactly("c2 cells[1] " + OUT_OF_GRID, "c1 cells[0] " + OUT_OF_GRID,
                        "c3 cells[2] " + OUT_OF_GRID);
    }

    @Test
    void unknownSourcesAndParents() {
        String bound = "{'id':'c1','row':1,'column':1,'content':{'type':'VALUE','sourceId':'s2','fieldId':1}}";
        String child = "{'id':'c2','row':1,'column':2,'leftParent':{'mode':'CELL','cellId':'%s'}," + TEXT + "}";

        assertThat(problems(Templates.withCells(bound + "," + child.formatted("gone"))))
                .extracting(problem -> problem.path() + " " + problem.reason())
                .containsExactly("cells[0].content.sourceId " + SOURCE_NOT_FOUND,
                        "cells[1].leftParent.cellId " + PARENT_NOT_FOUND);
        assertThat(onlyProblem(Templates.withCells(child.formatted("gone").replace("leftParent", "upParent"))))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("cells[0].upParent.cellId", PARENT_NOT_FOUND);
        // The parent may come after the cell.
        TemplateParser.parse(Templates.withCells(child.formatted("c3") + "," + cell("c3", 2, 1)));
    }

    /** Otherwise every cell would be reported because one ID is misspelled. */
    @Test
    void nothingIsMissingWhileAnIdCannotBeRead() {
        ObjectNode template = Templates.withCells(
                "{'id':'c1','row':1,'column':1,'content':{'type':'VALUE','sourceId':'s1','fieldId':1}},"
                        + "{'id':'c2','row':1,'column':2,'leftParent':{'mode':'CELL','cellId':'c3'}," + TEXT + "},"
                        + "{'id':'c 3','row':2,'column':1," + TEXT + "}");
        ((ObjectNode) template.at("/sources/0")).put("id", "s 1");

        assertThat(problems(template)).extracting(ReportProblem::path).containsExactly("sources[0].id", "cells[2].id");
    }

    @Test
    void atMostFiftyProblemsOnePerCellSourcesFirst() {
        String cells = IntStream.rangeClosed(1, 60)
                .mapToObj(i -> "{'id':'c" + i + "','row':" + (61 - i) + ",'column':1,'a':1,'b':2,'content':5}")
                .collect(Collectors.joining(","));
        ObjectNode template = Templates.withCells(cells).put("rowCount", 60);
        ((ObjectNode) template.at("/sources/0")).put("name", "");

        List<ReportProblem> problems = problems(template);

        assertThat(problems).hasSize(50);
        assertThat(problems.getFirst().path()).isEqualTo("sources[0].name");
        assertThat(problems.subList(1, 50)).extracting(ReportProblem::cellId)
                .isEqualTo(IntStream.range(0, 49).mapToObj(i -> "c" + (60 - i)).toList());
    }

    // ---- conditions --------------------------------------------------------------------------------

    private static final String BOLD = "'style':{'bold':true}";

    private static String withConditions(String id, int row, int column, String conditions) {
        return "{'id':'" + id + "','row':" + row + ",'column':" + column + ",'conditions':" + conditions + "," + TEXT + "}";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            null                                                                        | conditions
            {}                                                                          | conditions
            [null]                                                                      | conditions[0]
            [{'style':{'bold':true}}]                                                   | conditions[0].operator
            [{'operator':'gt','style':{'bold':true}}]                                   | conditions[0].operator
            [{'operator':'IS_EMPTY'}]                                                   | conditions[0].style
            [{'operator':'IS_EMPTY','style':null}]                                      | conditions[0].style
            [{'operator':'IS_EMPTY','style':{}}]                                        | conditions[0].style
            [{'operator':'IS_EMPTY','style':{'bold':null}}]                             | conditions[0].style.bold
            [{'operator':'IS_EMPTY','style':{'bold':'true'}}]                           | conditions[0].style.bold
            [{'operator':'IS_EMPTY','style':{'color':'#C00000','bold':false}}]          | conditions[0].style.bold
            [{'operator':'IS_EMPTY','style':{'color':null}}]                            | conditions[0].style.color
            [{'operator':'IS_EMPTY','style':{'color':'#C0000'}}]                        | conditions[0].style.color
            [{'operator':'IS_EMPTY','style':{'backgroundColor':'#C00000FF'}}]           | conditions[0].style.backgroundColor
            [{'operator':'IS_EMPTY','style':{'fontSize':12}}]                           | conditions[0].style.fontSize
            [{'operator':'IS_EMPTY','style':{'bold':true},'values':null}]               | conditions[0].values
            [{'operator':'EQ','style':{'bold':true},'values':'x'}]                      | conditions[0].values
            [{'operator':'EQ','style':{'bold':true},'values':[null]}]                   | conditions[0].values[0]
            [{'operator':'EQ','style':{'bold':true},'values':[['x']]}]                  | conditions[0].values[0]
            [{'operator':'EQ','style':{'bold':true},'values':[1e400]}]                  | conditions[0].values[0]
            [{'operator':'EQ','style':{'bold':true},'values':[1,2,'x',false]}]          | conditions[0].values[3]
            [{'operator':'IS_EMPTY','style':{'bold':true}},{'operator':'IS_EMPTY','style':{'bold':true},'x':1}] | conditions[1].x
            """)
    void badConditions(String conditions, String path) {
        assertThat(onlyProblem(Templates.withCells(withConditions("c1", 2, 3, conditions))))
                .extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId)
                .containsExactly("cells[0]." + path, INVALID_STRUCTURE, "c1");
    }

    /** Also where there are too many of them, and where the text is one character too long. */
    @Test
    void everyConditionValueIsChecked() {
        ObjectNode template = Templates.withCells(withConditions("c1", 1, 1,
                "[{'operator':'EQ','values':['a','b','c']," + BOLD + "}]"));
        ObjectNode condition = (ObjectNode) template.at("/cells/0/conditions/0");
        // 1000 characters outside of the BMP are 2000 chars.
        condition.putArray("values").add("a").add("b").add("😀".repeat(1000));
        assertThat(TemplateParser.parse(template).cells().getFirst().conditions().getFirst().values()).hasSize(3);

        condition.putArray("values").add("a").add("b").add("😀".repeat(1001));
        assertThat(onlyProblem(template).path()).isEqualTo("cells[0].conditions[0].values[2]");
        condition.putArray("values").add("a").add("b").add("a\u0000");
        assertThat(onlyProblem(template)).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::message)
                .containsExactly("cells[0].conditions[0].values[2]", INVALID_STRUCTURE, "A1：第 1 条条件的值包含不允许的字符");
    }

    @Test
    void sixConditionsAreToldBeforeWhatIsWrongWithThem() {
        ReportProblem problem = onlyProblem(Templates.withCells(withConditions("c1", 1, 1, "[1,2,3,4,5,6]")));

        assertThat(problem).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId)
                .containsExactly("cells[0].conditions", TOO_MANY_CONDITIONS, "c1");
        assertThat(onlyProblem(Templates.withCells(withConditions("c1", 1, 1, "[1,2,3,4,5]"))).reason())
                .isEqualTo(INVALID_STRUCTURE);
    }

    /** Sent from the last cell to the first: they are counted by row and column, the path is as sent. */
    @Test
    void atMost500ConditionsOfAllCells() {
        String five = "[" + ("{'operator':'IS_EMPTY'," + BOLD + "},").repeat(4) + "{'operator':'IS_EMPTY'," + BOLD + "}]";
        ObjectNode template = Templates.withCells(IntStream.range(0, 101)
                .mapToObj(i -> withConditions("c" + i, (100 - i) / 10 + 1, (100 - i) % 10 + 1, i == 100 ? "[]" : five))
                .collect(Collectors.joining(","))).put("rowCount", 11).put("columnCount", 10);
        // 500, none in A1.
        assertThat(TemplateParser.parse(template).cells()).hasSize(101);

        ((ObjectNode) template.at("/cells/100")).putArray("conditions").add(template.at("/cells/0/conditions/0"));
        // The last by position is the first one sent.
        assertThat(onlyProblem(template)).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId)
                .containsExactly("cells[0].conditions", TOO_MANY_CONDITIONS, "c0");

        // Only when nothing else is wrong.
        ((ObjectNode) template.at("/sources/0")).put("name", "");
        assertThat(onlyProblem(template).path()).isEqualTo("sources[0].name");
    }

    @Test
    void conditionValuesAreExactAndDoNotShowInToString() {
        ReportTemplate template = TemplateParser.parse(Templates.withCells(withConditions("c1", 1, 1,
                "[{'operator':'EQ','values':['secret',7,0.10,12345678901234567890]," + BOLD + "}]")));

        assertThat(template.cells().getFirst().conditions().getFirst().values()).containsExactly("secret",
                new BigDecimal("7"), new BigDecimal("0.10"), new BigDecimal("12345678901234567890"));
        assertThat(template.toString()).doesNotContain("secret");
    }

    // ---- what is read ------------------------------------------------------------------------------

    @Test
    void readsAnEmptyTemplate() {
        ReportTemplate template = TemplateParser.parse(Templates.json(
                "{'templateVersion':1.0,'rowCount':3,'columnCount':2,'sources':[],'cells':[]}"));

        assertThat(template).isEqualTo(new ReportTemplate(1, 3, 2, List.of(), List.of()));
    }

    @Test
    void filterValuesKeepTheirTypeAndDoNotShowInToString() {
        ReportTemplate template = TemplateParser.parse(Templates.withSource("{'id':'s','name':'a','datasetId':1,'filters':["
                + "{'fieldId':1,'operator':'IN','values':['secret',7,0.10,true,12345678901234567890]},"
                + "{'fieldId':2,'operator':'IS_NULL'}]}"));

        assertThat(template.sources().getFirst().filters().getFirst().values()).containsExactly("secret", 7L,
                new BigDecimal("0.10"), true, new BigDecimal("12345678901234567890"));
        assertThat(template.sources().getFirst().filters().get(1).values()).isEmpty();
        assertThat(template.toString()).doesNotContain("secret");
    }

    @Test
    void cellNamesAreThoseOfASpreadsheet() {
        assertThat(TemplateParser.cellName(4, 3)).isEqualTo("C4");
        assertThat(TemplateParser.cellName(1, 26)).isEqualTo("Z1");
        assertThat(TemplateParser.cellName(1, 27)).isEqualTo("AA1");
        assertThat(TemplateParser.cellName(200, 50)).isEqualTo("AX200");
    }

    @Test
    void rejectsInvalidParametersFiltersWithParametersAndTextParts() {
        // More than 10 parameters -> INVALID_STRUCTURE
        String elevenParams = IntStream.rangeClosed(1, 11)
                .mapToObj(i -> "{'id':'p" + i + "','name':'参数" + i + "','type':'MONTH'}")
                .collect(Collectors.joining(","));
        assertThat(onlyProblem(Templates.json(
                "{'templateVersion':1,'rowCount':1,'columnCount':1,'parameters':[" + elevenParams
                        + "],'sources':[],'cells':[]}")))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("parameters", INVALID_STRUCTURE);

        // Duplicate parameter id & name
        assertThat(problems(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'月份','type':'MONTH'},{'id':'p1','name':' 月份 ','type':'MONTH'}],
                 'sources':[],'cells':[]}""")))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("parameters[1].id", ReportInvalidReason.DUPLICATE),
                        org.assertj.core.groups.Tuple.tuple("parameters[1].name", ReportInvalidReason.DUPLICATE));

        // MONTH with optionSource or valueType -> INVALID_STRUCTURE
        assertThat(onlyProblem(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'月','type':'MONTH','optionSource':{'datasetId':1,'fieldId':1}}],
                 'sources':[],'cells':[]}""")))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("parameters[0].optionSource", INVALID_STRUCTURE);

        assertThat(onlyProblem(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'范围','type':'DATE_RANGE','valueType':'STRING'}],
                 'sources':[],'cells':[]}""")))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("parameters[0].valueType", INVALID_STRUCTURE);

        // Parameter name with NUL
        assertThat(onlyProblem(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'a\\u0000b','type':'MONTH'}],
                 'sources':[],'cells':[]}""")))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("parameters[0].name", INVALID_STRUCTURE);

        // Filter with both parameterId and non-empty values -> INVALID_STRUCTURE
        assertThat(onlyProblem(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'区域','type':'SINGLE_SELECT'}],
                 'sources':[{'id':'s1','name':'订单','datasetId':1,
                   'filters':[{'fieldId':104,'operator':'EQ','parameterId':'p1','values':['华东']}]}],
                 'cells':[]}""")))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("sources[0].filters[0].values", INVALID_STRUCTURE);

        // DateOffset out of [-3660, 3660] -> INVALID_STRUCTURE
        assertThat(onlyProblem(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'月','type':'MONTH'}],
                 'sources':[{'id':'s1','name':'订单','datasetId':1,
                   'filters':[{'fieldId':102,'operator':'BETWEEN','parameterId':'p1',
                               'dateOffset':{'unit':'MONTH','amount':3661}}]}],
                 'cells':[]}""")))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("sources[0].filters[0].dateOffset.amount", INVALID_STRUCTURE);

        // Text with non-empty text AND non-empty parts -> INVALID_STRUCTURE
        assertThat(onlyProblem(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'月','type':'MONTH'}],
                 'sources':[],
                 'cells':[{'id':'c1','row':1,'column':1,'content':{'type':'TEXT','text':'冲突',
                   'parts':[{'type':'PARAMETER','parameterId':'p1'}]}}]}""")))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("cells[0].content.text", INVALID_STRUCTURE);

        // Text parts referencing missing parameter -> PARAMETER_NOT_FOUND
        assertThat(onlyProblem(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,'parameters':[],'sources':[],
                 'cells':[{'id':'c1','row':1,'column':1,'content':{'type':'TEXT','text':'',
                   'parts':[{'type':'PARAMETER','parameterId':'missing'}]}}]}""")))
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::reason)
                .containsExactly("cells[0].content.parts[0].parameterId", "c1",
                        ReportInvalidReason.PARAMETER_NOT_FOUND);
    }
}
