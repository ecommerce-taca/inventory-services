package com.taca.inventory.adjustment.dto;

import java.util.List;

public record PagedResult<T>(
        List<T> items,
        int page,
        int size,
        long total,
        int totalPages
) {
    public static <T> PagedResult<T> of(List<T> items, int page, int size, long total) {
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / size);
        return new PagedResult<>(List.copyOf(items), page, size, total, totalPages);
    }
}