package org.aibi.export;

import org.xml.sax.Attributes;

/**
 * Font of a cell, or of a part of its text.
 *
 * @param sizePt     {@code null} if not set
 * @param color      {@code null} if not set
 * @param hasEffects underlined, struck through, superscript or subscript, which a {@link TabularCellStyle} has not
 */
record StoredFont(boolean bold, boolean italic, Double sizePt, StoredColor color, boolean hasEffects) {

    static final StoredFont DEFAULT = new StoredFont(false, false, null, null, false);

    /** What an element with the properties has in it; new ones each time, as each belongs to one parent. */
    static XmlHandler.Element[] elements() {
        return new XmlHandler.Element[] {XmlHandler.Element.of("b"), XmlHandler.Element.of("i"),
                XmlHandler.Element.of("sz"), XmlHandler.Element.of("color"), XmlHandler.Element.of("u"),
                XmlHandler.Element.of("strike"), XmlHandler.Element.of("vertAlign")};
    }

    /** With one more property; elements that are not one of {@link #elements} change nothing. */
    StoredFont with(String element, Attributes attributes) {
        String value = attributes.getValue("val");
        return switch (element) {
            case "b" -> new StoredFont(isOn(value), italic, sizePt, color, hasEffects);
            case "i" -> new StoredFont(bold, isOn(value), sizePt, color, hasEffects);
            case "sz" -> new StoredFont(bold, italic, XmlHandler.parseMeasure(value), color, hasEffects);
            case "color" -> new StoredFont(bold, italic, sizePt, StoredColor.read(attributes), hasEffects);
            case "u" -> withEffect(!"none".equals(value));
            case "strike" -> withEffect(isOn(value));
            case "vertAlign" -> withEffect(value != null && !value.equals("baseline"));
            default -> this;
        };
    }

    private StoredFont withEffect(boolean effect) {
        return new StoredFont(bold, italic, sizePt, color, hasEffects || effect);
    }

    /** The value can be left out. */
    private static boolean isOn(String value) {
        return value == null || XmlHandler.isTrue(value);
    }
}
