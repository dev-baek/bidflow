package com.bidflow.runtime;

import com.bidflow.event.SearchStateEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;

final class SearchSnapshotExport {
    private static final String TOPIC = SearchStateEvent.TOPIC;

    private SearchSnapshotExport() {}

    static Manifest export(Path output, Admin admin, ToLongFunction<Consumer<String>> readSnapshot) throws Exception {
        var boundary = capture(admin);
        Files.createDirectory(output, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var digest = MessageDigest.getInstance("SHA-256");
        long count;
        try (var writer = new BufferedWriter(new OutputStreamWriter(new DigestOutputStream(
                Files.newOutputStream(output.resolve("snapshot.ndjson"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                digest), StandardCharsets.UTF_8))) {
            count = readSnapshot.applyAsLong(row -> {
                try {
                    writer.write(row);
                    writer.write('\n');
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }
        if (!boundary.topic().equals(describe(admin))) throw new IllegalStateException("Kafka topic changed during snapshot");
        var manifest = new Manifest(1, TOPIC, boundary.topic().topicId().toString(), boundary.nextOffsets(),
                count, HexFormat.of().formatHex(digest.digest()));
        var staged = output.resolve("manifest.pending");
        Files.write(staged, new ObjectMapper().writeValueAsBytes(manifest), StandardOpenOption.CREATE_NEW);
        // A consumer must not observe the completion marker before both files are fully written.
        Files.move(staged, output.resolve("manifest.json"), StandardCopyOption.ATOMIC_MOVE);
        return manifest;
    }

    private static Boundary capture(Admin admin) throws Exception {
        var before = describe(admin);
        Map<TopicPartition, OffsetSpec> requested = new HashMap<>();
        before.partitions().forEach(partition -> requested.put(new TopicPartition(TOPIC, partition), OffsetSpec.latest()));
        var result = admin.listOffsets(requested).all().get(5, TimeUnit.SECONDS);
        if (!requested.keySet().equals(result.keySet()) || result.values().stream().anyMatch(offset -> offset.offset() < 0)) {
            throw new IllegalStateException("Kafka offsets incomplete");
        }
        if (!before.equals(describe(admin))) throw new IllegalStateException("Kafka topic changed during capture");
        Map<Integer, Long> offsets = new TreeMap<>();
        result.forEach((partition, offset) -> offsets.put(partition.partition(), offset.offset()));
        return new Boundary(before, offsets);
    }

    private static Topic describe(Admin admin) throws Exception {
        var description = admin.describeTopics(List.of(TOPIC)).allTopicNames().get(5, TimeUnit.SECONDS).get(TOPIC);
        if (description == null || description.topicId().equals(Uuid.ZERO_UUID) || description.partitions().isEmpty()) {
            throw new IllegalStateException("Kafka topic identity unavailable");
        }
        Set<Integer> partitions = new HashSet<>();
        description.partitions().forEach(partition -> partitions.add(partition.partition()));
        return new Topic(description.topicId(), partitions);
    }

    record Manifest(int schemaVersion, String topic, String topicId, Map<Integer, Long> nextOffsets, long rowCount, String sha256) {}
    private record Topic(Uuid topicId, Set<Integer> partitions) {}
    private record Boundary(Topic topic, Map<Integer, Long> nextOffsets) {}
}
