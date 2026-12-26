package archfixture.export;

import archfixture.common.audit.AuditRecorder;
import org.apache.poi.ss.usermodel.Workbook;

/** Allowed: export may depend on common and Apache POI. */
public class GoodExport {
    AuditRecorder audit;
    Workbook workbook;
}
