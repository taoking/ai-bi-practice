package org.aibi.export;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.aibi.export.SheetUnreadableException.Reason;
import org.xml.sax.Attributes;

/**
 * Decides from the unpacked parts whether this is a workbook that can be read, and packs the few parts needed into a
 * new file for POI. POI never sees the uploaded file: where two readers of a zip disagree on its contents, it could
 * read something else than what was checked (ADR-009).
 */
final class XlsxPackage {

    /** Relationship of the worksheet in the packed file. */
    static final String SHEET_RELATIONSHIP_ID = "sheet";

    private static final String SPREADSHEET_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.";
    private static final String WORKBOOK_TYPE = SPREADSHEET_TYPE + "sheet.main+xml";
    /** Compared in lower case, like all types of the file. */
    private static final String BINARY_WORKBOOK_TYPE = "application/vnd.ms-excel.sheet.binary.macroenabled.main";
    private static final String MACRO_WORKBOOK_SUFFIX = ".macroenabled.main+xml";
    private static final String MACRO_PROJECT_TYPE = "application/vnd.ms-office.vbaproject";
    private static final String MACRO_PROJECT_FILE = "vbaproject.bin";

    private static final String CONTENT_TYPES_NAMESPACE = "http://schemas.openxmlformats.org/package/2006/content-types";
    private static final String RELATIONSHIPS_NAMESPACE = "http://schemas.openxmlformats.org/package/2006/relationships";
    private static final String RELATIONSHIP_TYPE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String STRICT_RELATIONSHIP_TYPE = "http://purl.oclc.org/ooxml/officeDocument/relationships";

    private static final String XML_DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>";

    private final Map<String, byte[]> entries;
    private final Deadline deadline;

    private XlsxPackage(Map<String, byte[]> entries, Deadline deadline) {
        this.entries = entries;
        this.deadline = deadline;
    }

    /** A new {@code .xlsx} with only the workbook, its first visible worksheet, styles, theme and shared strings. */
    static byte[] repack(byte[] file, Deadline deadline) {
        return new XlsxPackage(XlsxEntries.unpack(file, deadline), deadline).repack();
    }

    private byte[] repack() {
        ContentTypes types = readContentTypes();
        String workbook = related(relationshipsOf(""), "officeDocument");
        byte[] workbookXml = modelPart(workbook);
        if (workbookXml == null) {
            throw SheetUnreadableException.corrupted();
        }
        if (!WORKBOOK_TYPE.equals(types.of(workbook))) {
            throw new SheetUnreadableException(Reason.NOT_XLSX);
        }
        WorkbookHandler sheets = new WorkbookHandler(deadline);
        sheets.parse(new ByteArrayInputStream(workbookXml));
        List<Relationship> relationships = relationshipsOf(workbook);
        byte[] sheet = firstVisibleSheet(sheets.visibleSheetIds, relationships);

        List<Part> parts = new ArrayList<>();
        parts.add(new Part(SHEET_RELATIONSHIP_ID, "worksheet", "worksheets/sheet1.xml",
                SPREADSHEET_TYPE + "worksheet+xml", sheet));
        parts.add(new Part("styles", "styles", "styles.xml", SPREADSHEET_TYPE + "styles+xml",
                modelPart(related(relationships, "styles"))));
        parts.add(new Part("theme", "theme", "theme/theme1.xml",
                "application/vnd.openxmlformats-officedocument.theme+xml", modelPart(related(relationships, "theme"))));
        parts.add(new Part("strings", "sharedStrings", "sharedStrings.xml", SPREADSHEET_TYPE + "sharedStrings+xml",
                entries.get(related(relationships, "sharedStrings"))));
        parts.removeIf(part -> part.content == null);
        return write(workbookXml, parts);
    }

    // ---- what the file says it is -----------------------------------------------------------------

    private ContentTypes readContentTypes() {
        byte[] xml = entries.get(XlsxEntries.CONTENT_TYPES);
        if (xml == null) {
            throw new SheetUnreadableException(Reason.NOT_XLSX);
        }
        ContentTypes types = new ContentTypes(deadline);
        types.parse(new ByteArrayInputStream(xml));
        // first: the type of .xlsb has "macroEnabled" in it as well
        if (types.all().anyMatch(BINARY_WORKBOOK_TYPE::equals)) {
            throw new SheetUnreadableException(Reason.XLSB);
        }
        if (types.all().anyMatch(type -> type.endsWith(MACRO_WORKBOOK_SUFFIX))
                || entries.keySet().stream().anyMatch(key -> isMacroProject(key, types))) {
            throw new SheetUnreadableException(Reason.MACRO);
        }
        if (types.all().noneMatch(WORKBOOK_TYPE::equals)) {
            throw new SheetUnreadableException(Reason.NOT_XLSX);
        }
        return types;
    }

