package com.bidflow.search;

import com.bidflow.event.SearchStateEvent;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.ConsumerGroupState;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.GroupIdNotFoundException;

final class CandidateKafkaBoundary {
    private static final String TOPIC = SearchStateEvent.TOPIC;
    private final Admin admin;
    private final String topicId;
    private final Map<TopicPartition, Long> initial;

    CandidateKafkaBoundary(Admin admin, String topicId, Map<Integer, Long> offsets) {
        this.admin = admin;
        this.topicId = topicId;
        initial = offsets.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                entry -> new TopicPartition(TOPIC, entry.getKey()), Map.Entry::getValue));
    }

    Map<TopicPartition, Long> initial() { return initial; }

    void verifyTopic() throws Exception {
        var topic = admin.describeTopics(List.of(TOPIC)).allTopicNames().get(5, TimeUnit.SECONDS).get(TOPIC);
        if (topic == null || !topic.topicId().toString().equals(topicId)
                || !topic.partitions().stream().map(info -> new TopicPartition(TOPIC, info.partition()))
                .collect(Collectors.toSet()).equals(initial.keySet())) {
            throw new IllegalStateException("Candidate topic identity or partition set changed");
        }
    }

    Range currentRange() throws Exception {
        verifyTopic();
        var start = offsets(OffsetSpec.earliest());
        var end = offsets(OffsetSpec.latest());
        verifyTopic();
        return new Range(start, end);
    }

    private Map<TopicPartition, Long> offsets(OffsetSpec spec) throws Exception {
        Map<TopicPartition, OffsetSpec> request = new HashMap<>();
        initial.keySet().forEach(partition -> request.put(partition, spec));
        var result = admin.listOffsets(request).all().get(5, TimeUnit.SECONDS);
        if (!result.keySet().equals(initial.keySet()) || result.values().stream().anyMatch(value -> value.offset() < 0)) {
            throw new IllegalStateException("Candidate Kafka offsets incomplete");
        }
        return result.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> entry.getValue().offset()));
    }

    Map<TopicPartition, Long> inactiveGroupOffsets(String group) throws Exception {
        verifyInactive(group);
        var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
        return offsets.entrySet().stream().filter(entry -> entry.getValue() != null)
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> entry.getValue().offset()));
    }

    private void verifyInactive(String group) throws Exception {
        try {
            var state = admin.describeConsumerGroups(List.of(group)).all().get(5, TimeUnit.SECONDS).get(group);
            if (state == null || !state.members().isEmpty()
                    || (state.state() != ConsumerGroupState.EMPTY && state.state() != ConsumerGroupState.DEAD)) {
                throw new IllegalStateException("Candidate Kafka group is active or unknown");
            }
        } catch (ExecutionException failure) {
            if (!(failure.getCause() instanceof GroupIdNotFoundException)) throw failure;
        }
    }

    void initialize(String group) throws Exception {
        verifyTopic();
        admin.alterConsumerGroupOffsets(group, commits(initial)).all().get(5, TimeUnit.SECONDS);
        if (!inactiveGroupOffsets(group).equals(initial)) throw new IllegalStateException("Candidate group initialization incomplete");
    }

    static Map<TopicPartition, OffsetAndMetadata> commits(Map<TopicPartition, Long> positions) {
        return positions.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> new OffsetAndMetadata(entry.getValue())));
    }

    static void requirePositions(Map<TopicPartition, Long> positions, Map<TopicPartition, Long> initial, Range range) {
        Set<TopicPartition> expected = initial.keySet();
        if (!positions.keySet().equals(expected) || !range.start().keySet().equals(expected) || !range.end().keySet().equals(expected)) {
            throw new IllegalStateException("Candidate group offsets incomplete");
        }
        for (var partition : expected) {
            long current = positions.get(partition);
            if (current < initial.get(partition) || current < range.start().get(partition) || current > range.end().get(partition)) {
                throw new IllegalStateException("Candidate offset outside retained range");
            }
        }
    }

    record Range(Map<TopicPartition, Long> start, Map<TopicPartition, Long> end) {}
}
