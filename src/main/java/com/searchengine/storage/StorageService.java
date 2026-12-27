package com.searchengine.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

public interface StorageService {
    Path writeGzipSnapshot(String snapshotId, byte[] rawPayload) throws IOException;
    Optional<byte[]> readLatestGzipSnapshot() throws IOException;
    void writeManifestJson(String manifestJson) throws IOException;
    Optional<String> readManifestJson() throws IOException;
}

