package com.bidflow.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultMatcher;

/** Compares selected MockMvc responses with the documented statuses and JSON shapes. */
final class OpenApiResponse {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode SPEC = readSpec();

    static ResultMatcher documentedPublic(String path) {
        return result -> {
            String method = result.getRequest().getMethod().toLowerCase(Locale.ROOT);
            JsonNode security = SPEC.path("paths").path(path).path(method).path("security");
            assertThat(security.isArray() && security.isEmpty()).as(method + " " + path + " is public").isTrue();
            documented(path).match(result);
        };
    }

    static ResultMatcher documented(String path) {
        return result -> {
            String method = result.getRequest().getMethod().toLowerCase(Locale.ROOT);
            var actual = result.getResponse();
            String label = method + " " + path + " → " + actual.getStatus();
            JsonNode operation = SPEC.path("paths").path(path).path(method);
            JsonNode response = resolve(operation.path("responses").path(Integer.toString(actual.getStatus())));
            assertThat(response.isObject()).as(label + " is documented").isTrue();

            if (actual.getStatus() == 401) {
                JsonNode security = operation.has("security") ? operation.path("security") : SPEC.path("security");
                assertThat(security.toString()).as(label + " requires Cognito")
                        .isEqualTo("[{\"cognitoAccessToken\":[]}]");
            }
            JsonNode content = response.path("content");
            if (content.isMissingNode()) {
                assertThat(actual.getContentAsByteArray()).as(label + " body").isEmpty();
                return;
            }
            assertThat(actual.getContentType()).as(label + " content type").isNotNull();
            assertThat(MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(actual.getContentType())))
                    .as(label + " is JSON").isTrue();
            check(content.path("application/json").path("schema"), JSON.readTree(actual.getContentAsByteArray()), label);
        };
    }

    private static void check(JsonNode schema, JsonNode value, String label) {
        schema = resolve(schema);
        assertThat(schema.isObject()).as(label + " schema exists").isTrue();
        assertThat(value).as(label + " JSON value").isNotNull();
        String type = value.isIntegralNumber() ? "integer" : value.getNodeType().name().toLowerCase(Locale.ROOT);
        JsonNode allowed = schema.path("type");
        assertThat(allowed.isArray() ? includes(allowed, type) : allowed.asText().equals(type))
                .as("%s must have type %s, found %s", label, allowed, type).isTrue();
        if (schema.has("enum")) {
            assertThat(includes(schema.path("enum"), value.asText())).as(label + " enum value " + value).isTrue();
        }
        if (value.isArray()) {
            for (int i = 0; i < value.size(); i++) {
                check(schema.path("items"), value.get(i), label + "[" + i + "]");
            }
        }
        if (value.isObject()) {
            for (JsonNode field : schema.path("required")) {
                assertThat(value.has(field.asText())).as(label + " includes " + field.asText()).isTrue();
            }
            for (var field : value.properties()) {
                JsonNode property = schema.path("properties").path(field.getKey());
                JsonNode additional = schema.path("additionalProperties");
                if (property.isObject()) {
                    check(property, field.getValue(), label + "." + field.getKey());
                } else if (additional.isObject()) {
                    check(additional, field.getValue(), label + "." + field.getKey());
                } else {
                    assertThat(additional.asBoolean(true)).as(label + " allows " + field.getKey()).isTrue();
                }
            }
        }
    }

    private static boolean includes(JsonNode values, String value) {
        for (JsonNode entry : values) {
            if (entry.asText().equals(value)) return true;
        }
        return false;
    }

    private static JsonNode resolve(JsonNode node) {
        return node.has("$ref") ? SPEC.at(node.path("$ref").asText().substring(1)) : node;
    }

    private static JsonNode readSpec() {
        for (Path directory = Path.of("").toAbsolutePath(); directory != null; directory = directory.getParent()) {
            Path file = directory.resolve("docs/api/bidflow.openapi.json");
            if (Files.isRegularFile(file)) {
                try {
                    return JSON.readTree(file.toFile());
                } catch (IOException exception) {
                    throw new IllegalStateException("Cannot read " + file, exception);
                }
            }
        }
        throw new IllegalStateException("Cannot locate docs/api/bidflow.openapi.json");
    }

    private OpenApiResponse() {}
}
