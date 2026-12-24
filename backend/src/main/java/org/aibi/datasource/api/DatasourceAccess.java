package org.aibi.datasource.api;

import org.aibi.common.security.CurrentUser;

/**
 * Who may use which datasource (PRD US-95, CR-007, 架构 §2.14): an ADMIN every one, an EDITOR those open to all editors
 * and those granted to them, nobody else any. Looked up on every call, never cached: a change counts from the next
 * request on.
 *
 * <p>A datasource that does not exist is not usable for an EDITOR. Callers look it up first and answer 404.
 */
public interface DatasourceAccess {

    /** One primary key lookup for an EDITOR, no query for the other roles. */
    boolean canUse(CurrentUser user, long datasourceId);

    /**
     * @throws org.aibi.common.error.ApiException 403 {@code DATASOURCE_NOT_GRANTED} unless {@link #canUse}; the refusal
     *         is logged as {@code datasource.access_denied}
     */
    void requireUsable(CurrentUser user, long datasourceId);

    /** For lists: put it into the condition of the rows and of {@code total} alike. */
    UsableDatasources usable(CurrentUser user);
}
