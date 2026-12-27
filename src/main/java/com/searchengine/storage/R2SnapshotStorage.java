package com.searchengine.storage;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public class R2SnapshotStorage implements StorageService {
    private static final String REGION = "auto";
    private static final String SERVICE = "s3";
    private static final Pattern KEY_TAG = Pattern.compile("<Key>([^<]+)</Key>");
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT);
    private static final DateTimeFormatter DATE_STAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT);

    private final URI endpointUri;
    private final String host;
    private final String bucket;
    private final String accessKeyId;
    private final String secretAccessKey;
    private final HttpClient httpClient;

    public R2SnapshotStorage(String endpoint,
                             String bucket,
                             String accessKeyId,
                             String secretAccessKey) {
        String normalized = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.endpointUri = URI.create(normalized);
        this.host = this.endpointUri.getAuthority();
        this.bucket = bucket;
        this.accessKeyId = accessKeyId;
        this.secretAccessKey = secretAccessKey;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public static Optional<R2SnapshotStorage> fromEnv() {
        String endpoint = System.getenv("R2_ENDPOINT");
        String bucket = System.getenv("R2_BUCKET");
        String accessKey = System.getenv("R2_ACCESS_KEY_ID");
        String secretKey = System.getenv("R2_SECRET_ACCESS_KEY");
        if (isBlank(endpoint) || isBlank(bucket) || isBlank(accessKey) || isBlank(secretKey)) {
            return Optional.empty();
        }
        return Optional.of(new R2SnapshotStorage(endpoint.trim(), bucket.trim(), accessKey.trim(), secretKey.trim()));
    }

    @Override
    public Path writeGzipSnapshot(String snapshotId, byte[] rawPayload) throws IOException {
        String key = "index-" + snapshotId + ".bin.gz";
        byte[] compressed = gzip(rawPayload);
        putObject(key, compressed, "application/gzip");
        return Paths.get("r2://" + bucket + "/" + key);
    }

    @Override
    public Optional<byte[]> readLatestGzipSnapshot() throws IOException {
        String xml = listKeys("index-");
        String latestKey = null;
        Matcher m = KEY_TAG.matcher(xml);
        while (m.find()) {
            String key = m.group(1);
            if (key.endsWith(".bin.gz") && (latestKey == null || key.compareTo(latestKey) > 0)) {
                latestKey = key;
            }
        }
        if (latestKey == null) return Optional.empty();

        byte[] compressed = getObject(latestKey).orElse(null);
        if (compressed == null) return Optional.empty();
        return Optional.of(gunzip(compressed));
    }

    @Override
    public void writeManifestJson(String manifestJson) throws IOException {
        putObject("manifest.json", manifestJson.getBytes(StandardCharsets.UTF_8), "application/json; charset=utf-8");
    }

    @Override
    public Optional<String> readManifestJson() throws IOException {
        return getObject("manifest.json").map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    private void putObject(String key, byte[] body, String contentType) throws IOException {
        String canonicalUri = "/" + encodePathSegment(bucket) + "/" + encodeKey(key);
        URI uri = endpointUri.resolve(canonicalUri);
        HttpRequest req = signedRequest("PUT", uri, canonicalUri, "", body, contentType).build();
        HttpResponse<byte[]> res = send(req);
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw new IOException("R2 PUT failed (" + res.statusCode() + ") for key " + key + ": "
                    + new String(res.body(), StandardCharsets.UTF_8));
        }
    }

    private Optional<byte[]> getObject(String key) throws IOException {
        String canonicalUri = "/" + encodePathSegment(bucket) + "/" + encodeKey(key);
        URI uri = endpointUri.resolve(canonicalUri);
        HttpRequest req = signedRequest("GET", uri, canonicalUri, "", new byte[0], null).build();
        HttpResponse<byte[]> res = send(req);
        if (res.statusCode() == 404) return Optional.empty();
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw new IOException("R2 GET failed (" + res.statusCode() + ") for key " + key + ": "
                    + new String(res.body(), StandardCharsets.UTF_8));
        }
        return Optional.of(res.body());
    }

    private String listKeys(String prefix) throws IOException {
        String canonicalUri = "/" + encodePathSegment(bucket);
        String rawQuery = "list-type=2&prefix=" + urlEncode(prefix);
        String canonicalQuery = "list-type=2&prefix=" + urlEncode(prefix);
        URI uri = URI.create(endpointUri + canonicalUri + "?" + rawQuery);
        HttpRequest req = signedRequest("GET", uri, canonicalUri, canonicalQuery, new byte[0], null).build();
        HttpResponse<byte[]> res = send(req);
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw new IOException("R2 LIST failed (" + res.statusCode() + "): "
                    + new String(res.body(), StandardCharsets.UTF_8));
        }
        return new String(res.body(), StandardCharsets.UTF_8);
    }

    private HttpResponse<byte[]> send(HttpRequest req) throws IOException {
        try {
            return httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during R2 request", e);
        }
    }

    private HttpRequest.Builder signedRequest(String method,
                                              URI uri,
                                              String canonicalUri,
                                              String canonicalQuery,
                                              byte[] payload,
                                              String contentType) {
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        String amzDate = AMZ_DATE_FMT.format(now);
        String dateStamp = DATE_STAMP_FMT.format(now);
        String payloadHash = sha256Hex(payload);

        TreeMap<String, String> headers = new TreeMap<>();
        headers.put("host", host);
        headers.put("x-amz-content-sha256", payloadHash);
        headers.put("x-amz-date", amzDate);
        if (contentType != null) {
            headers.put("content-type", contentType);
        }

        StringBuilder canonicalHeaders = new StringBuilder();
        StringBuilder signedHeaders = new StringBuilder();
        for (var entry : headers.entrySet()) {
            canonicalHeaders.append(entry.getKey()).append(':').append(entry.getValue().trim()).append('\n');
            if (!signedHeaders.isEmpty()) signedHeaders.append(';');
            signedHeaders.append(entry.getKey());
        }

        String canonicalRequest = method + "\n"
                + canonicalUri + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + payloadHash;

        String credentialScope = dateStamp + "/" + REGION + "/" + SERVICE + "/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = deriveSigningKey(secretAccessKey, dateStamp, REGION, SERVICE);
        String signature = HexFormat.of().formatHex(hmacSha256(signingKey, stringToSign));

        String authHeader = "AWS4-HMAC-SHA256 "
                + "Credential=" + accessKeyId + "/" + credentialScope + ", "
                + "SignedHeaders=" + signedHeaders + ", "
                + "Signature=" + signature;

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", authHeader)
                .header("x-amz-date", amzDate)
                .header("x-amz-content-sha256", payloadHash);
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }

        if ("PUT".equals(method)) {
            builder.PUT(HttpRequest.BodyPublishers.ofByteArray(payload));
        } else {
            builder.GET();
        }
        return builder;
    }

    private static byte[] deriveSigningKey(String secret, String dateStamp, String region, String service) {
        byte[] kDate = hmacSha256(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 failed", e);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 failed", e);
        }
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
            gzos.write(raw);
        }
        return baos.toByteArray();
    }

    private static byte[] gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream gzis = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = gzis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String encodeKey(String key) {
        String[] parts = key.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(encodePathSegment(parts[i]));
        }
        return sb.toString();
    }

    private static String encodePathSegment(String seg) {
        return urlEncode(seg).replace("+", "%20");
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
