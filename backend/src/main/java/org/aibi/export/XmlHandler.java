package org.aibi.export;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import javax.xml.parsers.ParserConfigurationException;

import org.aibi.export.SheetUnreadableException.Reason;
import org.apache.poi.util.XMLHelper;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Streams one XML part of an untrusted file. Subclasses name the elements they want as a tree; all others are skipped
 * with everything in them, whatever their number and depth, without using memory for them.
 */
abstract class XmlHandler extends DefaultHandler {

    static final String MAIN_NAMESPACE = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String STRICT_MAIN_NAMESPACE = "http://purl.oclc.org/ooxml/spreadsheetml/main";
    /** Excel 2010 added features in a namespace of their own; {@link Element} names have this in front then. */
    private static final String EXTENSION_NAMESPACE = "http://schemas.microsoft.com/office/spreadsheetml/2009/9/main";
    private static final String EXTENSION_PREFIX = "x14:";

    /** An element and those wanted in it. */
    static final class Element {
        private final String name;
        private final Map<String, Element> children = new HashMap<>();
        private Element parent;

        private Element(String name) {
            this.name = name;
        }

        static Element of(String name, Element... children) {
            Element element = new Element(name);
            for (Element child : children) {
                child.parent = element;
                element.children.put(child.name, child);
            }
            return element;
        }
    }

    private final String namespace;
    private final Element root;
    private final Deadline deadline;
    /** {@code null} outside the root. */
    private Element current;
    /** How deep inside an element that is not wanted. */
    private int skipped;

    XmlHandler(String namespace, Element root, Deadline deadline) {
        this.namespace = namespace;
        this.root = root;
        this.deadline = deadline;
    }

    /** A wanted element starts. */
    abstract void open(String name, Attributes attributes);

    /** An element that is not wanted starts directly in a wanted one. */
    void openOther() {
    }

    /** A wanted element ends. */
    void close(String name) {
    }

    /** Text directly in a wanted element, possibly in several pieces. */
    void text(String name, char[] chars, int start, int length) {
    }

    final void parse(InputStream in) {
        try (InputStream guarded = deadline.guard(in)) {
            // rejects DOCTYPE, so there are no entities and nothing outside the part is read
            XMLReader reader = XMLHelper.newXMLReader();
            reader.setContentHandler(this);
            // the default one logs messages that quote the file
            reader.setErrorHandler(this);
            reader.parse(new InputSource(guarded));
        } catch (IOException | SAXException e) {
            throw SheetUnreadableException.corrupted();
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("no XML parser", e);
        }
    }

    @Override
    public final void startElement(String uri, String localName, String qName, Attributes attributes) {
        deadline.check();
        if (skipped > 0) {
            skipped++;
            return;
        }
        Element element = namespace.equals(uri) ? child(localName)
                : EXTENSION_NAMESPACE.equals(uri) ? child(EXTENSION_PREFIX + localName) : null;
        if (element != null) {
            current = element;
            open(element.name, attributes);
        } else if (current == null) {
            throw new SheetUnreadableException(
                    STRICT_MAIN_NAMESPACE.equals(uri) ? Reason.STRICT_OPEN_XML : Reason.CORRUPTED);
        } else {
            skipped = 1;
            openOther();
        }
    }

    private Element child(String name) {
        if (current == null) {
            return root.name.equals(name) ? root : null;
        }
        return current.children.get(name);
    }

    @Override
    public final void endElement(String uri, String localName, String qName) {
        deadline.check();
        if (skipped > 0) {
            skipped--;
            return;
        }
        close(current.name);
        current = current.parent;
    }

    @Override
    public final void characters(char[] chars, int start, int length) {
        deadline.check();
        if (skipped == 0 && current != null) {
            text(current.name, chars, start, length);
        }
    }

    @Override
    public final void startPrefixMapping(String prefix, String uri) {
        deadline.check();
    }

    @Override
    public final void endPrefixMapping(String prefix) {
        deadline.check();
    }

    @Override
    public final void processingInstruction(String target, String data) {
        deadline.check();
    }

    /** {@code xsd:boolean}; writers use both spellings. */
    static boolean isTrue(String value) {
        return value != null && (value.strip().equals("1") || value.strip().equals("true"));
    }

    /** A positive number of at most {@code max}, else the file is corrupted. */
    static int parseIndex(String value, int max) {
        int number = parseNumber(value);
        if (number < 1 || number > max) {
            throw SheetUnreadableException.corrupted();
        }
        return number;
    }

    /** Digits only, else the file is corrupted. */
    static int parseNumber(String value) {
        if (value == null || value.isEmpty() || value.length() > 9) {
            throw SheetUnreadableException.corrupted();
        }
        int number = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                throw SheetUnreadableException.corrupted();
            }
            number = number * 10 + c - '0';
        }
        return number;
    }

    /** A finite measure, {@code null} without the attribute, else the file is corrupted. */
    static Double parseMeasure(String value) {
        if (value == null) {
            return null;
        }
        try {
            double number = Double.parseDouble(value);
            if (Double.isFinite(number)) {
                return number;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw SheetUnreadableException.corrupted();
    }
}
