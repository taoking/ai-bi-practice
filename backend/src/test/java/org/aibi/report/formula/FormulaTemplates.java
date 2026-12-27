package org.aibi.report.formula;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aibi.report.template.Templates;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Templates on dataset 1 of the samples to put formulas in. Those are given as pairs, a place and a formula as the user
 * sees it: {@code "E3", "C3 / C4"}. The cell at {@code C3} has the ID {@code c-c3}. A formula takes the place of a cell
 * that is there already.
 */
public final class FormulaTemplates {

    private static final Pattern CELL_NAME = Pattern.compile("(?<![A-Za-z0-9_])([A-Z])([0-9]+)(?![A-Za-z0-9_])");
    private static final String GROUP = "'expand':'DOWN','content':{'type':'GROUP','sourceId':'s1',";

    private FormulaTemplates() {
    }

    public static String id(String cellName) {
        return "c-" + cellName.toLowerCase(Locale.ROOT);
    }

    /** As stored: {@code {c-c3} / {c-c4}}. */
    public static String expression(String formula) {
        return CELL_NAME.matcher(formula).replaceAll(match -> "{" + id(match.group()) + "}");
    }

    /**
     * Region (A3) and city (B3) with totals by city in row 3, by region in row 4 and of everything in row 5. Formulas in
     * row 4 belong to the region.
     */
    public static ObjectNode twoLevels(String... formulas) {
        return template(5, """
                A1: 'content':{'type':'TEXT','text':'标题'}
                A3: %1$s'fieldId':104}
                B3: %1$s'fieldId':105}
                C3: %2$s'fieldId':110,'aggregation':'SUM'}
                D3: %2$s'fieldId':107,'aggregation':'COUNT_DISTINCT'}
                K3: %2$s'fieldId':101,'aggregation':'COUNT'}
                L3: %2$s'fieldId':109,'aggregation':'SUM'}
                M3: %2$s'fieldId':110,'aggregation':'MAX'}
                N3: 'content':{'type':'VALUE','sourceId':'s1','fieldId':109}
                B4: 'content':{'type':'TEXT','text':'小计'}
                C4: %3$s,%2$s'fieldId':110,'aggregation':'SUM'}
                K4: %3$s,%2$s'fieldId':101,'aggregation':'COUNT'}
                L4: %3$s,%2$s'fieldId':109,'aggregation':'SUM'}
                C5: %2$s'fieldId':110,'aggregation':'SUM'}
                L5: %2$s'fieldId':109,'aggregation':'SUM'}
                """, Map.of("4", "'leftParent':{'mode':'CELL','cellId':'c-a3'}"), formulas);
    }

    /** Regions (A4) down and quarters (C2) to the right. Formulas in column D belong to the quarter. */
    public static ObjectNode crosstab(String... formulas) {
        return template(5, """
                A1: 'content':{'type':'TEXT','text':'标题'}
                C2: 'expand':'RIGHT','content':{'type':'GROUP','sourceId':'s1','fieldId':102,'timeGrain':'QUARTER'}
                A4: %1$s'fieldId':104}
                C4: %2$s'fieldId':110,'aggregation':'SUM'}
                C5: %2$s'fieldId':110,'aggregation':'SUM'}
                F5: %2$s'fieldId':110,'aggregation':'SUM'}
                """, Map.of("D", "'upParent':{'mode':'CELL','cellId':'c-c2'}"), formulas);
    }

    /** Regions in row 3 and, below them and independent of them, cities in row 5; row 7 has the totals of everything. */
    public static ObjectNode twoBlocks(String... formulas) {
        return template(7, """
                A1: 'content':{'type':'TEXT','text':'标题'}
                A3: %1$s'fieldId':104}
                C3: %2$s'fieldId':110,'aggregation':'SUM'}
                D3: %2$s'fieldId':109,'aggregation':'SUM'}
                A5: %1$s'fieldId':105}
                C5: %2$s'fieldId':110,'aggregation':'SUM'}
                D5: %2$s'fieldId':109,'aggregation':'SUM'}
                C7: %2$s'fieldId':110,'aggregation':'SUM'}
                D7: %2$s'fieldId':109,'aggregation':'SUM'}
                """, Map.of(), formulas);
    }

