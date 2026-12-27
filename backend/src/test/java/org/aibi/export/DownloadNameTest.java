package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The cases of {@code ReportExportAdapterTest}, whose method this one was copied from. */
class DownloadNameTest {

    /** Name, ASCII fallback and the decoded {@code filename*}, both without the extension. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "Sales 2026           | Sales 2026        | Sales 2026",
            "月度报表             | report            | 月度报表",
            "华东 2026-06         | __ 2026-06        | 华东 2026-06",
            "a😀b                 | a_b               | a😀b",
            "a\"b                 | a b               | a b",
            "a;b                  | a b               | a b",
            "a/b\\c               | a b c             | a b c",
            "../../etc/passwd     | .. .. etc passwd  | .. .. etc passwd",
            "50% off's (*)        | 50_ off's (*)     | 50% off's (*)",
            "%0d%0aX: y           | _0d_0aX: y        | %0d%0aX: y",
    })
    void theNameIsCleanedForBothParameters(String name, String ascii, String full) {
        assertName(name, ascii, full);
    }

    @Test
    void controlCharactersCannotEndTheHeader() {
        assertName("a\r\nSet-Cookie: x=1", "a  Set-Cookie: x=1", "a  Set-Cookie: x=1");
        assertName("a\tb\u0000c\u007Fd\u0085e", "a b c d e", "a b c d e");
        assertName("a\u2028b\u2029c\u202Ed\u2066e\u200Ff", "a b c d e f", "a b c d e f");
        assertName("\"; filename=\"evil.exe", "filename= evil.exe", "filename= evil.exe");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "///", "\r\n", "\";\\/", "\u202E"})
    void aNameWithNothingLeftIsReplaced(String name) {
        assertName(name, "report", "report");
    }

    private static void assertName(String name, String ascii, String full) {
        String header = DownloadName.contentDisposition(name);

        // Printable ASCII, and exactly one quoted string: nothing of the name can add a parameter or a header.
        assertThat(header).matches("attachment; filename=\"[ -~&&[^\"\\\\;/%]]+\"; "
                + "filename\\*=UTF-8''(?:[A-Za-z0-9!#$&+.^_`|~-]|%[0-9A-F]{2})+");
        assertThat(header).startsWith("attachment; filename=\"" + ascii + ".xlsx\"; ");
        String encoded = header.substring(header.indexOf("''") + 2).replace("+", "%2B");
        assertThat(URLDecoder.decode(encoded, StandardCharsets.UTF_8)).isEqualTo(full + ".xlsx");
    }
}
