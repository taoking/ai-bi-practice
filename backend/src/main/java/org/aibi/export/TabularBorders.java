package org.aibi.export;

/**
 * Borders of a cell, {@code null} for an edge without one (架构 §2.16.3). On a merged cell they are the frame of the
 * whole region.
 */
public record TabularBorders(TabularBorder top, TabularBorder right, TabularBorder bottom, TabularBorder left) {

    boolean isEmpty() {
        return top == null && right == null && bottom == null && left == null;
    }
}