    /** City (A2), its orders (B2) with quantity (C2) and amount (D2); row 3 is below everything. */
    public static ObjectNode detailRows(String... formulas) {
        return template(3, """
                A1: 'content':{'type':'TEXT','text':'标题'}
                A2: %1$s'fieldId':105}
                B2: 'expand':'DOWN','content':{'type':'DETAIL','sourceId':'s1','fieldId':101,\
                'sorts':[{'fieldId':101,'direction':'ASC'}]}
                C2: 'content':{'type':'VALUE','sourceId':'s1','fieldId':109}
                D2: 'content':{'type':'VALUE','sourceId':'s1','fieldId':110}
                """, Map.of(), formulas);
    }

    /**
     * Region (A2), city (B2) and its orders (C2) with quantity (D2) and amount (E2), as in T1; totals by city in row 3, by
     * region in row 4 and of everything in row 5. Formulas in rows 3 and 4 belong to the city and the region.
     */
    public static ObjectNode threeLevelsDown(String... formulas) {
        String ofCity = "'leftParent':{'mode':'CELL','cellId':'c-b2'}";
        String ofRegion = "'leftParent':{'mode':'CELL','cellId':'c-a2'}";
        return template(5, """
                A1: 'content':{'type':'TEXT','text':'标题'}
                A2: %1$s'fieldId':104}
                B2: %1$s'fieldId':105}
                C2: 'expand':'DOWN','content':{'type':'DETAIL','sourceId':'s1','fieldId':101,\
                'sorts':[{'fieldId':101,'direction':'ASC'}]}
                D2: 'content':{'type':'VALUE','sourceId':'s1','fieldId':109}
                E2: 'content':{'type':'VALUE','sourceId':'s1','fieldId':110}
                D3: ofCity,%2$s'fieldId':109,'aggregation':'SUM'}
                E3: ofCity,%2$s'fieldId':110,'aggregation':'SUM'}
                D4: ofRegion,%2$s'fieldId':109,'aggregation':'SUM'}
                E4: ofRegion,%2$s'fieldId':110,'aggregation':'SUM'}
                D5: %2$s'fieldId':109,'aggregation':'SUM'}
                E5: %2$s'fieldId':110,'aggregation':'SUM'}
                """.replace("ofCity", ofCity).replace("ofRegion", ofRegion), Map.of("3", ofCity, "4", ofRegion), formulas);
    }

    /**
     * Region (B2), city (B3) and quarter (B4) to the right with amounts in row 5 and quantities in row 6; totals by city in
     * column C, by region in column D and of everything in column E. Formulas in columns C and D belong to those.
     */
    public static ObjectNode threeLevelsAcross(String... formulas) {
        String ofCity = "'upParent':{'mode':'CELL','cellId':'c-b3'}";
        String ofRegion = "'upParent':{'mode':'CELL','cellId':'c-b2'}";
        return template(12, """
                A1: 'content':{'type':'TEXT','text':'标题'}
                B2: 'expand':'RIGHT','content':{'type':'GROUP','sourceId':'s1','fieldId':104}
                B3: 'expand':'RIGHT','content':{'type':'GROUP','sourceId':'s1','fieldId':105}
                B4: 'expand':'RIGHT','content':{'type':'GROUP','sourceId':'s1','fieldId':102,'timeGrain':'QUARTER'}
                B5: %2$s'fieldId':110,'aggregation':'SUM'}
                B6: %2$s'fieldId':109,'aggregation':'SUM'}
                C5: ofCity,%2$s'fieldId':110,'aggregation':'SUM'}
                C6: ofCity,%2$s'fieldId':109,'aggregation':'SUM'}
                D5: ofRegion,%2$s'fieldId':110,'aggregation':'SUM'}
                D6: ofRegion,%2$s'fieldId':109,'aggregation':'SUM'}
                E5: %2$s'fieldId':110,'aggregation':'SUM'}
                E6: %2$s'fieldId':109,'aggregation':'SUM'}
                """.replace("ofCity", ofCity).replace("ofRegion", ofRegion), Map.of("C", ofCity, "D", ofRegion), formulas);
    }

