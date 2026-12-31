package io.foliumprism.model;

import io.foliumprism.model.enums.RecordType;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 来自固定输入清单的仓库版本，普通目录或未知版本不假定工作树干净
 */
public record Repository(String repoKey, String vcs, String revision, Boolean dirty) implements Fact {

    public Repository {
        if (!Set.of("GIT", "DIRECTORY", "UNKNOWN").contains(vcs)
                || ("GIT".equals(vcs) ? revision == null || !revision.matches("[a-f0-9]{40}([a-f0-9]{24})?")
                : revision != null || dirty != null)) {
            throw new IllegalArgumentException("仓库版本与来源不符");
        }
    }

    @Override
    public RecordType type() {
        return RecordType.REPOSITORY;
    }

    @Override
    public List<?> key() {
        return List.of(repoKey);
    }

    @Override
    public Map<String, ?> data() {
        Map<String, Object> data = new HashMap<>();
        data.put("repo_key", repoKey);
        data.put("vcs", vcs);
        data.put("revision", revision);
        data.put("dirty", dirty);
        return Collections.unmodifiableMap(data);
    }
}
