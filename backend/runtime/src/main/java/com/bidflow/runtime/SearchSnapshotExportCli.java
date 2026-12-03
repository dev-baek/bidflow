package com.bidflow.runtime;

import com.bidflow.adapters.persistence.JdbcSearchSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.apache.kafka.clients.admin.Admin;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Standalone command for the local Docker fixtures, without starting Spring Boot. */
public final class SearchSnapshotExportCli {
    private SearchSnapshotExportCli() {}

    public static void main(String[] args) {
        try {
            Path repo = Path.of("").toRealPath();
            while (!Files.exists(repo.resolve(".git"))) {
                repo = repo.getParent();
                if (repo == null) throw new IllegalArgumentException("run from BidFlow repository");
            }
            var options = Options.parse(args, repo);
            var source = new DriverManagerDataSource(
                    "jdbc:postgresql://127.0.0.1:" + options.postgresPort() + "/bidflow?connectTimeout=3&socketTimeout=30",
                    "bidflow", "bidflow-local-only");
            var admin = Admin.create(Map.of("bootstrap.servers", "127.0.0.1:" + options.kafkaPort(),
                    "default.api.timeout.ms", 4_000, "request.timeout.ms", 3_000));
            try {
                var manifest = SearchSnapshotExport.export(options.output(), admin, new JdbcSearchSnapshot(source)::read);
                System.out.println("Snapshot complete; rows=" + manifest.rowCount() + "; partitions=" + manifest.nextOffsets().size());
            } finally {
                admin.close(Duration.ofSeconds(1));
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            System.err.println("Snapshot export failed; only manifest.json marks a complete run. "
                    + "Use a new output directory. Usage: kafka-port postgres-port new-absolute-directory");
            System.exit(1);
        }
    }

    record Options(int kafkaPort, int postgresPort, Path output) {
        static Options parse(String[] args, Path repository) throws IOException {
            if (args.length != 3) throw new IllegalArgumentException("expected three arguments");
            int kafkaPort = port(args[0]);
            int postgresPort = port(args[1]);
            Path requested = Path.of(args[2]);
            if (!requested.isAbsolute() || requested.getParent() == null) throw new IllegalArgumentException("absolute output required");
            Path output = requested.getParent().toRealPath().resolve(requested.getFileName()).normalize();
            if (output.startsWith(repository.toRealPath()) || Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("expected new output outside repository");
            }
            return new Options(kafkaPort, postgresPort, output);
        }

        private static int port(String value) {
            if (!value.matches("[0-9]{1,5}")) throw new IllegalArgumentException("numeric port required");
            int port = Integer.parseInt(value);
            if (port < 1 || port > 65_535) throw new IllegalArgumentException("invalid port");
            return port;
        }
    }
}
