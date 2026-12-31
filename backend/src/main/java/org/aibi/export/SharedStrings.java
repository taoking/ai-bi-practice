package org.aibi.export;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.xml.sax.Attributes;

/**
 * The strings that cells refer to by number.
 *
 * <p>Not POI's tables: they keep any string in full, and an object tree or a map entry for each of up to two million.
 */
final class SharedStrings extends XmlHandler {

    private static final Element TABLE = Element.of("sst",
            Element.of("si", Element.of("t"), Element.of("r", RunLooks.properties(), Element.of("t"))));

    private final List<String> strings = new ArrayList<>();
    /** By number, only of strings with parts that have a font. */
    private final Map<Integer, RunLooks.Runs> runs = new HashMap<>();
    private final CellText current;
    private final RunLooks currentRuns;

    private SharedStrings(int maxCodePoints, SheetColors colors, Deadline deadline) {
        super(MAIN_NAMESPACE, TABLE, deadline);
        this.current = new CellText(maxCodePoints);
        this.currentRuns = new RunLooks(colors);
    }

    /**
     * @param in            {@code null} if the file has none
     * @param maxCodePoints of a longer string only so much is kept that it is still too long
     */
    static SharedStrings read(InputStream in, int maxCodePoints, SheetColors colors, Deadline deadline) {
        SharedStrings table = new SharedStrings(maxCodePoints, colors, deadline);
        if (in != null) {
            table.parse(in);
        }
        return table;
    }

    /** @param index as written in the cell; the file is corrupted if there is no such string */
    String get(String index) {
        return strings.get(position(index));
    }

    /** {@code null} if no part of the string has a font. */
    RunLooks.Runs runs(String index) {
        return runs.get(position(index));
    }

    private int position(String index) {
        int i = parseNumber(index.strip());
        if (i >= strings.size()) {
            throw SheetUnreadableException.corrupted();
        }
        return i;
    }

    @Override
    void open(String name, Attributes attributes) {
        currentRuns.open(name, attributes);
    }

    @Override
    void text(String name, char[] chars, int start, int length) {
        if (name.equals("t")) {
            current.append(chars, start, length);
            currentRuns.text();
        }
    }

    @Override
    void close(String name) {
        switch (name) {
            case "t" -> current.endElement();
            case "r" -> currentRuns.closeRun();
            case "si" -> {
                RunLooks.Runs looks = currentRuns.take();
                if (looks != null) {
                    runs.put(strings.size(), looks);
                }
                strings.add(current.take());
            }
            default -> { }
        }
    }
}