    private static boolean isMacroProject(String key, ContentTypes types) {
        return key.substring(key.lastIndexOf('/') + 1).equals(MACRO_PROJECT_FILE)
                || MACRO_PROJECT_TYPE.equals(types.of(key));
    }

    private static final class ContentTypes extends XmlHandler {
        private static final Element TYPES = Element.of("Types", Element.of("Default"), Element.of("Override"));

        private final Map<String, String> byExtension = new HashMap<>();
        private final Map<String, String> byPart = new HashMap<>();

        ContentTypes(Deadline deadline) {
            super(CONTENT_TYPES_NAMESPACE, TYPES, deadline);
        }

        @Override
        void open(String name, Attributes attributes) {
            if (name.equals("Types")) {
                return;
            }
            boolean isDefault = name.equals("Default");
            String subject = attributes.getValue(isDefault ? "Extension" : "PartName");
            String type = attributes.getValue("ContentType");
            if (subject == null || type == null) {
                throw SheetUnreadableException.corrupted();
            }
            type = type.strip().toLowerCase(Locale.ROOT);
            String previous = isDefault ? byExtension.putIfAbsent(subject.toLowerCase(Locale.ROOT), type)
                    : byPart.putIfAbsent(resolve("", subject), type);
            // one of the two would hide the other, which may be the one with macros
            if (previous != null) {
                throw SheetUnreadableException.corrupted();
            }
        }

        Stream<String> all() {
            return Stream.of(byExtension, byPart).map(Map::values).flatMap(Collection::stream);
        }

        /** {@code null} if not declared. */
        String of(String key) {
            String type = byPart.get(key);
            return type != null ? type : byExtension.get(key.substring(key.lastIndexOf('.') + 1));
        }
    }

    // ---- relationships ----------------------------------------------------------------------------

    /** @param target key of the part, {@code null} if it is outside the file */
    private record Relationship(String id, String type, String target) {
    }

    /** @param source key of a part, empty for the package itself */
    private List<Relationship> relationshipsOf(String source) {
        int slash = source.lastIndexOf('/') + 1;
        String folder = source.substring(0, slash);
        byte[] xml = entries.get(folder + "_rels/" + source.substring(slash) + XlsxEntries.RELATIONSHIPS_EXTENSION);
        if (xml == null) {
            throw SheetUnreadableException.corrupted();
        }
        RelationshipsHandler handler = new RelationshipsHandler(folder, deadline);
        handler.parse(new ByteArrayInputStream(xml));
        return handler.relationships;
    }

    private static final class RelationshipsHandler extends XmlHandler {
        private static final Element RELATIONSHIPS = Element.of("Relationships", Element.of("Relationship"));

        private final String folder;
        private final List<Relationship> relationships = new ArrayList<>();
        private final Set<String> ids = new HashSet<>();

        RelationshipsHandler(String folder, Deadline deadline) {
            super(RELATIONSHIPS_NAMESPACE, RELATIONSHIPS, deadline);
            this.folder = folder;
        }

        @Override
        void open(String name, Attributes attributes) {
            if (name.equals("Relationship")) {
                String id = attributes.getValue("Id");
                String type = attributes.getValue("Type");
                String target = attributes.getValue("Target");
                if (id == null || type == null || target == null || !ids.add(id)) {
                    throw SheetUnreadableException.corrupted();
                }
                boolean external = "External".equals(attributes.getValue("TargetMode"));
                relationships.add(new Relationship(id, type, external ? null : resolve(folder, target)));
            }
        }
    }

    /** Key of the first related part of a type, {@code null} if there is none. */
    private static String related(List<Relationship> relationships, String type) {
        return relationships.stream().filter(relationship -> isOfType(relationship, type))
                .map(Relationship::target).findFirst().orElse(null);
    }

    /** A strict workbook must be found too, to say what it is; its worksheets are never looked at. */
    private static boolean isOfType(Relationship relationship, String type) {
        return relationship.target != null && (relationship.type.equals(RELATIONSHIP_TYPE + "/" + type)
                || relationship.type.equals(STRICT_RELATIONSHIP_TYPE + "/" + type));
    }

    /** Key of a part named relative to a folder; {@code null} if it leads out of the package. */
    private static String resolve(String folder, String target) {
        String key = XlsxEntries.key(target);
        Deque<String> path = new ArrayDeque<>();
        for (String segment : (key.startsWith("/") ? key : folder + key).split("/")) {
            if (segment.equals("..")) {
                if (path.pollLast() == null) {
                    return null;
                }
            } else if (!segment.isEmpty() && !segment.equals(".")) {
                path.addLast(segment);
            }
        }
        return String.join("/", path);
    }

