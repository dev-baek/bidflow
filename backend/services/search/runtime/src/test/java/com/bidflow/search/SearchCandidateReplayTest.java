package com.bidflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.net.URI;
import java.nio.file.Path;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.DescribeConsumerGroupsResult;
import org.apache.kafka.common.ConsumerGroupState;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SearchCandidateReplayTest {
    private static final TopicPartition FIRST = new TopicPartition("search-state-event", 0);
    private static final TopicPartition SECOND = new TopicPartition("search-state-event", 1);

    @Test void initialAndCommittedPositionsMustCoverEveryPartitionAndBeWithinTheRetainedRange() {
        var boundary = new CandidateKafkaBoundary.Range(Map.of(FIRST, 2L, SECOND, 4L), Map.of(FIRST, 5L, SECOND, 8L));
        var initial = Map.of(FIRST, 2L, SECOND, 5L);
        CandidateKafkaBoundary.requirePositions(initial, initial, boundary);
        CandidateKafkaBoundary.requirePositions(Map.of(FIRST, 5L, SECOND, 8L), initial, boundary);
        for (var invalid : List.of(Map.of(FIRST, 3L), Map.of(FIRST, 1L, SECOND, 5L),
                Map.of(FIRST, 3L, SECOND, 4L), Map.of(FIRST, 6L, SECOND, 5L))) {
            assertThatThrownBy(() -> CandidateKafkaBoundary.requirePositions(invalid, initial, boundary))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(boundary.end()).containsEntry(FIRST, 5L);
    }

    @Test void rejectsAnActiveGroupBeforeReadingOrChangingItsOffsets() {
        var admin = mock(Admin.class);
        var result = mock(DescribeConsumerGroupsResult.class);
        var description = mock(ConsumerGroupDescription.class);
        String group = "candidate";
        when(admin.describeConsumerGroups(List.of(group))).thenReturn(result);
        when(result.all()).thenReturn(KafkaFuture.completedFuture(Map.of(group, description)));
        when(description.state()).thenReturn(ConsumerGroupState.STABLE);
        var boundary = new CandidateKafkaBoundary(admin, "topic-id", Map.of(0, 1L));

        assertThatThrownBy(() -> boundary.inactiveGroupOffsets(group)).hasMessage("Candidate Kafka group is active or unknown");
        verify(admin, never()).listConsumerGroupOffsets(group);
    }

    @Test void missingReceiptDoesNotCreateLockOrContactLocalServices(@TempDir Path candidate) {
        assertThatThrownBy(() -> SearchCandidateReplay.run(false, "127.0.0.1:1", URI.create("http://127.0.0.1:1"),
                candidate, candidate)).hasMessage("Invalid search snapshot: expected regular file");
        assertThat(candidate.resolve("replay.lock")).doesNotExist();
    }
}
