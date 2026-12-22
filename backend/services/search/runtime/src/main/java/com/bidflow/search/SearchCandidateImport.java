package com.bidflow.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.UUID;

/** Local-only import. Does not start Search or create a Kafka consumer group. */
public final class SearchCandidateImport {
    private SearchCandidateImport() {}

    public static void main(String[] args) {
        try {
            if (args.length != 3 || !args[0].matches("[0-9]{1,5}")) throw new IllegalArgumentException();
            int port = Integer.parseInt(args[0]);
            if (port < 1 || port > 65_535) throw new IllegalArgumentException();
            Path repo = Path.of("").toRealPath();
            while (!Files.exists(repo.resolve(".git"))) {
                repo = repo.getParent();
                if (repo == null) throw new IllegalArgumentException();
            }
            Path artifact = Path.of(args[1]);
            Path requested = Path.of(args[2]);
            if (!artifact.isAbsolute() || !requested.isAbsolute() || requested.getParent() == null) {
                throw new IllegalArgumentException();
            }
            Path output = requested.getParent().toRealPath().resolve(requested.getFileName()).normalize();
            if (output.startsWith(repo) || output.startsWith(artifact.toRealPath())) throw new IllegalArgumentException();
            UUID id = UUID.randomUUID();
            System.out.println("Candidate ID: " + id);
            run(new ObjectMapper(), URI.create("http://127.0.0.1:" + port), artifact, output, id);
            System.out.println("Candidate imported; Kafka replay has not started.");
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            System.err.println("Candidate import failed; do not use a candidate without candidate.json. "
                    + "Usage: opensearch-port absolute-snapshot-directory new-absolute-result-directory");
            System.exit(1);
        }
    }

    static void run(ObjectMapper mapper, URI endpoint, Path artifact, Path output, UUID id) throws Exception {
        var snapshot = new SearchSnapshotArtifact(mapper).read(artifact);
        Files.createDirectory(output, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var index = SearchIndex.candidate(mapper, endpoint, id);
        index.provisionNewCandidate();
        snapshot.rows().forEach(index::writeSnapshotRow);
        index.finishCandidateImport();
        var receipt = new Receipt(1, id.toString(), snapshot.topicId(), snapshot.nextOffsets(),
                snapshot.sha256(), snapshot.rows().size());
        var staged = output.resolve("candidate.pending");
        Files.write(staged, mapper.writeValueAsBytes(receipt), StandardOpenOption.CREATE_NEW);
        Files.move(staged, output.resolve("candidate.json"), StandardCopyOption.ATOMIC_MOVE);
    }

    record Receipt(int schemaVersion, String candidateId, String topicId, Map<Integer, Long> nextOffsets,
                   String snapshotSha256, long rowCount) {}
}
