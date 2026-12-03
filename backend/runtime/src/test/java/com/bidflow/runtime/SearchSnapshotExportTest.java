package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.DescribeTopicsResult;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.Uuid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SearchSnapshotExportTest {
    private static final String TOPIC = "search-state-event";
    private static final Uuid ID = Uuid.randomUuid();
    @TempDir Path directory;

    @Test void capturesAllKafkaOffsetsBeforeReadingAndPublishesTheChecksumLast() throws Exception {
        var output = directory.resolve("run");
        var admin = broker(ID, Map.of(partition(0), offset(23), partition(1), offset(0)));
        SearchSnapshotExport.export(output, admin, write -> {
            verify(admin).listOffsets(anyMap());
            verify(admin, times(2)).describeTopics(List.of(TOPIC));
            assertThat(output.resolve("manifest.json")).doesNotExist();
            write.accept("{\"title\":\"카메라\"}");
            write.accept("{\"searchVersion\":0}");
            return 2;
        });

        var rows = output.resolve("snapshot.ndjson");
        var manifest = new ObjectMapper().readTree(output.resolve("manifest.json").toFile());
        assertThat(manifest.path("schemaVersion").intValue()).isEqualTo(1);
        assertThat(manifest.path("topic").textValue()).isEqualTo(TOPIC);
        assertThat(manifest.path("topicId").textValue()).isEqualTo(ID.toString());
        assertThat(manifest.path("nextOffsets").path("0").longValue()).isEqualTo(23);
        assertThat(manifest.path("nextOffsets").path("1").longValue()).isZero();
        assertThat(manifest.path("rowCount").longValue()).isEqualTo(2);
        assertThat(manifest.path("sha256").textValue()).isEqualTo(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(rows))));
        assertThat(Files.readAllLines(rows)).containsExactly("{\"title\":\"카메라\"}", "{\"searchVersion\":0}");
    }

    @Test void neverReadsPostgresOrCreatesOutputWhenKafkaBoundaryIsIncompleteOrTopicWasReplaced() {
        var output = directory.resolve("run");
        for (var admin : List.of(broker(ID, Map.of(partition(0), offset(1))),
                broker(Uuid.randomUuid(), Map.of(partition(0), offset(1), partition(1), offset(0))))) {
            assertThatThrownBy(() -> SearchSnapshotExport.export(output, admin, ignored -> {
                throw new AssertionError("snapshot must not start");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(output).doesNotExist();
        }
    }

    @Test void partialOutputHasNoManifestAndCannotBeOverwritten() throws Exception {
        var output = directory.resolve("run");
        var admin = broker(ID, Map.of(partition(0), offset(1), partition(1), offset(0)));
        assertThatThrownBy(() -> SearchSnapshotExport.export(output, admin, write -> {
            write.accept("{}");
            throw new IllegalStateException("reader failed");
        })).hasMessage("reader failed");
        assertThat(output.resolve("manifest.json")).doesNotExist();
        assertThatThrownBy(() -> SearchSnapshotExport.export(output, admin, ignored -> {
            throw new AssertionError("must not reopen output");
        })).isInstanceOf(IOException.class);
        assertThat(output.resolve("manifest.json")).doesNotExist();
    }

    @Test void topicReplacementDuringSnapshotPreventsCompletion() throws Exception {
        var output = directory.resolve("run");
        var admin = broker(ID, Map.of(partition(0), offset(1), partition(1), offset(0)));
        var descriptions = admin.describeTopics(List.of(TOPIC));
        when(descriptions.allTopicNames()).thenReturn(KafkaFuture.completedFuture(Map.of(TOPIC, topic(ID))),
                KafkaFuture.completedFuture(Map.of(TOPIC, topic(ID))),
                KafkaFuture.completedFuture(Map.of(TOPIC, topic(Uuid.randomUuid()))));
        assertThatThrownBy(() -> SearchSnapshotExport.export(output, admin, write -> {
            write.accept("{}");
            return 1;
        })).hasMessage("Kafka topic changed during snapshot");
        assertThat(output.resolve("snapshot.ndjson")).exists();
        assertThat(output.resolve("manifest.json")).doesNotExist();
    }

    @Test void rejectsRepositoryPathsAndSymlinkedParentsBeforeServiceAccess() throws Exception {
        Path repository = Files.createDirectory(directory.resolve("repo"));
        Path link = Files.createSymbolicLink(directory.resolve("alias"), repository);
        for (Path output : List.of(repository.resolve("output"), link.resolve("output"))) {
            assertThatThrownBy(() -> SearchSnapshotExportCli.Options.parse(
                    new String[]{"9092", "15432", output.toString()}, repository))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> SearchSnapshotExportCli.Options.parse(
                new String[]{"example.test:9092", "15432", directory.resolve("run").toString()}, repository))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Admin broker(Uuid after, Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> offsets) {
        var admin = mock(Admin.class);
        var descriptions = mock(DescribeTopicsResult.class);
        when(admin.describeTopics(List.of(TOPIC))).thenReturn(descriptions);
        when(descriptions.allTopicNames()).thenReturn(KafkaFuture.completedFuture(Map.of(TOPIC, topic(ID))),
                KafkaFuture.completedFuture(Map.of(TOPIC, topic(after))));
        var result = mock(ListOffsetsResult.class);
        when(admin.listOffsets(anyMap())).thenReturn(result);
        when(result.all()).thenReturn(KafkaFuture.completedFuture(offsets));
        return admin;
    }

    private static TopicDescription topic(Uuid id) {
        return new TopicDescription(TOPIC, false, List.of(new TopicPartitionInfo(0, null, List.of(), List.of()),
                new TopicPartitionInfo(1, null, List.of(), List.of())), Set.of(), id);
    }

    private static TopicPartition partition(int number) { return new TopicPartition(TOPIC, number); }
    private static ListOffsetsResult.ListOffsetsResultInfo offset(long offset) {
        return new ListOffsetsResult.ListOffsetsResultInfo(offset, -1, Optional.empty());
    }
}
