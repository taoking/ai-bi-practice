package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Which keys a template is written with, and that what is written can be read again. */
class ReportTemplateJsonTest {

    /**
     * The {@code *_KEYS} of {@code frontend/src/report/compatibility.ts} as of Sprint 1. Any other key makes that
     * designer read-only, so a template that uses nothing newer must not have one.
     */
    private static final Set<String> TEMPLATE_KEYS = Set.of("templateVersion", "rowCount", "columnCount", "sources",
            "cells");
    private static final Set<String> SOURCE_KEYS = Set.of("id", "name", "datasetId", "filters");
    private static final Set<String> FILTER_KEYS = Set.of("fieldId", "operator", "values");
    private static final Set<String> CELL_KEYS = Set.of("id", "row", "column", "expand", "leftParent", "content");
    private static final Set<String> PARENT_KEYS = Set.of("mode", "cellId");
    private static final Set<String> SORT_KEYS = Set.of("fieldId", "direction");

    /** One cell of every content type, a fixed filter and one without values, every kind of left parent. */
    private static final String WITHOUT_PARAMETERS = """
            {'templateVersion':1,'rowCount':2,'columnCount':4,
             'sources':[{'id':'s1','name':'订单','datasetId':1,'filters':[
               {'fieldId':10,'operator':'IN','values':['华东','华北']},{'fieldId':11,'operator':'IS_NULL'}]}],
             'cells':[
               {'id':'t','row':1,'column':1,'content':{'type':'TEXT','text':'标题'}},
               {'id':'g','row':1,'column':2,'expand':'DOWN','content':{'type':'GROUP','sourceId':'s1','fieldId':10}},
               {'id':'m','row':1,'column':3,'expand':'DOWN','leftParent':{'mode':'CELL','cellId':'g'},
                'content':{'type':'GROUP','sourceId':'s1','fieldId':12,'timeGrain':'MONTH','direction':'DESC'}},
               {'id':'a','row':1,'column':4,'content':
                {'type':'AGGREGATE','sourceId':'s1','fieldId':13,'aggregation':'SUM'}},
               {'id':'d','row':2,'column':1,'expand':'DOWN','leftParent':{'mode':'NONE'},'content':
                {'type':'DETAIL','sourceId':'s1','fieldId':11,'sorts':[{'fieldId':11,'direction':'ASC'}]}},
               {'id':'v','row':2,'column':2,'content':{'type':'VALUE','sourceId':'s1','fieldId':14}}]}""";

    private static final String WITH_PARAMETERS = """
            {'templateVersion':1,'rowCount':1,'columnCount':1,
             'parameters':[
               {'id':'p-city','name':'城市','type':'MULTI_SELECT','valueType':'STRING','required':false,
                'optionSource':{'datasetId':1,'fieldId':10},'defaultValue':{'mode':'FIXED','value':['华东']}},
               {'id':'p-month','name':'月份','type':'MONTH','required':true,
                'defaultValue':{'mode':'RELATIVE','preset':'LAST_MONTH'}},
               {'id':'p-range','name':'日期','type':'DATE_RANGE','required':false,
                'defaultValue':{'mode':'FIXED','value':['2026-01-01',null]}}],
             'sources':[{'id':'s1','name':'订单','datasetId':1,'filters':[
               {'fieldId':10,'operator':'IN','values':[],'parameterId':'p-city'},
               {'fieldId':12,'operator':'BETWEEN','values':[],'parameterId':'p-month',
                'dateOffset':{'unit':'YEAR','amount':-1}}]}],
             'cells':[{'id':'t','row':1,'column':1,'leftParent':{'mode':'AUTO'},'content':{'type':'TEXT','text':'',
               'parts':[{'type':'LITERAL','text':'月份：'},{'type':'PARAMETER','parameterId':'p-month'}]}}]}""";

    @Test
    void withoutParametersThereAreOnlyTheKeysOfSprint1() {
        JsonNode written = write(Templates.normalized(Templates.json(WITHOUT_PARAMETERS)));

        assertThat(written.propertyNames()).containsExactlyInAnyOrderElementsOf(TEMPLATE_KEYS);
        assertOnlySprint1Keys(written);
    }

    /** The shared samples, and what a caller sends as empty lists: neither brings a new key. */
    @Test
    void noSprint1SampleGetsANewKey() {
        List<Templates.Sample> samples = Templates.samples("valid", 1);

        assertThat(samples).isNotEmpty()
                .allSatisfy(sample -> assertOnlySprint1Keys(write(Templates.normalized(sample.template()))));

        ObjectNode sent = Templates.withCells(
                "{'id':'t','row':1,'column':1,'content':{'type':'TEXT','text':'标题','parts':[]}}");
        sent.putArray("parameters");
        assertOnlySprint1Keys(write(Templates.normalized(sent)));
    }

    /** What Sprint 2 added, sent but saying nothing, leaves every sample as it is without. */
    @Test
    void unusedNewFieldsAreNotWritten() {
        for (Templates.Sample sample : Templates.samples("valid", 1)) {
            JsonNode expected = write(Templates.normalized(sample.template()));
            ObjectNode sent = sample.template().deepCopy();
            sent.putArray("parameters");
            sent.putArray("columnWidths");
            int i = 0;
            for (JsonNode node : sent.get("cells")) {
                ObjectNode cell = ((ObjectNode) node).put("rowSpan", 1).put("columnSpan", 1);
                cell.putObject("upParent").put("mode", "AUTO");
                ObjectNode style = cell.putObject("style");
                if (i++ % 2 == 0) {
                    style.putObject("numberFormat").put("type", "AUTO").put("grouping", true);
                }
            }

            assertThat(write(Templates.normalized(sent))).as(sample.name()).isEqualTo(expected);
        }
    }

