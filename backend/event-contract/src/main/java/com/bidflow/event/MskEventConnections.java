package com.bidflow.event;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** The AWS split-event clients use one explicit Serverless bootstrap and the verification IAM contract. */
public final class MskEventConnections {
    private static final Pattern BROKER = Pattern.compile(
            "(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+kafka-serverless\\.ap-northeast-1\\.amazonaws\\.com:9098");
    private static final Map<String, String> IAM = Map.of(
            "security.protocol", "SASL_SSL",
            "sasl.mechanism", "AWS_MSK_IAM",
            "sasl.jaas.config", "software.amazon.msk.auth.iam.IAMLoginModule required;",
            "sasl.client.callback.handler.class", "software.amazon.msk.auth.iam.IAMClientCallbackHandler");

    private MskEventConnections() { }

    public static List<String> brokers(String input) {
        var servers = Arrays.stream(input.split(",", -1)).map(String::strip).toList();
        if (servers.stream().anyMatch(address -> !BROKER.matcher(address).matches())) {
            throw new IllegalStateException("Split events require Tokyo MSK Serverless IAM bootstrap servers");
        }
        return servers;
    }

    public static void requireIamClients(Map<String, Object> producer, Map<String, Object> consumer, Map<String, Object> admin) {
        requireIamClients(consumer, admin);
        requireIamClient(producer);
        if (!"all".equals(producer.get("acks")) || !enabled(producer, "enable.idempotence", true)) {
            throw new IllegalStateException("Split events require durable publication and explicit offset and topic management");
        }
    }

    public static void requireIamClients(Map<String, Object> consumer, Map<String, Object> admin) {
        requireIamClient(consumer);
        requireIamClient(admin);
        if (!enabled(consumer, "enable.auto.commit", false) || !enabled(consumer, "allow.auto.create.topics", false)) {
            throw new IllegalStateException("Split events require durable publication and explicit offset and topic management");
        }
    }

    private static void requireIamClient(Map<String, Object> client) {
        if (IAM.entrySet().stream().anyMatch(entry -> !entry.getValue().equals(client.get(entry.getKey())))
                || !"https".equals(client.getOrDefault("ssl.endpoint.identification.algorithm", "https"))
                || client.keySet().stream().filter(key -> key.startsWith("sasl.") || key.startsWith("ssl.")
                        || key.startsWith("security.")).anyMatch(key -> !IAM.containsKey(key)
                        && !key.equals("ssl.endpoint.identification.algorithm"))) {
            throw new IllegalStateException("Split events require the fixed Kafka IAM and TLS client configuration");
        }
    }

    private static boolean enabled(Map<String, Object> properties, String key, boolean expected) {
        return Boolean.toString(expected).equals(Objects.toString(properties.get(key), ""));
    }
}
