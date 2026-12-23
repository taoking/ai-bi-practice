package org.aibi.datasource.access;

import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.AdminOnly;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

/**
 * {@code /api/datasources/{id}/access} (PRD US-95), both {@code x-roles: [ADMIN]}. In the contract but not implemented
 * yet (CR-007, #485). Every call that gets past the body and role checks is refused with 400: grants are not enforced,
 * so an answer that looks like success would make administrators believe a datasource is restricted.
 */
@RestController
class DatasourceAccessController {

    static final String READ_UNSUPPORTED_MESSAGE = "暂不支持数据源使用授权";
    static final String UPDATE_UNSUPPORTED_MESSAGE = "暂不支持数据源使用授权，没有保存任何修改";

    /** {@code getDatasourceAccess}. */
    @AdminOnly
    @GetMapping("/api/datasources/{id}/access")
    DatasourceAccessSettings get(@PathVariable("id") long id) {
        throw new ApiException(ErrorCode.BAD_REQUEST, READ_UNSUPPORTED_MESSAGE);
    }

    /** {@code updateDatasourceAccess}. */
    @AdminOnly
    @PutMapping(path = "/api/datasources/{id}/access", consumes = MediaType.APPLICATION_JSON_VALUE)
    DatasourceAccessSettings update(@PathVariable("id") long id, @Valid @RequestBody DatasourceAccessUpdateRequest body) {
        throw new ValidationFailedException(List.of(new FieldErrorItem("accessMode", FieldErrorItem.INVALID_VALUE,
                UPDATE_UNSUPPORTED_MESSAGE)));
    }
}
