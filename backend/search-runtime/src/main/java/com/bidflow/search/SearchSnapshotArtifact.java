package com.bidflow.search;

import com.bidflow.event.SearchStateEvent;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.apache.kafka.common.Uuid;

/** Validates the entire local artifact before exposing any row to an index writer. */
final class SearchSnapshotArtifact {
    private static final int MANIFEST_LIMIT = 64 * 1024;
    // shortcut: bounded in-memory validation for local runs; stage an immutable file for larger exports.
    private static final int ROWS_LIMIT = 32 * 1024 * 1024;
    private static final int MAX_ROWS = 100_000;
    private static final Set<String> MANIFEST_FIELDS = Set.of("schemaVersion", "topic", "topicId", "nextOffsets", "rowCount", "sha256");
    private final ObjectReader reader;
    private final ObjectMapper mapper;

    SearchSnapshotArtifact(ObjectMapper mapper) {
        this.mapper = mapper;
        reader = mapper.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    Snapshot read(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw invalid("directory");
        var manifest = json(utf8(readFile(directory.resolve("manifest.json"), MANIFEST_LIMIT)));
        Set<String> fields = new HashSet<>();
        manifest.fieldNames().forEachRemaining(fields::add);
        if (!fields.equals(MANIFEST_FIELDS) || integer(manifest.path("schemaVersion")) != 1
                || !SearchStateEvent.TOPIC.equals(manifest.path("topic").textValue())) throw invalid("manifest");
        String topicId = topicId(manifest.path("topicId").textValue());
        var offsets = offsets(manifest.path("nextOffsets"));
        long count = integer(manifest.path("rowCount"));
        String checksum = manifest.path("sha256").textValue();
        if (count < 0 || count > MAX_ROWS || checksum == null || !checksum.matches("[0-9a-f]{64}")) {
            throw invalid("row count or checksum");
        }
        byte[] bytes = readFile(directory.resolve("snapshot.ndjson"), ROWS_LIMIT);
        if (!checksum.equals(sha256(bytes))) throw invalid("checksum mismatch");
        String content = utf8(bytes);
        if ((!content.isEmpty() && !content.endsWith("\n")) || content.indexOf('\r') >= 0) throw invalid("NDJSON framing");

        List<Row> rows = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        var lines = content.lines().iterator();
        while (lines.hasNext()) {
            if (rows.size() >= count) throw invalid("row count mismatch");
            var row = json(lines.next());
            if (!row.isObject()) throw invalid("row");
            Map<String, Object> payload = mapper.convertValue(row, new TypeReference<>() {});
            if (!SearchStateEvent.validSnapshot(payload)) throw invalid("public row contract");
            String id = (String) payload.get("productId");
            if (!ids.add(id)) throw invalid("duplicate product ID");
            long version = ((Number) payload.get("searchVersion")).longValue();
            rows.add(new Row(id, version + 1, Map.copyOf(payload)));
        }
        if (rows.size() != count) throw invalid("row count mismatch");
        return new Snapshot(topicId, Map.copyOf(offsets), checksum, List.copyOf(rows));
    }

    private JsonNode json(String value) throws IOException {
        try {
            JsonNode node = reader.readValue(value);
            if (node != null) return node;
        } catch (IOException ignored) {
            // Do not expose malformed row contents in diagnostics.
        }
        throw invalid("JSON");
    }

    private static byte[] readFile(Path path, int limit) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw invalid("expected regular file");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length <= limit) return bytes;
        }
        throw invalid("file size limit");
    }

    private static String utf8(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String topicId(String value) throws IOException {
        if (value != null && value.length() == 22) {
            try {
                Uuid id = Uuid.fromString(value);
                if (!Uuid.ZERO_UUID.equals(id) && id.toString().equals(value)) return value;
            } catch (IllegalArgumentException ignored) {
                // Invalid Kafka ID encoding.
            }
        }
        throw invalid("Kafka topic ID");
    }

    private static Map<Integer, Long> offsets(JsonNode value) throws IOException {
        if (!value.isObject() || value.isEmpty()) throw invalid("Kafka offsets");
        Map<Integer, Long> offsets = new TreeMap<>();
        for (int number = 0; number < value.size(); number++) {
            long offset = integer(value.path(Integer.toString(number)));
            if (offset < 0) throw invalid("Kafka offsets");
            offsets.put(number, offset);
        }
        return offsets;
    }

    private static long integer(JsonNode value) throws IOException {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalid("expected integer");
        return value.longValue();
    }

    private static IOException invalid(String reason) { return new IOException("Invalid search snapshot: " + reason); }

    record Snapshot(String topicId, Map<Integer, Long> nextOffsets, String sha256, List<Row> rows) {}
    record Row(String id, long externalVersion, Map<String, Object> document) {}
}
