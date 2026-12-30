package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.aibi.query.spec.FilterOperator;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.node.ObjectNode;

/** The stored form of a template (数据模型 §3.15). */
class TemplateNormalizerTest {

    @Test
    void writesDefaultsOutTrimsNamesAndOrdersCells() {
        ObjectNode sent = Templates.json("""
                {'cells':[
                  {'id':'d','row':2,'column':1,'expand':'DOWN','content':{'type':'DETAIL','sourceId':'s1','fieldId':11}},
                  {'id':'b','row':1,'column':2,'leftParent':{'mode':'NONE'},'content':{'text':'','type':'TEXT'}},
                  {'id':'a','row':1,'column':1,'expand':'DOWN','content':{'type':'GROUP','sourceId':'s1','fieldId':10}},
                  {'id':'c','row':1,'column':3,'leftParent':{'mode':'CELL','cellId':'a'},
                   'content':{'type':'GROUP','sourceId':'s1','fieldId':12,'timeGrain':'DAY','direction':'DESC'}},
                  {'id':'e','row':2,'column':2,'content':{'type':'AGGREGATE','sourceId':'s1','fieldId':13,'aggregation':'SUM'}},
                  {'id':'f','row':2,'column':3,'content':{'type':'VALUE','sourceId':'s1','fieldId':14}}],
                 'sources':[{'datasetId':1.0,'id':'s1','name':' 订单 '}],
                 'columnCount':3,'rowCount':2,'templateVersion':1}""");

        assertThat(Templates.JSON.<ObjectNode>valueToTree(Templates.normalized(sent)).toString()).isEqualTo("""
                {'templateVersion':1,'rowCount':2,'columnCount':3,\
                'sources':[{'id':'s1','name':'订单','datasetId':1,'filters':[]}],\
                'cells':[\
                {'id':'a','row':1,'column':1,'expand':'DOWN','leftParent':{'mode':'AUTO'},\
                'content':{'type':'GROUP','sourceId':'s1','fieldId':10,'direction':'ASC'}},\
                {'id':'b','row':1,'column':2,'leftParent':{'mode':'NONE'},'content':{'type':'TEXT','text':''}},\
                {'id':'c','row':1,'column':3,'leftParent':{'mode':'CELL','cellId':'a'},\
                'content':{'type':'GROUP','sourceId':'s1','fieldId':12,'timeGrain':'DAY','direction':'DESC'}},\
                {'id':'d','row':2,'column':1,'expand':'DOWN','leftParent':{'mode':'AUTO'},\
                'content':{'type':'DETAIL','sourceId':'s1','fieldId':11,'sorts':[]}},\
                {'id':'e','row':2,'column':2,'leftParent':{'mode':'AUTO'},\
                'content':{'type':'AGGREGATE','sourceId':'s1','fieldId':13,'aggregation':'SUM'}},\
                {'id':'f','row':2,'column':3,'leftParent':{'mode':'AUTO'},\
                'content':{'type':'VALUE','sourceId':'s1','fieldId':14}}]}""".replace('\'', '"'));
    }

    @Test
    void emptyAndAutoPagesDisappearButExplicitPaperOrientationAndMarginsStay() {
        ObjectNode raw = Templates.withCells("");
        ObjectNode page = raw.putObject("page");
        assertThat(Templates.normalized(raw).page()).isNull();
        page.putObject("headerRows").put("mode", "AUTO");
        assertThat(Templates.normalized(raw).page()).isNull();
        page.put("paper", "A4").put("orientation", "LANDSCAPE")
                .putObject("margins").put("top", 10).put("right", 10).put("bottom", 15).put("left", 10);
        ReportTemplate normalized = Templates.normalized(raw);
        page.remove("headerRows");
        assertThat(Templates.JSON.<ObjectNode>valueToTree(normalized).get("page")).isEqualTo(page);
    }

    @Test
    void filterWithoutValuesGetsAnEmptyList() {
        ReportTemplate template = Templates.normalized(Templates.withSource(
                "{'id':'s','name':'a','datasetId':1,'filters':[{'fieldId':1,'operator':'IS_NULL'}]}"));

        assertThat(Templates.JSON.<ObjectNode>valueToTree(template).at("/sources/0/filters/0/values"))
                .isEqualTo(Templates.JSON.createArrayNode());
    }

    /** White space around a formula goes, the rest stays as written. Nothing else is stored, and nothing printed. */
    @Test
    void aFormulaIsStoredAsWrittenButTrimmed() {
        ReportTemplate template = Templates.normalized(Templates.withCells("{'id':'f','row':1,'column':1,"
                + "'content':{'type':'FORMULA','expression':' \\n(1  +2)*  3\\t\\r '}}"));

        assertThat(Templates.JSON.<ObjectNode>valueToTree(template).at("/cells/0/content"))
                .isEqualTo(Templates.json("{'type':'FORMULA','expression':'(1  +2)*  3'}"));
        assertThat(template.toString()).contains("Formula[***]").doesNotContain("(1");
    }

