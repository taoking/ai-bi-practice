package org.aibi.common.web;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Required on every {@link PageQuery} controller parameter: the sort fields this list endpoint allows.
 *
 * <pre>{@code
 * @AdminOnly
 * @GetMapping("/api/users")
 * PageResult<UserResponse> list(@SortWhitelist(UserSort.class) PageQuery query) { ... }
 * }</pre>
 *
 * <p>The parameters are checked while Spring MVC resolves arguments, before the role annotation runs,
 * so an invalid {@code sort} is 400 even for a role that would get 403 (PRD §2.5).
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface SortWhitelist {

    /** An enum implementing {@link SortField}, one constant per entry of {@code x-sort-fields}. */
    Class<? extends SortField> value();

    /** Used when the request has no {@code sort}; PRD §2.6 default. */
    String defaultSort() default "updatedAt,desc";

    /** The endpoint has no {@code sort} parameter: it is ignored like any unknown one, {@link #defaultSort} applies. */
    boolean fixed() default false;

    /** Used when the request has no {@code size}: 1 to {@link PageQuery#MAX_SIZE}. */
    int defaultSize() default PageQuery.DEFAULT_SIZE;
}
