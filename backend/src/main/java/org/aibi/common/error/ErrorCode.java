package org.aibi.common.error;

import org.springframework.http.HttpStatus;

/**
 * The 41 error codes of PRD §2.4, one-to-one with {@code ErrorCode} in {@code docs/03-设计/openapi.yaml}.
 *
 * <p>Codes follow the contract: never rename one or change its HTTP status. {@code ErrorCodeContractTest}
 * compares this enum with the contract.
 */
public enum ErrorCode {

    BAD_REQUEST(HttpStatus.BAD_REQUEST, "请求格式不正确"),
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "请求参数校验未通过"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "未登录或会话已过期，请重新登录"),
    BAD_CREDENTIALS(HttpStatus.UNAUTHORIZED, "用户名或密码错误"),
    ACCOUNT_DISABLED(HttpStatus.FORBIDDEN, "账号已被禁用"),
    CSRF_INVALID(HttpStatus.FORBIDDEN, "安全校验失败，请刷新页面后重试"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "没有权限执行此操作"),
    DATASOURCE_NOT_GRANTED(HttpStatus.FORBIDDEN, "你没有这个数据源的使用授权，请联系管理员"),
    REPORT_NOT_PUBLISHED(HttpStatus.FORBIDDEN, "这份报表还没有发布，只有所有者和管理员能看"),
    RESOURCE_NOT_VISIBLE(HttpStatus.FORBIDDEN, "你没有权限查看该资源"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "资源不存在"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "不支持该请求方法"),
    VERSION_CONFLICT(HttpStatus.CONFLICT, "该内容已被其他人修改"),
    RESOURCE_IN_USE(HttpStatus.CONFLICT, "该资源正在被引用，不能删除"),
    DUPLICATE_NAME(HttpStatus.CONFLICT, "名称已存在"),
    LAST_ADMIN(HttpStatus.CONFLICT, "操作会导致系统没有可用的管理员"),
    PAYLOAD_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "请求体超过大小上限"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "不支持请求的 Content-Type"),
    DATASOURCE_CONNECTION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "无法连接到数据源"),
    DATASOURCE_SUPERUSER_FORBIDDEN(HttpStatus.UNPROCESSABLE_CONTENT, "数据源账号是超级用户或拥有同等权限，不能保存"),
    DATASOURCE_WRITE_RISK_UNACKNOWLEDGED(HttpStatus.UNPROCESSABLE_CONTENT, "数据源账号有写权限或无法判定，请确认风险后再保存"),
    DATASOURCE_TARGET_FORBIDDEN(HttpStatus.UNPROCESSABLE_CONTENT, "数据源不能指向系统元数据库"),
    CHART_SPEC_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "图表配置不合法"),
    PIVOT_TOO_MANY_COLUMNS(HttpStatus.UNPROCESSABLE_CONTENT, "透视表的列超过 200 列，请把列维度移到行上，或缩小筛选范围"),
    REPORT_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "报表模板有错误"),
    REPORT_DATA_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "报表需要所有者处理"),
    REPORT_TOO_LARGE(HttpStatus.UNPROCESSABLE_CONTENT, "数据太多，请缩小参数范围"),
    REPORT_IMPORT_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "这个 Excel 文件不能当表样用"),
    SQL_PARSE_ERROR(HttpStatus.UNPROCESSABLE_CONTENT, "SQL 解析失败"),
    SQL_NOT_ALLOWED(HttpStatus.UNPROCESSABLE_CONTENT, "只允许单条只读 SELECT 语句"),
    DATASET_FIELD_IN_USE(HttpStatus.UNPROCESSABLE_CONTENT, "修改会删掉正在被引用的字段"),
    LOGIN_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "登录失败次数过多，请稍后再试"),
    DATASOURCE_UNAVAILABLE(HttpStatus.BAD_GATEWAY, "无法连接数据源"),
    QUERY_FAILED(HttpStatus.BAD_GATEWAY, "数据源执行查询出错"),
    QUERY_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "数据源繁忙，请稍后再试"),
    IMPORT_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "正在处理的文件太多，请稍后再试"),
    QUERY_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "查询超时，已取消"),
    CREDENTIAL_DECRYPT_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "数据源密码无法解密，请检查加密密钥配置，或重新填写该数据源的密码"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误"),
    /** Returned by Nginx only (backend not responding); listed to mirror the contract. */
    BACKEND_UNAVAILABLE(HttpStatus.BAD_GATEWAY, "无法连接服务器"),
    /** Returned by Nginx only (proxy timeout); listed to mirror the contract. */
    GATEWAY_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "服务器响应超时");

    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(HttpStatus status, String defaultMessage) {
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    public HttpStatus status() {
        return status;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
