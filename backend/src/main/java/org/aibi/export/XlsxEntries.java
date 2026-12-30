package org.aibi.export;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;

import org.aibi.export.SheetUnreadableException.Reason;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;

/**
 * Unpacks an untrusted zip in memory, counting what really comes out instead of trusting the sizes it declares. Entry
 * names are never used as file names.
 */
final class XlsxEntries {

    /** Contract {@code UNPACKED_TOO_LARGE}, 迭代计划 v2.0 Sprint 6 §5.3. */
    static final int MAX_ENTRIES = 1000;
    static final int MAX_TOTAL_BYTES = 10 * 1024 * 1024;
    /** Of parts that end up as objects in memory: styles, theme, content types, relationships, workbook. */
    static final int MAX_MODEL_PART_BYTES = 1024 * 1024;

    static final String CONTENT_TYPES = "[content_types].xml";
    static final String RELATIONSHIPS_EXTENSION = ".rels";

    private static final byte[] ZIP_ENTRY = {'P', 'K', 3, 4};
    private static final byte[] ZIP_END = {'P', 'K', 5, 6};
    private static final int ZIP_END_LENGTH = 22;
    private static final int ZIP_MAX_COMMENT_LENGTH = 0xFFFF;
    private static final byte[] OLE2 = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A,
            (byte) 0xE1};
    /** Stream of an encrypted workbook, as a directory entry of the OLE2 container spells it. */
    private static final byte[] ENCRYPTED_PACKAGE = "EncryptedPackage\0".getBytes(StandardCharsets.UTF_16LE);

    private XlsxEntries() {
    }

    /** Contents by {@link #key}. */
    static Map<String, byte[]> unpack(byte[] file, Deadline deadline) {
        checkSignature(file);
        Map<String, byte[]> entries = new HashMap<>();
        int total = 0;
        // Not java.util.zip.ZipInputStream: it cannot read files of SXSSFWorkbook, such as our own exports, whose zip64
        // sizes follow small entries. Names that are not UTF-8 belong to parts nobody asks for, such as images.
        try (ZipArchiveInputStream zip = new EntryStream(deadline.guard(new ByteArrayInputStream(file)))) {
            ZipArchiveEntry entry = zip.getNextEntry();
            while (entry != null) {
                if (entries.size() == MAX_ENTRIES) {
                    throw new SheetUnreadableException(Reason.UNPACKED_TOO_LARGE);
                }
                String key = key(entry.getName());
                checkName(key);
                if (entry.getMethod() != ZipEntry.STORED && entry.getMethod() != ZipEntry.DEFLATED) {
                    throw SheetUnreadableException.corrupted();
                }
                int max = MAX_TOTAL_BYTES - total;
                if (key.equals(CONTENT_TYPES) || key.endsWith(RELATIONSHIPS_EXTENSION)) {
                    max = Math.min(max, MAX_MODEL_PART_BYTES);
                }
                byte[] content = readAtMost(deadline.guard(zip), max);
                total += content.length;
                if (entries.putIfAbsent(key, content) != null) {
                    throw SheetUnreadableException.corrupted();
                }
                ZipArchiveEntry next = zip.getNextEntry();
                // known only now if it follows the content
                if (entry.getCrc() != crcOf(content)) {
                    throw SheetUnreadableException.corrupted();
                }
                entry = next;
            }
        } catch (IOException e) {
            throw SheetUnreadableException.corrupted();
        }
        // the stream ends quietly when the file is cut off between or within entry headers
        if (!hasEndRecord(file)) {
            throw SheetUnreadableException.corrupted();
        }
        return entries;
    }

    private static final class EntryStream extends ZipArchiveInputStream {
        EntryStream(InputStream in) {
            super(in, StandardCharsets.ISO_8859_1.name(), false);
        }

        /** The library for this method is not there, which would be an error of the server and not of the file. */
        @Override
        protected InputStream createZstdInputStream(InputStream in) throws IOException {
            throw new ZipException("unsupported method");
        }
    }

    /** Part names are compared without case (OPC); some writers use backslashes. */
    static String key(String name) {
        return name.replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    private static void checkSignature(byte[] file) {
        if (startsWith(file, 0, ZIP_ENTRY)) {
            return;
        }
        throw new SheetUnreadableException(
                startsWith(file, 0, OLE2) && contains(file, ENCRYPTED_PACKAGE) ? Reason.ENCRYPTED : Reason.NOT_XLSX);
    }

    private static void checkName(String key) {
        boolean absolute = key.startsWith("/") || (key.length() > 1 && key.charAt(1) == ':');
        if (absolute || Arrays.asList(key.split("/")).contains("..")) {
            throw SheetUnreadableException.corrupted();
        }
    }

    private static byte[] readAtMost(InputStream in, int max) throws IOException {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
            if (read > max - content.size()) {
                throw new SheetUnreadableException(Reason.UNPACKED_TOO_LARGE);
            }
            content.write(buffer, 0, read);
        }
        return content.toByteArray();
    }

    static long crcOf(byte[] content) {
        CRC32 crc = new CRC32();
        crc.update(content);
        return crc.getValue();
    }

    private static boolean hasEndRecord(byte[] file) {
        int last = file.length - ZIP_END_LENGTH;
        for (int i = last; i >= Math.max(0, last - ZIP_MAX_COMMENT_LENGTH); i--) {
            if (startsWith(file, i, ZIP_END)) {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(byte[] file, byte[] wanted) {
        for (int i = 0; i <= file.length - wanted.length; i++) {
            if (startsWith(file, i, wanted)) {
                return true;
            }
        }
        return false;
    }

    private static boolean startsWith(byte[] file, int offset, byte[] wanted) {
        return file.length - offset >= wanted.length
                && Arrays.equals(file, offset, offset + wanted.length, wanted, 0, wanted.length);
    }
}
