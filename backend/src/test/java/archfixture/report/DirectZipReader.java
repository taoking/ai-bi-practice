package archfixture.report;

import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;

/** Violates rule 10: classes outside export must not depend on the zip library that comes with Apache POI. */
public class DirectZipReader {
    ZipArchiveInputStream zip;
}
