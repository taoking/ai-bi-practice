package org.aibi.export;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.xml.sax.Attributes;

/**
 * The strings that cells refer to by number.
 *
 * <p>Not POI's tables: they keep any string in full, and an object tree or a map entry for each of up to two million.
 */
final class SharedStrings extends XmlHandler {

    private static final Element TABLE = Element.of("sst",
            Element.of("si", Element.of("t"), Element.of("r", Element.of("t"))));

    private final List<String> strings = new ArrayList<>();
    private final CellText current;

    private SharedStrings(int maxCodePoints, Deadline deadline) {
        super(MAIN_NAMESPACE, TABLE, deadline);
        this.current = new CellText(maxCodePoints);
    }

    /**
     * @param in            {@code null} if the file has none
     * @param maxCodePoints of a longer string only so much is kept that it is still too long
     */
    static SharedStrings read(InputStream in, int maxCodePoints, Deadline deadline) {
        SharedStrings table = new SharedStrings(maxCodePoints, deadline);
        if (in != null) {
            table.parse(in);
        }
        return table;
    }

    /** @param index as written in the cell; the file is corrupted if there is no such string */
    String get(String index) {
        int i = parseNumber(index.strip());
        if (i >= strings.size()) {
            throw SheetUnreadableException.corrupted();
        }
        return strings.get(i);
    }

    @Override
    void open(String name, Attributes attributes) {
    }

    @Override
    void text(String name, char[] chars, int start, int length) {
        if (name.equals("t")) {
            current.append(chars, start, length);
        }
    }

    @Override
    void close(String name) {
        switch (name) {
            case "t" -> current.endElement();
            case "si" -> strings.add(current.take());
            default -> { }
        }
    }
}
