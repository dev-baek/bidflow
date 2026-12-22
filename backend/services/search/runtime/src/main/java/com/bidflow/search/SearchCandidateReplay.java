package com.bidflow.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;

/** Standalone bounded local replay. No request routing or live service configuration changes. */
public final class SearchCandidateReplay {
    static final String READY = "replay-ready";
    private static final Duration KAFKA_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration STALL_LIMIT = Duration.ofSeconds(30);

    private SearchCandidateReplay() {}

    public static void main(String[] args) {
        try {
            if (args.length != 5 || !(args[0].equals("init") || args[0].equals("resume"))) throw new IllegalArgumentException();
            int kafkaPort = port(args[1]);
            int searchPort = port(args[2]);
            Path snapshot = Path.of(args[3]);
            Path candidate = Path.of(args[4]);
            if (!snapshot.isAbsolute() || !candidate.isAbsolute()) throw new IllegalArgumentException();
            run(args[0].equals("init"), "127.0.0.1:" + kafkaPort, URI.create("http://127.0.0.1:" + searchPort), snapshot, candidate);
            System.out.println("Candidate caught up to the captured replay boundary; routing unchanged.");
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            System.err.println("Candidate replay failed (" + failure.getClass().getSimpleName()
                    + "); do not switch traffic. Usage: init|resume kafka-port opensearch-port snapshot-directory candidate-directory");
            System.exit(1);
        }
    }

    static void run(boolean initialize, String bootstrap, URI endpoint, Path artifact, Path candidate) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Candidate directory unavailable");
        var receipt = verifyReceipt(mapper, artifact, candidate);
        UUID id = UUID.fromString(receipt.candidateId());
        try (var channel = FileChannel.open(candidate.resolve("replay.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IllegalStateException("Candidate replay is already running");
            if (initialize && Files.exists(candidate.resolve("replay-initialized"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Candidate Kafka group is not fresh");
            }
            Path ready = candidate.resolve(READY);
            Files.deleteIfExists(ready);
            var index = SearchIndex.candidate(mapper, endpoint, id);
            if (!index.aliasesReady()) throw new IllegalStateException("Candidate aliases unavailable");
            Map<String, Object> adminConfig = Map.of("bootstrap.servers", bootstrap,
                    "default.api.timeout.ms", 4_000, "request.timeout.ms", 3_000);
            var admin = Admin.create(adminConfig);
            try {
                replay(initialize, bootstrap, candidate, id, receipt, admin, new SearchStateConsumer(mapper, Clock.systemUTC(), index));
                index.finishCandidateImport();
                Files.createFile(ready);
            } finally {
                admin.close(Duration.ofSeconds(1));
            }
        }
    }

    private static SearchCandidateImport.Receipt verifyReceipt(ObjectMapper mapper, Path artifact, Path candidate) throws Exception {
        var reader = new SearchSnapshotArtifact(mapper);
        var actual = reader.json(SearchSnapshotArtifact.utf8(
                SearchSnapshotArtifact.readFile(candidate.resolve("candidate.json"), 64 * 1024)));
        var id = UUID.fromString(actual.path("candidateId").asText());
        var snapshot = reader.read(artifact);
        var expected = new SearchCandidateImport.Receipt(1, id.toString(), snapshot.topicId(), snapshot.nextOffsets(),
                snapshot.sha256(), snapshot.rows().size());
        if (!actual.equals(mapper.readTree(mapper.writeValueAsBytes(expected)))) {
            throw new IllegalArgumentException("Candidate receipt does not match snapshot");
        }
        return expected;
    }

    private static void replay(boolean initialize, String bootstrap, Path candidate, UUID id,
                               SearchCandidateImport.Receipt receipt, Admin admin, SearchStateConsumer writer) throws Exception {
        String group = "bidflow-search-candidate-" + id;
        var boundary = new CandidateKafkaBoundary(admin, receipt.topicId(), receipt.nextOffsets());
        var range = boundary.currentRange();
        var commits = boundary.inactiveGroupOffsets(group);
        Path attempted = candidate.resolve("replay-init-attempted");
        Path ready = candidate.resolve("replay-initialized");
        if (initialize) {
            if (!commits.isEmpty() || Files.exists(ready, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Candidate Kafka group is not fresh");
            }
            CandidateKafkaBoundary.requirePositions(boundary.initial(), boundary.initial(), range);
            Files.createFile(attempted);
            boundary.initialize(group);
            Files.createFile(ready);
            commits = boundary.initial();
        } else if (!Files.isRegularFile(ready, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Candidate initialization was not completed");
        }
        CandidateKafkaBoundary.requirePositions(commits, boundary.initial(), range);
        var consumer = new KafkaConsumer<String, String>(Map.of(
                "bootstrap.servers", bootstrap, "group.id", group, "enable.auto.commit", false,
                "auto.offset.reset", "none", "allow.auto.create.topics", false, "max.poll.records", 25,
                "key.deserializer", StringDeserializer.class, "value.deserializer", StringDeserializer.class));
        try {
            drain(consumer, writer, boundary, commits, range.end());
        } finally {
            consumer.close(Duration.ofSeconds(2));
        }
    }

    private static void drain(Consumer<String, String> consumer, SearchStateConsumer writer, CandidateKafkaBoundary boundary,
                              Map<TopicPartition, Long> start, Map<TopicPartition, Long> target) throws Exception {
        var positions = new HashMap<>(start);
        consumer.assign(start.keySet());
        start.forEach(consumer::seek);
        long lastProgress = System.nanoTime();
        while (!positions.equals(target)) {
            List<TopicPartition> remaining = positions.keySet().stream()
                    .filter(partition -> positions.get(partition) < target.get(partition)).toList();
            consumer.pause(positions.keySet().stream().filter(partition -> !remaining.contains(partition)).toList());
            var records = consumer.poll(Duration.ofMillis(500));
            if (!records.isEmpty()) boundary.verifyTopic();
            for (var record : records) {
                var partition = new TopicPartition(record.topic(), record.partition());
                if (record.offset() < target.get(partition)) writer.consume(record);
            }
            Map<TopicPartition, Long> advances = new HashMap<>();
            for (var partition : remaining) {
                long next = Math.min(consumer.position(partition, KAFKA_TIMEOUT), target.get(partition));
                if (next > positions.get(partition)) advances.put(partition, next);
            }
            if (!advances.isEmpty()) {
                boundary.verifyTopic();
                consumer.commitSync(CandidateKafkaBoundary.commits(advances), KAFKA_TIMEOUT);
                positions.putAll(advances);
                lastProgress = System.nanoTime();
            } else if (System.nanoTime() - lastProgress >= STALL_LIMIT.toNanos()) {
                throw new IllegalStateException("Candidate replay made no progress");
            }
        }
        CandidateKafkaBoundary.requirePositions(positions, boundary.initial(), boundary.currentRange());
    }

    private static int port(String value) {
        if (!value.matches("[0-9]{1,5}")) throw new IllegalArgumentException();
        int port = Integer.parseInt(value);
        if (port < 1 || port > 65_535) throw new IllegalArgumentException();
        return port;
    }
}
