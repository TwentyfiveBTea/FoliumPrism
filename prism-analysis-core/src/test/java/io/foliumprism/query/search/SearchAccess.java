package io.foliumprism.query.search;

import io.foliumprism.query.QueryControl;

import java.util.Set;

record SearchAccess(Set<String> hidden) implements QueryControl {

    @Override
    public boolean visible(String id) {
        return !hidden.contains(id);
    }

    @Override
    public void check() {}

    @Override
    public void visitEdge() {
        check();
    }
}
