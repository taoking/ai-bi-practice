package org.aibi.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class CauseChainTest {

    @Test
    void nullHasNoCauses() {
        assertThat(CauseChain.first(null, Throwable::getMessage)).isEmpty();
    }

    @Test
    void skipsNullResultsAndStopsAtFirstMatch() {
        Exception outer = new Exception(null, new Exception("first", new Exception("second")));
        assertThat(CauseChain.first(outer, Throwable::getMessage)).contains("first");
    }

    @Test
    void includesOuterExceptionAndStopsAtFirstRepeatedInstance() {
        Exception first = new Exception();
        Exception second = new Exception(first);
        first.initCause(second);
        Exception outer = new Exception(first);
        List<Throwable> visited = new ArrayList<>();

        assertThat(CauseChain.first(outer, t -> {
            visited.add(t);
            return visited.size() > 3 ? t : null;
        })).isEmpty();
        assertThat(visited).containsExactly(outer, first, second);
    }

    @Test
    void visitsSelfReferencingExceptionOnlyOnce() {
        Exception self = new Exception() {
            @Override
            public Throwable getCause() {
                return this;
            }
        };
        List<Throwable> visited = new ArrayList<>();
        assertThat(CauseChain.first(self, t -> {
            visited.add(t);
            return visited.size() > 1 ? t : null;
        })).isEmpty();
        assertThat(visited).containsExactly(self);
    }
}
