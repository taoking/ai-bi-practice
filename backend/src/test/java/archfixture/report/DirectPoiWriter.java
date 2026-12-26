package archfixture.report;

import org.apache.poi.ss.usermodel.Workbook;

/** Violates rule 10: classes outside export must not depend on Apache POI. */
public class DirectPoiWriter {
    Workbook workbook;
}
