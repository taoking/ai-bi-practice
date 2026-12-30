package org.aibi.export;

import java.util.BitSet;

/** Which rows, or which columns, of a worksheet are hidden, and what number the others have without them. 1-based. */
final class LineVisibility {

    private final int count;
    private final BitSet hidden;
    /** Hidden lines before each 64 lines, so that numbers need no counting from the start. */
    private int[] hiddenBefore;

    LineVisibility(int count) {
        this.count = count;
        this.hidden = new BitSet(count + 1);
    }

    /** Only before the first question. */
    void set(int first, int last, boolean isHidden) {
        hidden.set(first, last + 1, isHidden);
    }

    void setAll(boolean isHidden) {
        set(1, count, isHidden);
    }

    boolean isHidden(int line) {
        return hidden.get(line);
    }

    /** Hidden lines in {@code 1..line}. */
    int hiddenUpTo(int line) {
        if (hiddenBefore == null) {
            hiddenBefore = new int[count / Long.SIZE + 1];
            for (int line64 = 1; line64 < hiddenBefore.length; line64++) {
                int start = line64 * Long.SIZE;
                hiddenBefore[line64] = hiddenBefore[line64 - 1] + hidden.get(start - Long.SIZE, start).cardinality();
            }
        }
        int block = line / Long.SIZE;
        return hiddenBefore[block] + hidden.get(block * Long.SIZE, line + 1).cardinality();
    }

    /** Lines in {@code 1..line} that are not hidden: the number of {@code line} if it is not hidden itself. */
    int visibleUpTo(int line) {
        return line - hiddenUpTo(line);
    }

    int visibleBetween(int first, int last) {
        return visibleUpTo(last) - visibleUpTo(first - 1);
    }
}
