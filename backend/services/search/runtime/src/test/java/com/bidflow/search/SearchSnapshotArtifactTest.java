package com.bidflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.apache.kafka.common.Uuid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SearchSnapshotArtifactTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PRODUCT = "00000000-0000-0000-0000-000000000001";
    private static final String HIDDEN = "{\"productId\":\"" + PRODUCT + "\",\"searchVersion\":0,\"searchable\":false}";
    private static final String VISIBLE = """
            {"productId":"00000000-0000-0000-0000-000000000002","searchVersion":4,"searchable":true,
            "auctionId":"00000000-0000-0000-0000-000000000003","title":"카메라","categoryId":"DIGITAL",
            "hasThumbnail":true,"currentPrice":10,"status":"ACTIVE",
            "startsAt":"2030-01-01T12:00:00Z","endsAt":"2030-01-01T12:30:00Z"}
            """.replace("\n", "");
    private static final String TOPIC_ID = Uuid.randomUuid().toString();
    @TempDir Path directory;

    @Test void readsOnlyVerifiedRowsAndPreservesExternalVersionsAndOffsets() throws Exception {
        fixture(HIDDEN + "\n" + VISIBLE + "\n", 2, manifest -> {});
        var artifact = new SearchSnapshotArtifact(JSON).read(directory);
        assertThat(artifact.topicId()).isEqualTo(TOPIC_ID);
        assertThat(artifact.nextOffsets()).containsExactlyEntriesOf(Map.of(0, 7L));
        assertThat(artifact.rows()).extracting(SearchSnapshotArtifact.Row::externalVersion).containsExactly(1L, 5L);
        assertThat(artifact.rows().getFirst().document()).containsOnlyKeys("productId", "searchVersion", "searchable");
        assertThat(artifact.rows().getLast().document()).containsEntry("title", "카메라");
    }

    @Test void allowsAnEmptyCompletedSnapshot() throws Exception {
        fixture("", 0, manifest -> {});
        assertThat(new SearchSnapshotArtifact(JSON).read(directory).rows()).isEmpty();
    }

    @Test void rejectsPartialTamperedOrMiscountedFiles() throws Exception {
        Files.writeString(directory.resolve("snapshot.ndjson"), HIDDEN + "\n");
        reject();
        fixture(HIDDEN + "\n", 2, manifest -> {});
        reject();
        fixture("", 100_001, manifest -> {});
        reject();
        fixture(HIDDEN, 1, manifest -> {});
        reject();
        fixture(HIDDEN + "\n", 1, manifest -> manifest.put("sha256", "0".repeat(64)));
        reject();
    }

    @Test void rejectsUnauthorizedFieldsDuplicateIdsAndInvalidVersions() throws Exception {
        for (String row : new String[]{
                HIDDEN.replace("\"searchable\"", "\"sellerId\":\"private\",\"searchable\""),
                HIDDEN.replace("\"searchable\"", "\"searchable\":true,\"searchable\""),
                HIDDEN.replace(":0,", ":-1,"),
                HIDDEN.replace(":0,", ":9223372036854775807,"),
                HIDDEN.replace(":0,", ":0.0,"),
                HIDDEN + " {}",
                VISIBLE.replace("ACTIVE", "ENDED")}) {
            fixture(row + "\n", 1, manifest -> {});
            reject();
        }
        fixture(HIDDEN + "\n" + HIDDEN + "\n", 2, manifest -> {});
        reject();
    }

    @Test void rejectsInvalidBoundaryAndUnknownManifestFields() throws Exception {
        for (Consumer<ObjectNode> edit : List.<Consumer<ObjectNode>>of(
                m -> m.put("schemaVersion", 2), m -> m.put("topic", "bid-event"),
                m -> m.put("topicId", Uuid.ZERO_UUID.toString()), m -> m.put("unexpected", true),
                m -> m.putObject("nextOffsets"), m -> m.putObject("nextOffsets").put("00", 1),
                m -> m.putObject("nextOffsets").put("1", 1), m -> m.putObject("nextOffsets").put("0", -1))) {
            fixture("", 0, edit);
            reject();
        }
    }

    @Test void rejectsSymlinkInsteadOfReadingRowsFromAnotherLocation() throws Exception {
        fixture(HIDDEN + "\n", 1, manifest -> {});
        var rows = directory.resolve("snapshot.ndjson");
        var other = Files.move(rows, directory.resolve("other.ndjson"));
        Files.createSymbolicLink(rows, other);
        reject();
    }

    private void reject() {
        assertThatThrownBy(() -> new SearchSnapshotArtifact(JSON).read(directory)).isInstanceOf(IOException.class);
    }

    private void fixture(String ndjson, long count, Consumer<ObjectNode> edit) throws Exception {
        byte[] rows = ndjson.getBytes(StandardCharsets.UTF_8);
        Files.write(directory.resolve("snapshot.ndjson"), rows);
        var manifest = JSON.createObjectNode().put("schemaVersion", 1).put("topic", "search-state-event")
                .put("topicId", TOPIC_ID).put("rowCount", count)
                .put("sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rows)));
        manifest.putObject("nextOffsets").put("0", 7);
        edit.accept(manifest);
        Files.write(directory.resolve("manifest.json"), JSON.writeValueAsBytes(manifest));
    }
}