    /**
     * Region (A4) and city (B4) down, year (C2) and quarter (C3) to the right. Row 4 is by city, row 5 by region and row 6 of
     * everything; columns C and D are by quarter, E and F by year and those from G on of everything.
     */
    public static ObjectNode twoLevelsBothWays(String... formulas) {
        String ofRegion = "'leftParent':{'mode':'CELL','cellId':'c-a4'}";
        String ofYear = "'upParent':{'mode':'CELL','cellId':'c-c2'}";
        return template(6, """
                A1: 'content':{'type':'TEXT','text':'标题'}
                C2: 'expand':'RIGHT','content':{'type':'GROUP','sourceId':'s1','fieldId':102,'timeGrain':'YEAR'}
                C3: 'expand':'RIGHT','content':{'type':'GROUP','sourceId':'s1','fieldId':102,'timeGrain':'QUARTER'}
                A4: %1$s'fieldId':104}
                B4: %1$s'fieldId':105}
                C4: %2$s'fieldId':110,'aggregation':'SUM'}
                C5: ofRegion,%2$s'fieldId':110,'aggregation':'SUM'}
                C6: %2$s'fieldId':110,'aggregation':'SUM'}
                E4: ofYear,%2$s'fieldId':110,'aggregation':'SUM'}
                E5: ofRegion,ofYear,%2$s'fieldId':110,'aggregation':'SUM'}
                E6: ofYear,%2$s'fieldId':110,'aggregation':'SUM'}
                G4: %2$s'fieldId':110,'aggregation':'SUM'}
                G5: ofRegion,%2$s'fieldId':110,'aggregation':'SUM'}
                G6: %2$s'fieldId':110,'aggregation':'SUM'}
                """.replace("ofRegion", ofRegion).replace("ofYear", ofYear), Map.of("5", ofRegion, "D",
                "'upParent':{'mode':'CELL','cellId':'c-c3'}", "F", ofYear), formulas);
    }

    /** A detail row by month (F1) with a value of each type, and H1 a text cell. Formulas in row 1 belong to the detail. */
    public static ObjectNode types(String... formulas) {
        return template(9, """
                F1: 'leftParent':{'mode':'NONE'},%1$s'fieldId':103,'timeGrain':'MONTH'}
                A1: 'leftParent':{'mode':'CELL','cellId':'c-f1'},'expand':'DOWN','content':{'type':'DETAIL',\
                'sourceId':'s1','fieldId':104,'sorts':[{'fieldId':101,'direction':'ASC'}]}
                B1: 'content':{'type':'VALUE','sourceId':'s1','fieldId':110}
                C1: 'content':{'type':'VALUE','sourceId':'s1','fieldId':102}
                D1: 'content':{'type':'VALUE','sourceId':'s1','fieldId':103}
                E1: 'content':{'type':'VALUE','sourceId':'s1','fieldId':111}
                H1: 'content':{'type':'TEXT','text':'文字'}
                """, Map.of("1", "'leftParent':{'mode':'CELL','cellId':'c-a1'}"), formulas);
    }

    /**
     * @param cells            a line each, the place and the rest; {@code %1$s} begins a group down, {@code %2$s} an
     *                         aggregate, {@code %3$s} is region A3 as the left parent
     * @param parentsOfFormula by row or column of the formula, where the default is not meant
     */
    private static ObjectNode template(int rows, String cells, Map<String, String> parentsOfFormula, String... formulas) {
        Map<String, String> byPlace = new HashMap<>();
        for (int i = 0; i < formulas.length; i += 2) {
            byPlace.put(formulas[i], formulas[i + 1]);
        }
        ObjectNode template = Templates.json("{'templateVersion':1,'rowCount':" + rows + ",'columnCount':14,"
                + "'sources':[{'id':'s1','name':'订单','datasetId':1}],'cells':[]}");
        ArrayNode array = (ArrayNode) template.get("cells");
        for (String line : cells.formatted(GROUP, "'content':{'type':'AGGREGATE','sourceId':'s1',",
                "'leftParent':{'mode':'CELL','cellId':'c-a3'}").strip().lines().toList()) {
            String place = line.substring(0, 2);
            if (!byPlace.containsKey(place)) {
                array.add(cell(place, line.substring(4)));
            }
        }
        byPlace.forEach((place, formula) -> {
            String parents = Stream.of(place.substring(1), place.substring(0, 1)).map(parentsOfFormula::get)
                    .filter(Objects::nonNull).map(parent -> parent + ",").collect(Collectors.joining());
            ObjectNode cell = cell(place, parents + "'content':{'type':'FORMULA'}");
            ((ObjectNode) cell.get("content")).put("expression", expression(formula));
            array.add(cell);
        });
        return template;
    }

    private static ObjectNode cell(String place, String rest) {
        return Templates.json("{'id':'" + id(place) + "','row':" + place.substring(1) + ",'column':"
                + (place.charAt(0) - 'A' + 1) + "," + rest + "}");
    }

    /** Names of all its cells. */
    public static List<String> cellNames(ObjectNode template) {
        return template.get("cells").valueStream().map((JsonNode cell) -> cell.get("id").asString().substring(2)
                .toUpperCase(Locale.ROOT)).toList();
    }
}
