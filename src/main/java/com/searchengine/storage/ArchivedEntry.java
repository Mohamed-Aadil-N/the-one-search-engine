package com.searchengine.storage;

import java.util.Set;

public record ArchivedEntry(
        int docId,
        String title,
        String sourcePath,
        String snapshotId,
        Set<String> terms
) {}
