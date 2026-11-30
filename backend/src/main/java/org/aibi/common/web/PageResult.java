package org.aibi.common.web;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a list response, {@code {items, page, size, total}} (PRD §2.6). A page past the end has
 * no items and the real {@code total}.
 */
public record PageResult<T>(List<T> items, int page, int size, long total) {

    public PageResult {
        items = List.copyOf(items);
    }

    public <R> PageResult<R> map(Function<? super T, ? extends R> mapper) {
        return new PageResult<>(items.stream().<R>map(mapper).toList(), page, size, total);
    }
}
