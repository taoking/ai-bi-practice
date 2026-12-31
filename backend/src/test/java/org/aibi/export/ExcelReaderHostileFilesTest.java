package org.aibi.export;

import static org.aibi.export.ReaderSupport.LIMITS;
import static org.aibi.export.ReaderSupport.assertTooLarge;
import static org.aibi.export.ReaderSupport.assertUnreadable;
import static org.aibi.export.ReaderSupport.read;
import static org.aibi.export.XlsxFile.formats;
import static org.aibi.export.XlsxFile.merges;
import static org.aibi.export.XlsxFile.number;
import static org.aibi.export.XlsxFile.ofRows;
import static org.aibi.export.XlsxFile.ofSheet;
import static org.aibi.export.XlsxFile.strings;
import static org.aibi.export.XlsxFile.styles;
import static org.aibi.export.XlsxFile.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.aibi.export.SheetTooLargeException.Limit;
import org.aibi.export.SheetUnreadableException.Reason;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.poifs.crypt.EncryptionInfo;
import org.apache.poi.poifs.crypt.EncryptionMode;
import org.apache.poi.poifs.crypt.Encryptor;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.util.TempFile;
import org.apache.poi.util.TempFileCreationStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/** Files made to break {@link ExcelReader}, or not workbooks at all; each is refused fast and for a stated reason. */
class ExcelReaderHostileFilesTest {

    private static final int MB = 1024 * 1024;
    private static final String CELL = "<c t=\"inlineStr\"><is><t>x</t></is></c>";
    /** More than it takes to unpack and parse 20 KB of XML; the time is asked for at each. */
    private static final int MOST_READS = 50;
    /** With something of everything that is read. */
    private static final String STYLES = styles("<numFmts><numFmt numFmtId=\"164\" formatCode=\"[&lt;5]0.0_);yyyy\"/>"
            + "</numFmts><fonts><font><b val=\"1\"/><sz val=\"10.5\"/><color theme=\"4\" tint=\"-0.25\"/></font></fonts>"
            + "<fills><fill><patternFill patternType=\"gray125\"><bgColor indexed=\"9\"/></patternFill></fill></fills>"
            + "<borders><border diagonalUp=\"1\"><left style=\"thin\"><color rgb=\"FF00FF00\"/></left></border></borders>"
            + "<cellXfs><xf/><xf numFmtId=\"164\" fontId=\"0\" fillId=\"0\" borderId=\"0\"><alignment"
            + " horizontal=\"fill\" textRotation=\"9\"/></xf></cellXfs>"
            + "<colors><indexedColors><rgbColor rgb=\"00123456\"/></indexedColors></colors>");
    private static final String THEME = "<a:theme xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\">"
            + "<a:themeElements><a:clrScheme name=\"x\"><a:dk1><a:sysClr val=\"windowText\" lastClr=\"111111\"/></a:dk1>"
            + "<a:accent1><a:srgbClr val=\"444444\"/></a:accent1></a:clrScheme></a:themeElements></a:theme>";

    // ---- size of the unpacked file ----------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {XlsxFile.SHEET, XlsxFile.STYLES, XlsxFile.STRINGS, "xl/media/image1.png"})
    void zipBombsAreRefused(String name) {
        byte[] file = new XlsxFile().part(name, out -> writeZeros(out, 300 * MB)).build();
        assertThat(file).hasSizeLessThan(MB);

        assertUnreadable(file, Reason.UNPACKED_TOO_LARGE);
    }

    private static void writeZeros(OutputStream out, int length) throws IOException {
        byte[] zeros = new byte[64 * 1024];
        for (int written = 0; written < length; written += zeros.length) {
            out.write(zeros);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {XlsxFile.CONTENT_TYPES, XlsxFile.PACKAGE_RELATIONSHIPS, XlsxFile.WORKBOOK,
            XlsxFile.WORKBOOK_RELATIONSHIPS, XlsxFile.STYLES, XlsxFile.THEME})
    void partsThatBecomeObjectsAreLimitedToOneMegabyte(String name) throws IOException {
        String original = partOf(ofRows("<row>" + CELL + "</row>").build(), name);

        String largest = original + " ".repeat(MB - original.length());
        assertThat(read(ofRows("<row>" + CELL + "</row>").part(name, largest)).cells()).hasSize(1);
        assertUnreadable(new XlsxFile().part(name, largest + " "), Reason.UNPACKED_TOO_LARGE);
    }

    private static String partOf(byte[] file, String name) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().equals(name)) {
                    return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError(name);
    }