    /** Stored before there were parameters, or written now without any: the same template either way. */
    @Test
    void readsATemplateWithoutTheNewKeys() {
        ReportTemplate template = Templates.normalized(Templates.json(WITHOUT_PARAMETERS));

        assertThat(template.parameters()).isEmpty();
        ReportTemplate read = Templates.normalized(write(template));
        assertThat(read).isEqualTo(template);
        assertThat(read.parameters()).isEmpty();
        assertThat(((ReportTemplate.Text) read.cells().getFirst().content()).parts()).isEmpty();
        assertThat(read.sources().getFirst().filters()).allSatisfy(filter -> {
            assertThat(filter.parameterId()).isNull();
            assertThat(filter.dateOffset()).isNull();
        });
    }

    @Test
    void parametersPartsAndOffsetsAreWrittenAndReadAgain() {
        ObjectNode sent = Templates.json(WITH_PARAMETERS);
        ReportTemplate template = Templates.normalized(sent);

        // Sent in the normal form already, so written as sent, key for key.
        JsonNode written = write(template);
        assertThat(written).isEqualTo(sent);
        assertThat(Templates.normalized(written)).isEqualTo(template);
    }

    @Test
    void widthsSpansUpParentsAndStylesAreWrittenAndReadAgain() {
        ObjectNode sent = Templates.json("""
                {'templateVersion':1,'rowCount':3,'columnCount':3,
                 'columnWidths':[{'column':1,'width':40},{'column':3,'width':120}],
                 'sources':[{'id':'s1','name':'订单','datasetId':1,'filters':[]}],
                 'cells':[
                   {'id':'g','row':1,'column':2,'columnSpan':2,'expand':'RIGHT','leftParent':{'mode':'AUTO'},
                    'content':{'type':'GROUP','sourceId':'s1','fieldId':10,'direction':'ASC'}},
                   {'id':'t','row':2,'column':1,'rowSpan':2,'leftParent':{'mode':'AUTO'},'upParent':{'mode':'NONE'},
                    'style':{'align':'CENTER'},'content':{'type':'TEXT','text':'x'}},
                   {'id':'a','row':2,'column':3,'leftParent':{'mode':'AUTO'},'upParent':{'mode':'CELL','cellId':'g'},
                    'style':{'numberFormat':{'type':'DECIMAL','decimals':0,'grouping':false},'align':'LEFT'},
                    'content':{'type':'AGGREGATE','sourceId':'s1','fieldId':13,'aggregation':'SUM'}},
                   {'id':'b','row':3,'column':3,'leftParent':{'mode':'AUTO'},'upParent':{'mode':'CELL','cellId':'g'},
                    'style':{'numberFormat':{'type':'PERCENT'}},
                    'content':{'type':'AGGREGATE','sourceId':'s1','fieldId':13,'aggregation':'AVG'}}]}""");
        ReportTemplate template = Templates.normalized(sent);

        assertThat(write(template)).isEqualTo(sent);
        assertThat(Templates.normalized(write(template))).isEqualTo(template);

        // Widths by column, whatever the order sent.
        ObjectNode reversed = sent.deepCopy();
        reversed.putArray("columnWidths").add(sent.at("/columnWidths/1")).add(sent.at("/columnWidths/0"));
        assertThat(Templates.normalized(reversed)).isEqualTo(template);
    }

    /** Through text, as it goes into and comes out of the database. */
    private static JsonNode write(ReportTemplate template) {
        return Templates.JSON.readTree(Templates.JSON.writeValueAsString(template));
    }

    private static void assertOnlySprint1Keys(JsonNode template) {
        assertKeys(template, TEMPLATE_KEYS);
        for (JsonNode source : template.get("sources")) {
            assertKeys(source, SOURCE_KEYS);
            source.get("filters").forEach(filter -> assertKeys(filter, FILTER_KEYS));
        }
        for (JsonNode cell : template.get("cells")) {
            assertKeys(cell, CELL_KEYS);
            assertKeys(cell.get("leftParent"), PARENT_KEYS);
            JsonNode content = cell.get("content");
            assertKeys(content, contentKeys(content.get("type").asString()));
            if (content.has("sorts")) {
                content.get("sorts").forEach(sort -> assertKeys(sort, SORT_KEYS));
            }
        }
    }

    private static Set<String> contentKeys(String type) {
        return switch (type) {
            case "TEXT" -> Set.of("type", "text");
            case "GROUP" -> Set.of("type", "sourceId", "fieldId", "timeGrain", "direction");
            case "DETAIL" -> Set.of("type", "sourceId", "fieldId", "sorts");
            case "VALUE" -> Set.of("type", "sourceId", "fieldId");
            case "AGGREGATE" -> Set.of("type", "sourceId", "fieldId", "aggregation");
            default -> throw new AssertionError(type);
        };
    }

    /** No unknown key, and no {@code null}: the designer takes a {@code null} for a value it does not know. */
    private static void assertKeys(JsonNode node, Set<String> known) {
        assertThat(known).as(node.toString()).containsAll(new HashSet<>(node.propertyNames()));
        assertThat(node.values()).as(node.toString()).noneMatch(JsonNode::isNull);
    }
}
