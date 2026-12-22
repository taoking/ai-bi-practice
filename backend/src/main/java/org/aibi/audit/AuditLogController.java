package org.aibi.audit;

import java.beans.PropertyEditorSupport;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import jakarta.validation.constraints.Positive;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.AdminOnly;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code /api/audit-logs} (openapi tag {@code audit}, PRD US-93): {@code x-roles: [ADMIN]}, read only. */
@RestController
public class AuditLogController {

    private final AuditLogService service;

    AuditLogController(AuditLogService service) {
        this.service = service;
    }

    @InitBinder
    void bindUtcInstants(WebDataBinder binder) {
        binder.registerCustomEditor(Instant.class, new UtcInstantEditor());
    }

    /**
     * {@code listAuditLogs}. A single invalid parameter fails while the arguments are resolved, before the role
     * check; the two combinations are checked in here, after it (PRD §2.5).
     */
    @AdminOnly
    @GetMapping("/api/audit-logs")
    PageResult<AuditLogResponse> list(
            @SortWhitelist(value = AuditSort.class, defaultSort = "occurredAt,desc") PageQuery query,
            @RequestParam(name = "action", required = false) AuditAction action,
            @RequestParam(name = "targetType", required = false) AuditTargetType targetType,
            @RequestParam(name = "targetId", required = false) @Positive(message = "必须是正整数") Long targetId,
            @RequestParam(name = "from", required = false) Instant from,
            @RequestParam(name = "to", required = false) Instant to) {
        checkCombinations(targetType, targetId, from, to);
        return service.list(query, new AuditLogFilter(action, targetType, targetId, from, to));
    }

    private static void checkCombinations(AuditTargetType targetType, Long targetId, Instant from, Instant to) {
        List<FieldErrorItem> errors = new ArrayList<>();
        if (targetId != null && targetType == null) {
            errors.add(new FieldErrorItem("targetType", FieldErrorItem.REQUIRED, "按对象 ID 筛选时必须指定对象类型"));
        }
        if (from != null && to != null && !from.isBefore(to)) {
            errors.add(new FieldErrorItem("to", FieldErrorItem.INVALID_VALUE, "结束时间必须晚于开始时间"));
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
    }

    /**
     * Only ISO 8601 in UTC with a four-digit year. Spring's own conversion also takes RFC 1123 dates, epoch
     * milliseconds and years beyond what PostgreSQL can store, which would be a 500.
     */
    private static final class UtcInstantEditor extends PropertyEditorSupport {

        private static final Pattern UTC =
                Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z");

        @Override
        public void setAsText(String text) {
            if (text.isEmpty()) {
                setValue(null);
                return;
            }
            if (!UTC.matcher(text).matches()) {
                throw new IllegalArgumentException("not an ISO 8601 UTC time");
            }
            // DateTimeParseException, e.g. for month 13, is not an IllegalArgumentException.
            try {
                setValue(Instant.parse(text));
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("not an ISO 8601 UTC time", e);
            }
        }
    }
}