    @Test
    void allPartsTogetherAreLimitedToTenMegabytes() throws IOException {
        XlsxFile file = ofRows("<row>" + CELL + "</row>");
        int size = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file.build()))) {
            while (zip.getNextEntry() != null) {
                size += zip.readAllBytes().length;
            }
        }
        byte[] rest = new byte[10 * MB - size];
        assertThat(read(file.part("xl/media/image1.png", out -> out.write(rest))).cells()).hasSize(1);
        assertUnreadable(file.part("xl/media/image2.png", "x"), Reason.UNPACKED_TOO_LARGE);
    }

    @Test
    void millionsOfEmptyCellsAreTooLargeWhenUnpacked() {
        // 15 bytes for each of 1,048,576 cells
        byte[] file = ofRows(("<row>" + "<c r=\"A1\" s=\"1\"/>".repeat(16) + "</row>").repeat(65_536)).build();
        assertThat(file).hasSizeLessThan(200_000);

        assertUnreadable(file, Reason.UNPACKED_TOO_LARGE);
    }

    @Test
    void atMostAThousandEntriesAreRead() {
        XlsxFile file = ofRows("<row>" + CELL + "</row>");
        for (int i = file.partCount(); i < 1000; i++) {
            file.part("xl/media/image" + i + ".png", "");
        }
        assertThat(read(file).cells()).hasSize(1);
        assertUnreadable(file.part("one more", ""), Reason.UNPACKED_TOO_LARGE);
    }

    // ---- a lot of XML -----------------------------------------------------------------------------

    @Test
    void emptyAndUnknownElementsAreReadThrough() {
        String emptyCells = ("<row>" + "<c/>".repeat(10_000) + "</row>").repeat(200);
        String emptyRows = "<row/>".repeat(1_000_000);
        String unknown = "<row><c><x/></c></row><y/>" + "<x/>".repeat(2_000_000);
        String nested = "<row><c>" + "<a>".repeat(200_000) + "</a>".repeat(200_000) + "</c></row>";
        for (String rows : List.of(emptyCells, emptyRows, unknown, nested)) {
            assertUnreadable(ofRows(rows), Reason.NO_CONTENT);
        }
        assertUnreadable(new XlsxFile().part(XlsxFile.STRINGS, "<sst xmlns=\"" + XlsxFile.MAIN + "\">"
                + "<si/>".repeat(1_900_000) + "</sst>"), Reason.NO_CONTENT);
        assertUnreadable(new XlsxFile().part(XlsxFile.STRINGS, "<sst xmlns=\"" + XlsxFile.MAIN + "\"><si>"
                + "<r>".repeat(600_000) + "</r>".repeat(600_000) + "</si></sst>"), Reason.NO_CONTENT);
    }

    @Test
    void mergedRegionsAreReadUpToTheLimit() {
        StringBuilder merges = new StringBuilder("<sheetData/><mergeCells>");
        for (int row = 1; row <= 300_000; row++) {
            merges.append("<mergeCell ref=\"A").append(row).append(":B").append(row).append("\"/>");
        }
        assertTooLarge(ofSheet(merges + "</mergeCells>"), Limit.MERGES, 2000, 2001, 1);
        // hidden completely, so none of them counts
        assertUnreadable(ofSheet("<cols><col min=\"1\" max=\"2\" hidden=\"1\"/></cols>" + merges + "</mergeCells>"),
                Reason.NO_CONTENT);
        // stopped before the end of the part, which is not even XML
        assertTooLarge(ofSheet(merges + "<"), Limit.MERGES, 2000, 2001, 1);
    }

    @Test
    void regionsWithOneCellLeftCountAsMerges() {
        StringBuilder merges = new StringBuilder(
                "<cols><col min=\"2\" max=\"2\" hidden=\"1\"/></cols><sheetData/><mergeCells>");
        for (int row = 1; row <= 2001; row++) {
            merges.append("<mergeCell ref=\"A").append(row).append(":B").append(row).append("\"/>");
        }
        assertTooLarge(ofSheet(merges + "</mergeCells>"), Limit.MERGES, 2000, 2001, 1);
    }

    @Test
    void rangesOfFormulasTakeNoMemoryForTheirCells() {
        String result = "<c><v>424242</v></c>";
        for (String ref : List.of("A1:XFD1048576", "A1:A1048576")) {
            assertThat(read(ofSheet("<sheetData><row><c><f t=\"array\" ref=\"" + ref + "\"/><v>424242</v></c></row><row>"
                    + result + "</row></sheetData>" + merges("B2:C3"))).cells()).extracting(ReadCell::text)
                    .containsExactly("");
        }
        // on a cell after its range, which Excel does not write
        assertThat(read(ofRows("<row>" + result + result + "<c><f t=\"array\" ref=\"A1:B1\"/></c>" + CELL + "</row>"))
                .cells()).extracting(ReadCell::column).containsExactly(4);
    }

    @Test
    void manyEscapesAreReadThrough() {
        String[] escapes = new String[1300];
        Arrays.fill(escapes, "_x0041_".repeat(1000));
        assertThat(read(ofRows("<row><c t=\"s\"><v>1299</v></c></row>").part(XlsxFile.STRINGS, strings(escapes))).cells())
                .extracting(ReadCell::text).containsExactly("A".repeat(1000));
    }

    @Test
    void hundredsOfThousandsOfFormulaRangesAreReadThrough() {
        StringBuilder nested = new StringBuilder();
        StringBuilder backwards = new StringBuilder("<row>");
        for (int i = 1; i <= 150_000; i++) {
            nested.append("<row><c><f t=\"array\" ref=\"A").append(i).append(":XFD1048576\"/></c></row>");
            backwards.append(i % 1000 == 0 ? "</row><row>" : "").append("<c><f t=\"array\" ref=\"A")
                    .append(150_001 - i).append(":B1048576\"/><v>1</v></c>");
        }
        String all = "<c><f t=\"array\" ref=\"A1:XFD1048576\"/><v>1</v></c>";
        for (String rows : List.of(nested.toString(), backwards + "</row>",
                ("<row>" + all.repeat(100) + "</row>").repeat(1500),
                // many cells to look up in many ranges
                nested.substring(0, nested.lastIndexOf("<row>", nested.length() / 2)) + ("<row>" + "<c/>".repeat(16_000) + "</row>").repeat(60))) {
            assertUnreadable(ofRows(rows), Reason.NO_CONTENT);
        }
    }

    @Test
    void cellsAreReadUpToTheLimit() {
        String row = "<row>" + CELL.repeat(50) + "</row>";
        assertThat(read(ofRows(row.repeat(40))).cells()).hasSize(2000);
        assertTooLarge(ofRows(row.repeat(40) + "<row><c/><c/>" + CELL + "</row>"), Limit.CELLS, 2000, 41, 3);
    }

    @Test
    void longTextIsRefusedAtTheFirstCell() {
        String text = "t".repeat(9 * MB);
        SheetUnreadableException inline = assertUnreadable(ofRows("<row>" + text("B1", text) + "</row>"),
                Reason.CELL_TEXT_TOO_LONG);
        assertThat(List.of(inline.row(), inline.column())).containsExactly(1, 2);

        String rows = ("<row>" + "<c t=\"s\"><v>0</v></c>".repeat(50) + "</row>").repeat(40);
        SheetUnreadableException shared = assertUnreadable(ofRows(rows).part(XlsxFile.STRINGS, strings(text)),
                Reason.CELL_TEXT_TOO_LONG);
        assertThat(List.of(shared.row(), shared.column())).containsExactly(1, 1);

        // the same in many runs, each short
        String runs = ("<r><t>" + "t".repeat(100) + "</t></r>").repeat(80_000);
        assertUnreadable(ofRows("<row><c t=\"inlineStr\"><is>" + runs + "</is></c></row>"), Reason.CELL_TEXT_TOO_LONG);
        assertUnreadable(ofRows("<row><c t=\"s\"><v>0</v></c></row>").part(XlsxFile.STRINGS,
                "<sst xmlns=\"" + XlsxFile.MAIN + "\"><si>" + runs + "</si></sst>"), Reason.CELL_TEXT_TOO_LONG);

        // hidden and covered text is not collected, a formula's result neither
        assertThat(read(ofSheet("<sheetData><row hidden=\"1\">" + text("A1", text) + "</row><row>" + CELL
                + "<c><f>1</f><v>" + "1".repeat(100_000) + "</v></c></row></sheetData>")).cells()).hasSize(1);
    }

    /** The slowest XML of 10 MB; whether it takes longer than the timeout depends on the machine. */
    private static byte[] namespaceDeclarations(String part) {
        StringBuilder element = new StringBuilder("<x");
        for (int i = 0; i < 9_900; i++) {
            element.append(" xmlns:n").append(i).append("=\"u\"");
        }
        element.append("/>");
        String root = switch (part) {
            case XlsxFile.SHEET -> "worksheet xmlns=\"" + XlsxFile.MAIN + "\"";
            case XlsxFile.STRINGS -> "sst xmlns=\"" + XlsxFile.MAIN + "\"";
            case XlsxFile.STYLES -> "styleSheet xmlns=\"" + XlsxFile.MAIN + "\"";
            default -> "a:theme xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"";
        };
        // styles and theme can only have 1 MB
        int length = part.equals(XlsxFile.SHEET) || part.equals(XlsxFile.STRINGS) ? 10_300_000 : 1_000_000;
        String xml = "<" + root + ">" + element.toString().repeat(length / element.length())
                + "</" + root.substring(0, root.indexOf(' ')) + ">";
        return new XlsxFile().part(part, xml).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {XlsxFile.SHEET, XlsxFile.STRINGS, XlsxFile.STYLES, XlsxFile.THEME})
    void namespaceDeclarationsAreReadInTimeOrRefused(String part) {
        byte[] file = namespaceDeclarations(part);

        long start = System.nanoTime();
        SheetUnreadableException refused = catchThrowableOfType(SheetUnreadableException.class, () -> read(file));
        Duration taken = Duration.ofNanos(System.nanoTime() - start);

        assertThat(refused).isNotNull();
        assertThat(refused.reason()).isIn(Reason.NO_CONTENT, Reason.TOO_COMPLEX);
        // some time passes between two checks, more on a slow machine
        assertThat(taken).isLessThan(LIMITS.timeout().plusSeconds(10));
        if (Boolean.getBoolean("aibi.printReadTimes")) {
            System.out.println("READ-TIME " + taken.toMillis() + " ms namespaces " + part + " " + refused.reason());
        }
    }

    /** On a machine of any speed: here time passes only when it is asked for. */
    @ParameterizedTest
    @CsvSource({XlsxFile.SHEET + ", 100000", XlsxFile.STRINGS + ", 100000", XlsxFile.STYLES + ", 30000",
            XlsxFile.THEME + ", 30000"})
    void namespaceDeclarationsStopWhenTheTimeRunsOut(String part, int inTime) {
        byte[] file = namespaceDeclarations(part);
        AtomicLong unpacking = new AtomicLong();
        XlsxPackage.repack(file, new Deadline(unpacking::getAndIncrement, LIMITS.timeout()));
        // so the time runs out while the part is parsed, which has 643,500 declarations, or 59,400
        assertThat(unpacking.get()).isLessThan(inTime / 10);

        AtomicLong asked = new AtomicLong();
        long step = LIMITS.timeout().toNanos() / inTime;
        SheetUnreadableException refused = catchThrowableOfType(SheetUnreadableException.class,
                () -> new ExcelReader(() -> asked.getAndIncrement() * step).read(file, LIMITS));

        assertThat(refused).isNotNull();
        assertThat(refused.reason()).isEqualTo(Reason.TOO_COMPLEX);
        // the start, all that are in time and the first that is late
        assertThat(asked).hasValue(inTime + 2);
    }

    // ---- timeout ----------------------------------------------------------------------------------

    @Test
    void stopsWhereverTheTimeRunsOut() {
        byte[] file = ofSheet("<cols><col min=\"1\" max=\"1\" width=\"9\"/></cols><sheetData><row>" + CELL
                + "<c t=\"s\"><v>0</v></c>" + number("C1", 1, "1") + "</row></sheetData>" + merges("A3:B3"))
                .part(XlsxFile.STRINGS, strings("s")).part(XlsxFile.STYLES, formats("yyyy;;")).build();
        AtomicLong asked = new AtomicLong();
        new ExcelReader(asked::getAndIncrement).read(file, LIMITS);
        long questions = asked.get();

        assertThat(questions).isGreaterThan(100);
        for (long last = 1; last < questions; last++) {
            long allowed = last;
            AtomicLong calls = new AtomicLong();
            ExcelReader reader = new ExcelReader(() -> {
                long call = calls.getAndIncrement();
                // exactly the timeout is still in time
                return call == 0 ? 0 : LIMITS.timeout().toNanos() + (call >= allowed ? 1 : 0);
            });
            SheetUnreadableException refused = catchThrowableOfType(SheetUnreadableException.class,
                    () -> reader.read(file, LIMITS));
            assertThat(refused).as("time runs out at question %d of %d", last, questions).isNotNull();
            assertThat(refused.reason()).isEqualTo(Reason.TOO_COMPLEX);
        }
    }

    @ParameterizedTest
    @CsvSource({
            // start and end
            "<x/>, 2",
            // the comment ends the piece of text and is no event itself
            "a<!---->, 1",
            "<?x y?>, 1"})
    void asksForTheTimeAtEachXmlEvent(String xml, int events) {
        assertThat(questions(ofRows(xml.repeat(1000))) - questions(ofRows("")))
                .isBetween(asked(1000 * events), asked(1000 * events) + MOST_READS);
    }

    @Test
    void asksForTheTimeAtEachNamespaceDeclaration() {
        StringBuilder declarations = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            declarations.append(" xmlns:n").append(i).append("=\"u\"");
        }
        // start and end
        assertThat(questions(ofRows("<x" + declarations + "/>")) - questions(ofRows("<x/>")))
                .isBetween(asked(1000 * 2), asked(1000 * 2) + MOST_READS);
    }

    /** The worksheet is read twice. */
    private static long asked(int events) {
        return 2L * events;
    }

    @Test
    void asksForTheTimeAtEachPieceThatIsUnpacked() {
        assertThat(questions(new XlsxFile().part("xl/media/image1.png", out -> writeZeros(out, 8 * MB)))
                - questions(new XlsxFile())).isGreaterThanOrEqualTo(8 * MB / 8192);
    }

    private static long questions(XlsxFile file) {
        AtomicLong asked = new AtomicLong();
        try {
            new ExcelReader(asked::getAndIncrement).read(file.build(), LIMITS);
        } catch (SheetUnreadableException e) {
            assertThat(e.reason()).isEqualTo(Reason.NO_CONTENT);
        }
        return asked.get();
    }

    // ---- not what they seem -----------------------------------------------------------------------

    @Test
    void onlyTheCheckedOneOfTwoJoinedFilesIsRead() throws Exception {
        byte[] first = ofRows("<row>" + text("A1", "checked") + "</row>").build();
        byte[] second = ofRows("<row>" + text("A1", "SMUGGLED") + "</row>").build();
        byte[] joined = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        // readers that start from the central directory find the other one
        try (ZipFile zip = ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(joined)).get()) {
            assertThat(new String(zip.getInputStream(zip.getEntry(XlsxFile.SHEET)).readAllBytes(),
                    StandardCharsets.UTF_8)).contains("SMUGGLED");
        }

        assertThat(read(joined).cells()).extracting(ReadCell::text).containsExactly("checked");
    }

    @Test
    void poiGetsOnlyThePartsThatAreNeeded() throws Exception {
        Map<String, String> related = Map.of("rId1", "worksheet worksheets/sheet1.xml",
                "rId2", "worksheet worksheets/sheet2.xml", "rId3", "styles styles.xml");
        byte[] packed = XlsxPackage.repack(new XlsxFile()
                .part(XlsxFile.WORKBOOK_RELATIONSHIPS, XlsxFile.relationships(related))
                .part("xl/worksheets/sheet2.xml", XlsxFile.worksheet("")).part("xl/media/image1.png", "image")
                .part("xl/worksheets/_rels/sheet1.xml.rels", XlsxFile.relationships(Map.of())).build(),
                new Deadline(System::nanoTime, LIMITS.timeout())).file();

        try (OPCPackage opened = OPCPackage.open(new ByteArrayInputStream(packed))) {
            assertThat(opened.getParts()).extracting(part -> part.getPartName().getName()).containsExactlyInAnyOrder(
                    "/_rels/.rels", "/xl/workbook.xml", "/xl/_rels/workbook.xml.rels", "/xl/worksheets/sheet1.xml",
                    "/xl/styles.xml");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {XlsxFile.CONTENT_TYPES, XlsxFile.PACKAGE_RELATIONSHIPS, XlsxFile.WORKBOOK,
            XlsxFile.WORKBOOK_RELATIONSHIPS, XlsxFile.SHEET, XlsxFile.STRINGS, XlsxFile.STYLES, XlsxFile.THEME})
    void entitiesAreRefusedAndNothingIsFetched(String name, @TempDir Path folder) throws IOException {
        Path secret = Files.writeString(folder.resolve("secret.txt"), "SECRET");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = countingServer(requests);
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/x";
            String original = partOf(ofRows("<row>" + text("A1", "a") + "</row>").build(), name);
            for (String doctype : List.of(
                    "<!DOCTYPE x [<!ENTITY a \"aaaa\"><!ENTITY b \"&a;&a;&a;&a;\">]>",
                    "<!DOCTYPE x [<!ENTITY a SYSTEM \"" + secret.toUri() + "\">]>",
                    "<!DOCTYPE x [<!ENTITY a SYSTEM \"" + url + "\">]>",
                    "<!DOCTYPE x [<!ENTITY % a SYSTEM \"" + url + "\"> %a;]>",
                    "<!DOCTYPE x SYSTEM \"" + url + "\">")) {
                String entity = doctype + original.replaceFirst(">(?!<)|(?=</)", ">&a;").replace(">>", ">");
                assertUnreadable(ofRows("").part(name, entity), Reason.CORRUPTED);
                assertUnreadable(ofRows("").part(name, doctype + original), Reason.CORRUPTED);
            }
        } finally {
            server.stop(0);
        }
        assertThat(requests).hasValue(0);
    }

    private static HttpServer countingServer(AtomicInteger requests) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void linksImagesAndObjectsAreIgnored() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = countingServer(requests);
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/x";
            String external = "\" TargetMode=\"External";
            Map<String, String> workbook = Map.of("rId1", "worksheet worksheets/sheet1.xml",
                    "rId2", "externalLink externalLinks/externalLink1.xml", "rId3", "styles " + url + external,
                    "rId4", "sharedStrings " + url + external);
            XlsxFile file = ofSheet("<sheetData><row>" + text("A1", "a") + "</row></sheetData><hyperlinks>"
                    + "<hyperlink ref=\"A1\" r:id=\"rId1\" xmlns:r=\"" + XlsxFile.RELATIONSHIPS + "\"/></hyperlinks>")
                    .part(XlsxFile.WORKBOOK_RELATIONSHIPS, XlsxFile.relationships(workbook))
                    .part("xl/externalLinks/externalLink1.xml", "<externalLink/>")
                    .part("xl/externalLinks/_rels/externalLink1.xml.rels",
                            XlsxFile.relationships(Map.of("rId1", "externalLinkPath " + url + external)))
                    .part("xl/worksheets/_rels/sheet1.xml.rels", XlsxFile.relationships(Map.of(
                            "rId1", "hyperlink " + url + external, "rId2", "image " + url + external,
                            "rId3", "oleObject ../embeddings/oleObject1.bin")))
                    .part("xl/embeddings/oleObject1.bin", "object");

            assertThat(read(file).cells()).extracting(ReadCell::text).containsExactly("a");
        } finally {
            server.stop(0);
        }
        assertThat(requests).hasValue(0);
    }

    @ParameterizedTest
    @CsvSource({
            "application/vnd.ms-excel.sheet.macroEnabled.main+xml, MACRO",
            "application/vnd.ms-excel.template.macroEnabled.main+xml, MACRO",
            "application/vnd.ms-excel.sheet.binary.macroEnabled.main, XLSB",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.template.main+xml, NOT_XLSX",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml, NOT_XLSX"})
    void otherKindsOfDocumentsAreRecognized(String type, Reason reason) {
        assertUnreadable(new XlsxFile().part(XlsxFile.CONTENT_TYPES, XlsxFile.contentTypes(type)), reason);
    }

    @Test
    void macrosAreRecognizedByTheirProject() {
        assertUnreadable(new XlsxFile().part("xl/vbaProject.bin", "macro"), Reason.MACRO);
        assertUnreadable(new XlsxFile().part("xl/other.dat", "macro").part(XlsxFile.CONTENT_TYPES,
                XlsxFile.contentTypes(XlsxFile.WORKBOOK_TYPE).replace("</Types>", "<Override PartName=\"/xl/other.dat\""
                        + " ContentType=\"application/vnd.ms-office.vbaProject\"/></Types>")), Reason.MACRO);
        // a binary workbook with macros is still reported as binary
        assertUnreadable(new XlsxFile().part("xl/vbaProject.bin", "macro").part(XlsxFile.CONTENT_TYPES,
                XlsxFile.contentTypes("application/vnd.ms-excel.sheet.binary.macroEnabled.main")), Reason.XLSB);
        // an embedded workbook with macros is not imported, so it does not matter
        assertThat(read(ofRows("<row>" + CELL + "</row>").part("xl/embeddings/a.xlsm", "object").part(
                XlsxFile.CONTENT_TYPES, XlsxFile.contentTypes(XlsxFile.WORKBOOK_TYPE).replace("</Types>",
                        "<Default Extension=\"xlsm\" ContentType=\"application/vnd.ms-excel.sheet.macroEnabled.12\"/>"
                                + "</Types>"))).cells()).hasSize(1);
    }

    /** The last one must not hide what the first one says. */
    @ParameterizedTest
    @CsvSource({
            "Override PartName=\"/xl/workbook.xml\", application/vnd.ms-excel.sheet.macroEnabled.main+xml",
            "Override PartName=\"/xl/workbook.xml\", application/vnd.ms-excel.sheet.binary.macroEnabled.main",
            "Override PartName=\"/XL/./Workbook.xml\", application/vnd.ms-excel.sheet.macroEnabled.main+xml",
            "Default Extension=\"xml\", application/vnd.ms-excel.sheet.macroEnabled.main+xml",
            "Default Extension=\"XML\", application/vnd.ms-excel.sheet.binary.macroEnabled.main",
            // the same type twice
            "Default Extension=\"xml\", application/xml"})
    void contentTypesCannotRepeat(String subject, String type) {
        String types = XlsxFile.contentTypes(XlsxFile.WORKBOOK_TYPE);
        String first = types.replaceFirst("(?=<Default)", "<" + subject + " ContentType=\"" + type + "\"/>");
        XlsxFile file = ofRows("<row>" + CELL + "</row>");
        assertThat(read(file.part(XlsxFile.CONTENT_TYPES, types)).cells()).hasSize(1);

        assertUnreadable(file.part(XlsxFile.CONTENT_TYPES, first), Reason.CORRUPTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {XlsxFile.PACKAGE_RELATIONSHIPS, XlsxFile.WORKBOOK_RELATIONSHIPS})
    void relationshipIdsCannotRepeat(String name) throws IOException {
        XlsxFile file = ofRows("<row>" + CELL + "</row>");
        String relationships = partOf(file.build(), name);
        // nobody asks for it, so only the ID is wrong
        String image = "<Relationship Id=\"rId9\" Type=\"" + XlsxFile.RELATIONSHIPS + "/image\" Target=\"a.png\"/>";
        assertThat(read(file.part(name, relationships.replace("</", image + "</"))).cells()).hasSize(1);

        assertUnreadable(file.part(name, relationships.replace("</", image + image + "</")), Reason.CORRUPTED);
    }

    @Test
    void strictWorkbooksAreRecognized() {
        String strict = "http://purl.oclc.org/ooxml/officeDocument/relationships";
        String relationships = XlsxFile.relationships(Map.of("rId1", "officeDocument xl/workbook.xml"))
                .replace(XlsxFile.RELATIONSHIPS, strict);
        String workbook = XlsxFile.workbook("<sheet name=\"a\" r:id=\"rId1\"/>")
                .replace(XlsxFile.MAIN, "http://purl.oclc.org/ooxml/spreadsheetml/main")
                .replace(XlsxFile.RELATIONSHIPS, strict);

        assertUnreadable(new XlsxFile().part(XlsxFile.PACKAGE_RELATIONSHIPS, relationships)
                .part(XlsxFile.WORKBOOK, workbook), Reason.STRICT_OPEN_XML);
    }

    @Test
    void filesThatAreNotWorkbooksAreRefused() throws Exception {
        assertUnreadable(new byte[0], Reason.NOT_XLSX);
        assertUnreadable("a,b\n1,2\n".getBytes(StandardCharsets.UTF_8), Reason.NOT_XLSX);
        assertUnreadable(new XlsxFile().without(XlsxFile.CONTENT_TYPES), Reason.NOT_XLSX);
        ByteArrayOutputStream xls = new ByteArrayOutputStream();
        try (HSSFWorkbook workbook = new HSSFWorkbook()) {
            workbook.createSheet("a").createRow(0).createCell(0).setCellValue("text");
            workbook.write(xls);
        }
        assertUnreadable(xls.toByteArray(), Reason.NOT_XLSX);
    }

    @Test
    void encryptedWorkbooksAreRecognized() throws Exception {
        ByteArrayOutputStream encrypted = new ByteArrayOutputStream();
        try (POIFSFileSystem container = new POIFSFileSystem()) {
            Encryptor encryptor = new EncryptionInfo(EncryptionMode.agile).getEncryptor();
            encryptor.confirmPassword("password");
            try (OutputStream out = encryptor.getDataStream(container)) {
                out.write(new XlsxFile().build());
            }
            container.writeFilesystem(encrypted);
        }
        assertUnreadable(encrypted.toByteArray(), Reason.ENCRYPTED);
    }

    // ---- broken -----------------------------------------------------------------------------------

    @Test
    void truncatedFilesAreRefusedWhereverTheyEnd() {
        byte[] file = ofRows("<row>" + CELL + "</row>").build();
        for (int length = 4; length < file.length; length++) {
            byte[] truncated = Arrays.copyOf(file, length);
            SheetUnreadableException refused = catchThrowableOfType(SheetUnreadableException.class,
                    () -> read(truncated));
            assertThat(refused).as("%d of %d bytes", length, file.length).isNotNull();
            assertThat(refused.reason()).isEqualTo(Reason.CORRUPTED);
        }
    }

    @Test
    void damagedFilesNeverFailInAnotherWay() {
        XlsxFile workbook = ofSheet("<cols><col min=\"1\" max=\"1\" width=\"9\" customWidth=\"1\"/></cols><sheetData><row r=\"1\">"
                + text("A1", "a_x000D_") + "<c r=\"B1\" t=\"s\"><v>0</v></c></row></sheetData>" + merges("A3:B3"))
                .part(XlsxFile.STRINGS, strings("s"));
        byte[] compressed = workbook.build();
        byte[] uncompressed = workbook.buildUncompressed();
        Random random = new Random(675);
        for (int i = 0; i < 4000; i++) {
            byte[] damaged = (i % 2 == 0 ? compressed : uncompressed).clone();
            for (int changes = 1 + random.nextInt(3); changes > 0; changes--) {
                damaged[4 + random.nextInt(damaged.length - 4)] = (byte) random.nextInt(256);
            }
            try {
                read(damaged);
            } catch (SheetUnreadableException | SheetTooLargeException e) {
                // the only two ways to refuse a file
            }
        }
    }

    @Test
    void damagedPartsNeverFailInAnotherWay() throws IOException {
        XlsxFile workbook = ofSheet("<sheetFormatPr defaultRowHeight=\"15\"/><cols><col min=\"1\" max=\"1\" width=\"9\""
                + " customWidth=\"1\"/></cols><sheetData><row r=\"1\" ht=\"15\">" + text("A1", "a_x000D_")
                + "<c r=\"B1\" t=\"s\"><v>0</v></c><c r=\"C1\" s=\"1\"><v>1</v></c></row></sheetData>" + merges("A3:B3"))
                .part(XlsxFile.STRINGS, strings("s")).part(XlsxFile.STYLES, STYLES).part(XlsxFile.THEME, THEME);
        byte[] file = workbook.build();
        String characters = "<>/\"=&;: 0159AZr\u0001\uFFFF";
        Random random = new Random(675);
        for (String name : List.of(XlsxFile.CONTENT_TYPES, XlsxFile.PACKAGE_RELATIONSHIPS, XlsxFile.WORKBOOK,
                XlsxFile.WORKBOOK_RELATIONSHIPS, XlsxFile.SHEET, XlsxFile.STRINGS, XlsxFile.STYLES, XlsxFile.THEME)) {
            String original = partOf(file, name);
            for (int i = 0; i < 500; i++) {
                int start = random.nextInt(original.length());
                int end = Math.min(original.length(), start + random.nextInt(3));
                char inserted = characters.charAt(random.nextInt(characters.length()));
                workbook.part(name, original.substring(0, start) + inserted + original.substring(end));
                try {
                    read(workbook);
                } catch (SheetUnreadableException | SheetTooLargeException e) {
                    // the only two ways to refuse a file
                }
            }
            workbook.part(name, original);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 6, 9, 12, 14, 20, 93, 95, 99})
    void otherWaysOfCompressingAreRefused(int method) {
        byte[] file = new XlsxFile().build();
        // of the first entry; its sizes are then in front of it, which most methods need
        file[6] = 0;
        file[8] = (byte) method;
        file[18] = 20;
        assertUnreadable(file, Reason.CORRUPTED);
    }

    @Test
    void contentThatDoesNotMatchItsChecksumIsRefused() {
        byte[] file = ofRows("<row>" + text("A1", "original") + "</row>").buildUncompressed();
        String changed = new String(file, StandardCharsets.ISO_8859_1).replace("original", "replaced");

        assertThat(read(file).cells()).hasSize(1);
        assertUnreadable(changed.getBytes(StandardCharsets.ISO_8859_1), Reason.CORRUPTED);
    }

    @Test
    void entryNamesCannotLeaveTheFile() throws IOException {
        String name = "aibi-675-" + UUID.randomUUID() + ".txt";
        Path outside = Path.of(System.getProperty("java.io.tmpdir"), name).toAbsolutePath();
        for (String entry : List.of("../" + name, "xl/../../" + name, "..\\" + name, outside.toString(), "\\" + name,
                "C:\\" + name)) {
            assertUnreadable(ofRows("<row>" + CELL + "</row>").part(entry, "x"), Reason.CORRUPTED);
        }
        assertThat(outside).doesNotExist();
        assertThat(Path.of("..", name)).doesNotExist();
        assertThat(Path.of(name)).doesNotExist();
    }

    /** Either of the two could be read, so only the name is wrong. */
    @ParameterizedTest
    @CsvSource({
            "xl/worksheets/sheet1.xml, xl/worksheets/sheet1.xml",
            "xl/worksheets/sheet1.xml, XL/Worksheets/Sheet1.xml",
            "xl/worksheets/sheet1.xml, xl\\worksheets\\sheet1.xml",
            // not needed
            "xl/worksheets/sheet7.xml, xl/worksheets/sheet7.xml",
            "xl/worksheets/sheet7.xml, xl/worksheets/SHEET7.xml"})
    void entryNamesCannotRepeat(String name, String repeated) {
        String sheet = XlsxFile.worksheet("<sheetData><row>" + CELL + "</row></sheetData>");
        // ZipOutputStream does not write a name twice, so it is changed afterwards
        String other = "?".repeat(repeated.length());
        byte[] file = ofRows("<row>" + CELL + "</row>").part(name, sheet).part(other, sheet).build();
        assertThat(read(file).cells()).hasSize(1);

        String bytes = new String(file, StandardCharsets.ISO_8859_1).replace(other, repeated);
        assertUnreadable(bytes.getBytes(StandardCharsets.ISO_8859_1), Reason.CORRUPTED);
    }

    @Test
    void missingPartsAreRefused() {
        for (String name : List.of(XlsxFile.PACKAGE_RELATIONSHIPS, XlsxFile.WORKBOOK, XlsxFile.WORKBOOK_RELATIONSHIPS,
                XlsxFile.SHEET)) {
            assertUnreadable(new XlsxFile().without(name), Reason.CORRUPTED);
        }
        for (String sheets : List.of("", "<sheet name=\"a\" state=\"hidden\" r:id=\"rId1\"/>",
                "<sheet name=\"a\" r:id=\"rId2\"/>", "<sheet name=\"a\" r:id=\"none\"/>", "<sheet name=\"a\"/>")) {
            assertUnreadable(new XlsxFile().part(XlsxFile.WORKBOOK, XlsxFile.workbook(sheets)), Reason.CORRUPTED);
        }
        // these can be missing
        assertThat(read(ofRows("<row>" + CELL + "</row>").without(XlsxFile.STYLES).without(XlsxFile.THEME)
                .without(XlsxFile.STRINGS)).cells()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<row><c r=\"1A\"/></row>", "<row><c r=\"A\"/></row>", "<row><c r=\"\"/></row>", "<row><c r=\"a1\"/></row>",
            "<row><c r=\"$A$1\"/></row>", "<row><c r=\"A0\"/></row>", "<row><c r=\"A2\"/></row>",
            "<row><c r=\"XFE1\"/></row>", "<row><c r=\"AAAAAAAAAAAAAAAA1\"/></row>",
            "<row r=\"1048577\"/>", "<row r=\"0\"/>", "<row r=\"-1\"/>", "<row r=\"99999999999\"/>", "<row r=\"x\"/>",
            "<row r=\"1048576\"/><row/>", "<row><c r=\"XFD1\"/><c/></row>",
            "<row><c r=\"A1\"/><c r=\"A1\"/></row>", "<row><c r=\"B1\"/><c r=\"A1\"/></row>",
            "<row r=\"2\"/><row r=\"2\"/>", "<row r=\"2\"/><row r=\"1\"/>", "<row ht=\"x\"/>", "<row ht=\"NaN\"/>",
            "<row><c><f t=\"array\" ref=\"\"/></c></row>", "<row><c><f t=\"array\" ref=\"A1:\"/></c></row>",
            "<row><c><f t=\"array\" ref=\"B2:A1\"/></c></row>", "<row><c><f t=\"array\" ref=\"A1:XFE1\"/></c></row>",
            "<row><c><f t=\"array\" ref=\"A1:B2:C3\"/></c></row>", "<row><c><f t=\"dataTable\" ref=\"x\"/></c></row>",
            "<row><c t=\"s\"><v>7</v></c></row>", "<row><c t=\"s\"><v>-1</v></c></row>",
            "<row><c t=\"s\"><v>x</v></c></row>", "<row></c></row>", "<row>"})
    void wrongPositionsAndNumbersAreRefused(String rows) {
        assertUnreadable(ofRows(rows), Reason.CORRUPTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<mergeCells><mergeCell ref=\"A1:B2\"/><mergeCell ref=\"B2:C3\"/></mergeCells>",
            "<mergeCells><mergeCell ref=\"A1:B2\"/><mergeCell ref=\"A1:B2\"/></mergeCells>",
            "<mergeCells><mergeCell ref=\"B2:A1\"/></mergeCells>", "<mergeCells><mergeCell ref=\"A1:\"/></mergeCells>",
            "<mergeCells><mergeCell/></mergeCells>", "<mergeCells><mergeCell ref=\"A1:B2:C3\"/></mergeCells>",
            "<mergeCells><mergeCell ref=\"A1:XFE1\"/></mergeCells>", "<mergeCells/><sheetData/>",
            "<sheetData/><sheetData/>", "<mergeCells/><mergeCells/>", "<sheetData/><cols/>", "<cols/><cols/>",
            "<cols><col min=\"2\" max=\"1\"/></cols>", "<cols><col/></cols>", "<cols><col min=\"0\" max=\"1\"/></cols>",
            "<cols><col min=\"1\" max=\"3\" hidden=\"1\"/><col min=\"2\" max=\"2\"/></cols>"})
    void wrongRegionsAndSectionsAreRefused(String content) {
        assertUnreadable(ofSheet(content), Reason.CORRUPTED);
    }

    @Test
    void theLastPositionsOfExcelTakeNoMemory() {
        assertTooLarge(ofRows("<row r=\"1048576\">" + text("XFD1048576", "x") + "</row>"), Limit.ROWS, 200, 1_048_576,
                16_384);
        assertTooLarge(ofSheet(merges("A1:XFD1048576")), Limit.ROWS, 200, 1, 1);
        assertTooLarge(ofSheet(merges("B7:XFD7")), Limit.COLUMNS, 50, 7, 2);
    }

    // ---- traces -----------------------------------------------------------------------------------

    @Test
    void writesNoFilesAndLogsNothing() {
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        events.start();
        root.addAppender(events);
        TempFileCreationStrategy noFiles = new TempFileCreationStrategy() {
            @Override
            public java.io.File createTempFile(String prefix, String suffix) {
                throw new AssertionError("temporary file");
            }

            @Override
            public java.io.File createTempDirectory(String prefix) {
                throw new AssertionError("temporary folder");
            }
        };
        try {
            TempFile.withStrategy(noFiles, () -> {
                assertThat(read(ofRows("<row>" + text("A1", "a") + "</row>")
                        .part("xl/media/image1.png", out -> writeZeros(out, 8 * MB))).cells()).hasSize(1);
                // these can be missing
                assertThat(read(ofRows("<row>" + CELL + "</row>").without(XlsxFile.STRINGS).without(XlsxFile.STYLES)
                        .without(XlsxFile.THEME)).cells()).hasSize(1);
                assertUnreadable(ofRows("<row><c r=\"SECRET\"/></row>"), Reason.CORRUPTED);
                assertUnreadable(ofRows("<SECRET>"), Reason.CORRUPTED);
                assertUnreadable(ofRows("<row>" + text("A1", "SECRET".repeat(200)) + "</row>"),
                        Reason.CELL_TEXT_TOO_LONG);
                assertUnreadable(new XlsxFile().part("../SECRET", "x"), Reason.CORRUPTED);
                return null;
            });
        } finally {
            root.detachAppender(events);
        }
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage).isEmpty();
    }
}
