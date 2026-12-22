package com.bidflow.adapters.persistence;

import java.util.function.Consumer;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcSearchSnapshot {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;

    public JdbcSearchSnapshot(DataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setFetchSize(256);
        var manager = new DataSourceTransactionManager(dataSource);
        manager.setEnforceReadOnly(true);
        snapshot = new TransactionTemplate(manager);
        snapshot.setReadOnly(true);
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /** Call after capturing the Kafka boundary. Rows are provisional until this method returns. */
    public long read(Consumer<String> writeRow) {
        return snapshot.execute(transaction -> jdbc.query(
                JdbcSearchProjection.SELECT + "order by p.product_id",
                rows -> {
                    long count = 0;
                    while (rows.next()) {
                        writeRow.accept(rows.getString("payload"));
                        count++;
                    }
                    return count;
                }));
    }
}