    /** Their order says nothing, and a source without links looks as it did before there were any. */
    @Test
    void linksAreSortedByCellAndLeftOutWhenThereAreNone() {
        ReportTemplate template = Templates.normalized(Templates.withSources(
                "{'id':'s','name':'a','datasetId':1},{'id':'t','name':'b','datasetId':2,'links':"
                        + "[{'fieldId':7,'cellId':'b'},{'fieldId':8,'cellId':'a'}]}",
                group("b", 1, "s") + "," + group("a", 2, "s")));

        assertThat(Templates.JSON.<ObjectNode>valueToTree(template).get("sources")).hasToString(Templates.json(
                "{'x':[{'id':'s','name':'a','datasetId':1,'filters':[]},{'id':'t','name':'b','datasetId':2,'filters':[],"
                        + "'links':[{'fieldId':8,'cellId':'a'},{'fieldId':7,'cellId':'b'}]}]}").get("x").toString());
        assertThat(Templates.normalized(Templates.JSON.<ObjectNode>valueToTree(template))).isEqualTo(template);
    }

    private static String group(String id, int row, String source) {
        return "{'id':'" + id + "','row':" + row + ",'column':1,'expand':'DOWN','content':{'type':'GROUP','sourceId':'"
                + source + "','fieldId':1,'direction':'ASC'}}";
    }

    /** Their order matters, and numbers are kept as written. */
    @Test
    void conditionsKeepTheirOrderAndGetColorsInUpperCase() {
        ObjectNode sent = Templates.withCells("""
                {'id':'a','row':1,'column':1,'conditions':[
                  {'style':{'bold':true,'color':'#c0ffee'},'values':[1.50,2],'operator':'BETWEEN'},
                  {'operator':'EQ','values':[' b '],'style':{'backgroundColor':'#abcdef'}},
                  {'operator':'IS_EMPTY','values':[],'style':{'bold':true}}],
                 'content':{'type':'TEXT','text':'x'}},
                {'id':'b','row':1,'column':2,'conditions':[],'content':{'type':'TEXT','text':'x'}}""");

        String stored = Templates.JSON.writeValueAsString(Templates.normalized(sent).cells());
        assertThat(stored).isEqualTo("""
                [{'id':'a','row':1,'column':1,'leftParent':{'mode':'AUTO'},'conditions':[\
                {'operator':'BETWEEN','values':[1.50,2],'style':{'color':'#C0FFEE','bold':true}},\
                {'operator':'EQ','values':[' b '],'style':{'backgroundColor':'#ABCDEF'}},\
                {'operator':'IS_EMPTY','style':{'bold':true}}],'content':{'type':'TEXT','text':'x'}},\
                {'id':'b','row':1,'column':2,'leftParent':{'mode':'AUTO'},'content':{'type':'TEXT','text':'x'}}]"""
                .replace('\'', '"'));
    }

    /** UTF-8 bytes of the normal form, not of the request. */
    @Test
    void atMost512KilobytesInUtf8() {
        long empty = TemplateNormalizer.bytes(filteredBy(""));
        int rest = (int) (TemplateNormalizer.MAX_BYTES - empty);
        String atLimit = "中".repeat(rest / 3) + "x".repeat(rest % 3);

        assertThat(TemplateNormalizer.bytes(TemplateNormalizer.normalize(filteredBy(atLimit))))
                .isEqualTo(TemplateNormalizer.MAX_BYTES);
        assertThat(Templates.tooLarge(() -> TemplateNormalizer.normalize(filteredBy(atLimit + "x"))))
                .isEqualTo(new ReportTooLargeDetails(Limit.TEMPLATE_BYTES, 512 * 1024, null));
    }

    /** As jsonb stores them: 6 characters in the request, 301 digits in the database. */
    @Test
    void numbersCountWithAllTheirDigits() {
        ReportTemplate template = TemplateParser.parse(Templates.withSource("{'id':'s','name':'a','datasetId':1,"
                + "'filters':[{'fieldId':1,'operator':'IN','values':[" + "1e300,".repeat(1999) + "1e300]}]}"));

        assertThat(Templates.tooLarge(() -> TemplateNormalizer.normalize(template)).limit())
                .isEqualTo(Limit.TEMPLATE_BYTES);
    }

    private static ReportTemplate filteredBy(String value) {
        return new ReportTemplate(1, 1, 1, List.of(new ReportTemplate.Source("s", "a", 1, List.of(
                new ReportTemplate.Filter(1, FilterOperator.EQ, List.of(value))))), List.of());
    }
}
