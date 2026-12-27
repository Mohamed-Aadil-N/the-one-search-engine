package com.searchengine.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public class LocalSnapshotStorage implements StorageService {
    private final Path rootDir;

    public LocalSnapshotStorage(Path rootDir) throws IOException {
        this.rootDir = rootDir;
        Files.createDirectories(rootDir);
    }

    @Override
    public Path writeGzipSnapshot(String snapshotId, byte[] rawPayload) throws IOException {
        Path target = rootDir.resolve("index-" + snapshotId + ".bin.gz");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(rawPayload);
        }
        Files.write(target, baos.toByteArray());
        return target;
    }

    @Override
    public Optional<byte[]> readLatestGzipSnapshot() throws IOException {
        if (!Files.isDirectory(rootDir)) return Optional.empty();
        Optional<Path> latest;
        try (Stream<Path> stream = Files.list(rootDir)) {
            latest = stream
                    .filter(p -> p.getFileName().toString().endsWith(".bin.gz"))
                    .max(Comparator.comparing(p -> p.getFileName().toString()));
        }
        if (latest.isEmpty()) return Optional.empty();

        byte[] compressed = Files.readAllBytes(latest.get());
        try (GZIPInputStream gzis = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = gzis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return Optional.of(out.toByteArray());
        }
    }

    @Override
    public void writeManifestJson(String manifestJson) throws IOException {
        Files.writeString(rootDir.resolve("manifest.json"), manifestJson, StandardCharsets.UTF_8);
    }

    @Override
    public Optional<String> readManifestJson() throws IOException {
        Path manifest = rootDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) return Optional.empty();
        return Optional.of(Files.readString(manifest, StandardCharsets.UTF_8));
    }
}
