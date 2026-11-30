package org.aibi.common.web;

import java.util.Objects;

/**
 * The parsed list parameters of PRD §2.6 ({@code page}, {@code size}, {@code sort}, {@code q}), resolved by
 * {@link PageQueryArgumentResolver}. Already validated: {@code page >= 1}, {@code 1 <= size <= 100},
 * {@code sort} from the endpoint's {@link SortWhitelist}, {@code q} stripped and at most 64 characters.
 *
 * @param q search text, stripped; {@code null} when absent or blank (do not add a search condition then)
 */
public record PageQuery(int page, int size, Sort sort, String q) {

    public static final int DEFAULT_PAGE = 1;
    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 100;
    public static final int MAX_Q_LENGTH = 64;

    public PageQuery {
        if (page < 1) {
            throw new IllegalArgumentException("page must be >= 1");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new IllegalArgumentException("size must be 1-" + MAX_SIZE);
        }
        Objects.requireNonNull(sort, "sort");
        if (q != null && q.isBlank()) {
            q = null;
        }
    }

    /** Rows to skip; a {@code long} because {@code page * size} can exceed {@code int}. */
    public long offset() {
        return (long) (page - 1) * size;
    }

    public record Sort(SortField field, Direction direction) {

        public Sort {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(direction, "direction");
        }
    }

    public enum Direction {
        ASC, DESC
    }
}