    /** {@code null} without the part. Such parts are held in memory as objects, several times their size. */
    private byte[] modelPart(String key) {
        byte[] content = entries.get(key);
        if (content != null && content.length > XlsxEntries.MAX_MODEL_PART_BYTES) {
            throw new SheetUnreadableException(Reason.UNPACKED_TOO_LARGE);
        }
        return content;
    }

    // ---- worksheets -------------------------------------------------------------------------------

    private static final class WorkbookHandler extends XmlHandler {
        private static final Element WORKBOOK = Element.of("workbook", Element.of("sheets", Element.of("sheet")));

        private final List<String> visibleSheetIds = new ArrayList<>();

        WorkbookHandler(Deadline deadline) {
            super(MAIN_NAMESPACE, WORKBOOK, deadline);
        }

        @Override
        void open(String name, Attributes attributes) {
            if (name.equals("sheet")) {
                String id = attributes.getValue(RELATIONSHIP_TYPE, "id");
                if (id == null) {
                    throw SheetUnreadableException.corrupted();
                }
                String state = attributes.getValue("state");
                if (state == null || state.equals("visible")) {
                    visibleSheetIds.add(id);
                }
            }
        }
    }

    /** Chart sheets and the like are passed over. */
    private byte[] firstVisibleSheet(List<String> visibleSheetIds, List<Relationship> relationships) {
        Map<String, Relationship> byId = new HashMap<>();
        relationships.forEach(relationship -> byId.put(relationship.id, relationship));
        for (String id : visibleSheetIds) {
            Relationship relationship = byId.get(id);
            byte[] content = relationship == null ? null : entries.get(relationship.target);
            if (content == null) {
                throw SheetUnreadableException.corrupted();
            }
            if (isOfType(relationship, "worksheet")) {
                return content;
            }
        }
        throw SheetUnreadableException.corrupted();
    }

    // ---- packing ----------------------------------------------------------------------------------

    /** @param type last part of the relationship type; {@code path} is relative to {@code xl/} */
    private record Part(String id, String type, String path, String contentType, byte[] content) {
    }

    /**
     * Names, types and relationships are all written anew; of the file only the contents of the parts are used. The
     * workbook part still has the old relationship IDs of its worksheets, which nothing looks up.
     */
    private byte[] write(byte[] workbookXml, List<Part> parts) {
        StringBuilder types = new StringBuilder(XML_DECLARATION)
                .append("<Types xmlns=\"").append(CONTENT_TYPES_NAMESPACE).append("\">")
                .append("<Default Extension=\"rels\"")
                .append(" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
                .append(override("workbook.xml", WORKBOOK_TYPE));
        StringBuilder relationships = new StringBuilder();
        for (Part part : parts) {
            types.append(override(part.path, part.contentType));
            relationships.append(relationship(part.id, part.type, part.path));
        }
        types.append("</Types>");

        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(packed)) {
            put(zip, "[Content_Types].xml", types.toString());
            put(zip, "_rels/.rels", relationships(relationship("workbook", "officeDocument", "xl/workbook.xml")));
            put(zip, "xl/workbook.xml", workbookXml);
            put(zip, "xl/_rels/workbook.xml.rels", relationships(relationships.toString()));
            for (Part part : parts) {
                put(zip, "xl/" + part.path, part.content);
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot write a zip in memory", e);
        }
        return packed.toByteArray();
    }

    private static String override(String path, String contentType) {
        return "<Override PartName=\"/xl/" + path + "\" ContentType=\"" + contentType + "\"/>";
    }

    private static String relationship(String id, String type, String target) {
        return "<Relationship Id=\"" + id + "\" Type=\"" + RELATIONSHIP_TYPE + "/" + type + "\" Target=\"" + target
                + "\"/>";
    }

    private static String relationships(String content) {
        return XML_DECLARATION + "<Relationships xmlns=\"" + RELATIONSHIPS_NAMESPACE + "\">" + content
                + "</Relationships>";
    }

    private void put(ZipOutputStream zip, String name, String content) throws IOException {
        put(zip, name, content.getBytes(StandardCharsets.UTF_8));
    }

    /** Not compressed: that would only cost time, and POI refuses parts that compress too well. */
    private void put(ZipOutputStream zip, String name, byte[] content) throws IOException {
        deadline.check();
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(content.length);
        entry.setCrc(XlsxEntries.crcOf(content));
        zip.putNextEntry(entry);
        zip.write(content);
        zip.closeEntry();
    }
}
