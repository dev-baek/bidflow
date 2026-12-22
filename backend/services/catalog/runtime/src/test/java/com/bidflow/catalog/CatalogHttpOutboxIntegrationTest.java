package com.bidflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.bidflow.event.AuctionCreationEvent;
import com.bidflow.event.EventEnvelope;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Arrays;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
class CatalogHttpOutboxIntegrationTest {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:17.5-alpine")
            .withDatabaseName("bidflow_catalog");
    @Container static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"))
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
    @Container static final GenericContainer<?> STORAGE = new GenericContainer<>("chrislusf/seaweedfs:4.38")
            .withEnv("AWS_ACCESS_KEY_ID", "bidflow-local-access").withEnv("AWS_SECRET_ACCESS_KEY", "bidflow-local-secret")
            .withEnv("S3_BUCKET", "bidflow-catalog-images").withExposedPorts(8333, 9333)
            .waitingFor(Wait.forHttp("/cluster/status").forPort(9333).forStatusCode(200));
    private static final String STATUS = "/api/v1/me/listing-registration";
    private static final String LISTINGS = "/api/v1/listings";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();

    @Test void cutoverRejectsWritesWithoutProofAndLiveRetirement() throws Exception {
        String proof = "ab".repeat(32);
        var gate = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var phaseStatus = new AtomicInteger(503);
        var calls = new AtomicInteger();
        gate.createContext("/internal/v1/listing-cutover/retirement", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                boolean admitted = "GET".equals(exchange.getRequestMethod())
                        && proof.equals(exchange.getRequestHeaders().getFirst("X-BidFlow-Cutover-Proof"));
                exchange.sendResponseHeaders(admitted ? phaseStatus.get() : 401, -1);
            }
        });
        gate.start();
        try (var app = start("127.0.0.1:" + KAFKA.getMappedPort(9092),
                "local-catalog,catalog-creation,catalog-cutover",
                "--bidflow.catalog.cutover-secret=" + proof, "--bidflow.catalog.auction-port=" + gate.getAddress().getPort())) {
            String upload = "/api/v1/uploads/presign";
            String body = "{\"contentType\":\"image/png\",\"contentLength\":4}";
            request(app, "POST", upload, "alice", null, body, 503);
            request(app, "GET", STATUS, "alice", "missing", null, 503, "cd".repeat(32));
            assertThat(calls.get()).isZero();
            assertThat(request(app, "POST", upload, "alice", null, body, 503, proof).path("code").asText())
                    .isEqualTo("LISTING_REGISTRATION_UNAVAILABLE");
            request(app, "POST", LISTINGS, "alice", "no-write", "{}", 503, proof);
            request(app, "GET", STATUS, "alice", "missing", null, 404, proof);
            assertThat(calls.get()).isEqualTo(2);
            phaseStatus.set(302);
            request(app, "POST", upload, "alice", null, body, 503, proof);
            phaseStatus.set(204);
            request(app, "POST", upload, "alice", null, body, 201, proof);
            gate.stop(0);
            request(app, "POST", upload, "alice", null, body, 503, proof);
        } finally {
            gate.stop(0);
        }
    }

    @Test void replaysImportedRegistrationWithOriginalHttpContractWithoutWritingAnything() throws Exception {
        try (var app = start("127.0.0.1:" + KAFKA.getMappedPort(9092))) {
            var jdbc = app.getBean(JdbcTemplate.class);
            UUID product = UUID.randomUUID(), auction = UUID.randomUUID();
            String key = "imported-legacy-key";
            String hash = "12f7f9edfb637ee87aba1848869df25b5b2beff48663d267c447a08167ae6814";
            String body = """
                    {"title":" Camera ","description":" Legacy fixture body ","categoryId":" DIGITAL ","conditionGrade":"GOOD",
                     "startingPrice":10,"startsAt":"2025-01-01T00:00:00Z","endsAt":"2025-01-01T01:00:00Z",
                     "images":[{"uploadId":"10000000-0000-0000-0000-000000000001"}]}
                    """;
            jdbc.update("""
                    insert into catalog_product values (?,'alice','Camera','Legacy fixture body','DIGITAL','GOOD','PUBLISHED',now())
                    """, product);
            jdbc.update("""
                    insert into catalog_registration
                    (seller_id,idempotency_key,payload_hash,registration_id,product_id,auction_id,state,accepted_at,hash_version)
                    values ('alice',?,?,?,?,?,'CREATED',now(),1)
                    """, key, hash, auction, product, auction);
            try {
                int outbox = jdbc.queryForObject("select count(*) from catalog_creation_outbox", Integer.class);
                var legacy = JSON.readTree("""
                        {"productId":"%s","auctionId":"%s","status":"SCHEDULED"}
                        """.formatted(product, auction));
                for (int attempt = 0; attempt < 2; attempt++) {
                    assertThat(request(app, "POST", LISTINGS, "alice", key, body, 201)).isEqualTo(legacy);
                }
                assertThat(request(app, "POST", LISTINGS, "alice", key,
                        body.replace(" DIGITAL ", "DIGITAL"), 409).path("code").asText())
                        .isEqualTo("IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
                assertThat(request(app, "GET", STATUS, "alice", key, null, 200)).isEqualTo(JSON.readTree("""
                        {"registrationId":"%s","productId":"%s","state":"CREATED","auctionId":"%s"}
                        """.formatted(auction, product, auction)));
                request(app, "GET", STATUS, "bob", key, null, 404);
                assertThat(jdbc.queryForObject("select payload_hash from catalog_registration where registration_id=?",
                        String.class, auction)).isEqualTo(hash);
                assertThat(jdbc.queryForObject("select count(*) from catalog_creation_outbox", Integer.class)).isEqualTo(outbox);
            } finally {
                jdbc.update("delete from catalog_registration where registration_id=?", auction);
                jdbc.update("delete from catalog_product where product_id=?", product);
            }
        }
    }

    @Test void measuresListingThumbnailPayloadAndPreservesTheOriginal() throws Exception {
        byte[] original = largePhoto();
        try (var app = start("127.0.0.1:" + KAFKA.getMappedPort(9092))) {
            var jdbc = app.getBean(JdbcTemplate.class);
            var upload = uploadImage(app, original);
            var now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            long registrationStarted = System.nanoTime();
            var receipt = request(app, "POST", LISTINGS, "alice", "thumbnail-measurement", """
                    {"title":"Thumbnail fixture","description":"Same image in each comparison run","categoryId":"DIGITAL",
                     "conditionGrade":"GOOD","startingPrice":10,"startsAt":"%s","endsAt":"%s","images":[{"uploadId":"%s"}]}
                    """.formatted(now.plusSeconds(720), now.plusSeconds(1800), upload.path("uploadId").asText()), 202);
            long registrationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - registrationStarted);
            var registrationId = UUID.fromString(receipt.path("registrationId").asText());
            var productId = UUID.fromString(receipt.path("productId").asText());
            try {
                var auctionId = jdbc.queryForObject("select auction_id from catalog_registration where registration_id=?", UUID.class, registrationId);
                app.getBean(JdbcCatalogReceiptStore.class).applyResult(new AuctionCreationEvent.Result(registrationId, productId, auctionId, null));
                String path = "/internal/v1/auctions/" + auctionId + "/images";
                var imageId = request(app, "GET", path, null, null, null, 200).path("imageIds").get(0).asText();
                assertThat(fetchPhoto(request(app, "GET", path + "/" + imageId, null, null, null, 200))).isEqualTo(original);
                // One warm-up request, then 20 identical Catalog + object GETs over loopback.
                fetchPhoto(request(app, "GET", path + "/thumbnail", null, null, null, 200));
                long[] samples = new long[20];
                long bytes = 0;
                byte[] thumbnail = new byte[0];
                for (int i = 0; i < samples.length; i++) {
                    long start = System.nanoTime();
                    thumbnail = fetchPhoto(request(app, "GET", path + "/thumbnail", null, null, null, 200));
                    samples[i] = System.nanoTime() - start;
                    bytes += thumbnail.length;
                }
                Arrays.sort(samples);
                int width = ImageIO.read(new ByteArrayInputStream(thumbnail)).getWidth();
                System.out.printf("THUMBNAIL local samples=%d bytes=%d width=%d getP50ms=%.2f registrationMs=%d%n",
                        samples.length, bytes, width, samples[9] / 1_000_000.0, registrationMs);
                assertThat(width).isEqualTo(480);
                assertThat(bytes).isLessThan(original.length * (long) samples.length / 4);
                jdbc.update("update catalog_product_image set thumbnail_object_key=? where product_id=?",
                        "products/alice/" + UUID.randomUUID(), productId);
                assertThat(fetchPhoto(request(app, "GET", path + "/thumbnail", null, null, null, 200))).isEqualTo(original);
            } finally {
                jdbc.update("delete from catalog_creation_outbox where registration_id=?", registrationId);
                jdbc.update("delete from catalog_product_image where product_id=?", productId);
                jdbc.update("delete from catalog_registration where registration_id=?", registrationId);
                jdbc.update("delete from catalog_product where product_id=?", productId);
            }
        }
    }

    private byte[] fetchPhoto(JsonNode signature) throws Exception {
        var result = client.send(HttpRequest.newBuilder(URI.create(signature.path("signedUrl").asText()))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(result.statusCode()).isEqualTo(200);
        return result.body();
    }

    private static byte[] largePhoto() throws Exception {
        var picture = new BufferedImage(1200, 800, BufferedImage.TYPE_INT_RGB);
        var random = new Random(390);
        for (int y = 0; y < picture.getHeight(); y++)
            for (int x = 0; x < picture.getWidth(); x++) picture.setRGB(x, y, random.nextInt(0x1000000));
        var bytes = new ByteArrayOutputStream();
        assertThat(ImageIO.write(picture, "png", bytes)).isTrue();
        return bytes.toByteArray();
    }

    @Test void internalImagesRequireCreatedPublishedBindingAndKeepImageOrder() throws Exception {
        try (var app = start("127.0.0.1:" + KAFKA.getMappedPort(9092))) {
            var jdbc = app.getBean(JdbcTemplate.class);
            UUID auction = UUID.randomUUID(), product = UUID.randomUUID(), other = UUID.randomUUID();
            UUID first = UUID.randomUUID(), second = UUID.randomUUID(), foreign = UUID.randomUUID();
            Timestamp now = Timestamp.from(Instant.now());
            for (UUID id : List.of(product, other)) {
                jdbc.update("insert into catalog_product values (?,?,?,?,'DIGITAL','GOOD','UNPUBLISHED',?)",
                        id, "seller", "Camera", "Test", now);
            }
            jdbc.update("""
                    insert into catalog_registration
                    (seller_id,idempotency_key,payload_hash,registration_id,product_id,auction_id,state,accepted_at)
                    values ('seller','image-test',?, ?, ?, ?, 'PENDING', ?)
                    """, "a".repeat(64), UUID.randomUUID(), product, auction, now);
            var firstUpload = uploadImage(app);
            var secondUpload = uploadImage(app);
            jdbc.update("insert into catalog_product_image values (?,?,?,?)", first, product, firstUpload.path("objectKey").asText(), 1);
            jdbc.update("insert into catalog_product_image values (?,?,?,?)", second, product, secondUpload.path("objectKey").asText(), 0);
            jdbc.update("insert into catalog_product_image values (?,?,?,?)", foreign, other, "seller/foreign.jpg", 0);
            String path = "/internal/v1/auctions/" + auction + "/images";
            request(app, "GET", path, null, null, null, 503);
            request(app, "GET", path + "/" + first, null, null, null, 503);
            request(app, "GET", path + "/thumbnail", null, null, null, 503);

            jdbc.update("update catalog_registration set state='CREATED' where auction_id=?", auction);
            request(app, "GET", path, null, null, null, 404);
            jdbc.update("update catalog_product set status='PUBLISHED' where product_id=?", product);
            assertThat(JSON.convertValue(request(app, "GET", path, null, null, null, 200).path("imageIds"),
                    new TypeReference<List<String>>() { })).containsExactly(second.toString(), first.toString());
            assertThat(request(app, "GET", path + "/" + first, null, null, null, 200).path("signedUrl").asText())
                    .contains(firstUpload.path("uploadId").asText(), "X-Amz-Signature");
            assertThat(request(app, "GET", path + "/thumbnail", null, null, null, 200).path("signedUrl").asText())
                    .contains(secondUpload.path("uploadId").asText(), "X-Amz-Signature");
            UUID revision = UUID.randomUUID();
            String productPath = "/internal/v1/auctions/" + auction + "/product";
            String stage = """
                    {"seller":"seller","revision":"%s","edit":{"description":"Revised public description",
                     "images":[{"imageId":"%s"},{"imageId":"%s"}]}}
                    """.formatted(revision, first, second);
            request(app, "POST", productPath + "-revisions", null, null, stage.replace("\"seller\",\"revision\"", "\"other\",\"revision\""), 404);
            request(app, "POST", productPath + "-revisions", null, null, stage.replace(first.toString(), foreign.toString()), 400);
            request(app, "POST", productPath + "-revisions", null, null,
                    stage.replace("{\"imageId\":\"" + first + "\"}", "null"), 400);
            request(app, "POST", productPath + "-revisions", null, null, stage, 204);
            assertThat(request(app, "GET", productPath, null, null, null, 200)).isEqualTo(JSON.readTree("""
                    {"product":{"categoryId":"DIGITAL","conditionGrade":"GOOD","description":"Test"}}
                    """));
            String selection = "?revision=" + revision;
            assertThat(request(app, "GET", productPath + selection, null, null, null, 200)
                    .path("product").path("description").asText()).isEqualTo("Revised public description");
            assertThat(JSON.convertValue(request(app, "GET", path + selection, null, null, null, 200).path("imageIds"),
                    new TypeReference<List<String>>() { })).containsExactly(first.toString(), second.toString());
            assertThat(request(app, "GET", path + "/thumbnail" + selection, null, null, null, 200).path("signedUrl").asText())
                    .contains(firstUpload.path("uploadId").asText(), "X-Amz-Signature");

            UUID copied = UUID.randomUUID();
            String copy = """
                    {"seller":"seller","revision":"%s","imageId":"%s","uploadId":"%s"}
                    """.formatted(revision, first, copied);
            request(app, "POST", productPath.replace("/product", "/image-copies"), null, null, copy, 204);
            assertThat(app.getBean(com.bidflow.application.storage.ObjectStorage.class)
                    .headObject("products/seller/" + copied)).isPresent();
            jdbc.update("update catalog_product_image set object_key='missing' where image_id=?", first);
            request(app, "GET", path + "/" + first, null, null, null, 404);
            request(app, "GET", path + "/" + foreign, null, null, null, 404);
            request(app, "GET", path + "/" + UUID.randomUUID(), null, null, null, 404);
            request(app, "GET", "/internal/v1/auctions/" + UUID.randomUUID() + "/images", null, null, null, 404);
            jdbc.update("update catalog_registration set state='REJECTED', reason_code='REJECTED' where auction_id=?", auction);
            request(app, "GET", path, null, null, null, 404);
            request(app, "GET", path + "/" + first, null, null, null, 404);
        }
    }

    @Test void retainsAValidCreationResultWhileCatalogStorageIsTemporarilyUnavailable() throws Exception {
        String brokers = "127.0.0.1:" + KAFKA.getMappedPort(9092);
        String topic = AuctionCreationEvent.RESULT_TOPIC;
        String dlt = topic + ".DLT";
        var partition = new TopicPartition(topic, 0);
        try (var admin = Admin.create(Map.of("bootstrap.servers", brokers))) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1), new NewTopic(dlt, 1, (short) 1)))
                    .all().get(10, TimeUnit.SECONDS);
            try (var app = start(brokers, "local-catalog,catalog-creation")) {
                var jdbc = app.getBean(JdbcTemplate.class);
                var registration = UUID.randomUUID();
                var product = UUID.randomUUID();
                var auction = UUID.randomUUID();
                jdbc.update("insert into catalog_product values (?,'seller','Camera','Test','DIGITAL','GOOD','UNPUBLISHED',now())", product);
                jdbc.update("""
                        insert into catalog_registration
                        (seller_id,idempotency_key,payload_hash,registration_id,product_id,auction_id,state,accepted_at)
                        values ('seller','held-result',?,?,?,?,'PENDING',now())
                        """, "a".repeat(64), registration, product, auction);
                jdbc.execute("create sequence test_catalog_result_attempt");
                jdbc.execute("create table test_catalog_result_gate (blocked boolean not null)");
                jdbc.update("insert into test_catalog_result_gate values (true)");
                jdbc.execute("""
                        create function test_block_catalog_result() returns trigger language plpgsql as $$
                        begin
                            if old.registration_id = '%s'::uuid then
                                perform nextval('test_catalog_result_attempt');
                                if (select blocked from test_catalog_result_gate) then
                                    raise exception 'temporary catalog write conflict' using errcode = '40001';
                                end if;
                            end if;
                            return new;
                        end $$;
                        """.formatted(registration));
                jdbc.execute("""
                        create trigger test_hold_catalog_result before update on catalog_registration
                        for each row execute function test_block_catalog_result()
                        """);
                @SuppressWarnings("unchecked")
                KafkaTemplate<Object, Object> producer = app.getBean(KafkaTemplate.class);
                var result = Map.of("eventId", UUID.randomUUID(), "eventType", AuctionCreationEvent.CREATED, "schemaVersion", 1,
                        "occurredAt", Instant.now().toString(), "correlationId", registration.toString(),
                        "payload", Map.of("registrationId", registration, "auctionId", auction, "productId", product));
                long offset = producer.send(topic, product.toString(), JSON.writeValueAsString(result))
                        .get(10, TimeUnit.SECONDS).getRecordMetadata().offset();
                awaitCondition(20, () ->
                        jdbc.queryForObject("select last_value from test_catalog_result_attempt", Long.class) >= 4 || endOffset(admin, dlt) > 0);
                assertThat(endOffset(admin, dlt)).as("valid result is still pending at its original offset").isZero();
                assertThat(committedResult(admin, partition)).isLessThanOrEqualTo(offset);
                assertThat(request(app, "GET", STATUS, "seller", "held-result", null, 200).path("state").asText()).isEqualTo("PENDING");

                jdbc.update("update test_catalog_result_gate set blocked=false");
                awaitCondition(12, () -> committedResult(admin, partition) == offset + 1);
                var created = request(app, "GET", STATUS, "seller", "held-result", null, 200);
                assertThat(created.path("state").asText()).isEqualTo("CREATED");
                assertThat(created.path("auctionId").asText()).isEqualTo(auction.toString());
                assertThat(jdbc.queryForObject("select status from catalog_product where product_id=?", String.class, product))
                        .isEqualTo("PUBLISHED");
                assertThat(endOffset(admin, dlt)).isZero();

                producer.send(topic, product.toString(), "invalid result").get(10, TimeUnit.SECONDS);
                awaitCondition(12, () -> endOffset(admin, dlt) == 1);
            }
        }
    }

    private static void awaitCondition(int seconds, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        do {
            if (condition.call()) return;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Catalog result condition did not complete");
    }

    private static long endOffset(Admin admin, String topic) throws Exception {
        var partition = new TopicPartition(topic, 0);
        return admin.listOffsets(Map.of(partition, OffsetSpec.latest())).all().get(5, TimeUnit.SECONDS).get(partition).offset();
    }

    private static long committedResult(Admin admin, TopicPartition partition) throws Exception {
        var offset = admin.listConsumerGroupOffsets("catalog-auction-result").partitionsToOffsetAndMetadata()
                .get(5, TimeUnit.SECONDS).get(partition);
        return offset == null ? -1 : offset.offset();
    }

    @Test void survivesUnavailableTopicAndRecoversReceiptAndOriginalEventAfterRestart() throws Exception {
        String brokers = "127.0.0.1:" + KAFKA.getMappedPort(9092);
        String receiptKey = "recover-same-receipt";
        JsonNode receipt;
        String body;
        UUID eventId;
        try (var app = start(brokers)) {
            assertThat(app.containsBean("redisConnectionFactory")).isFalse();
            var jdbc = app.getBean(JdbcTemplate.class);
            try (var admin = Admin.create(Map.of("bootstrap.servers", brokers))) {
                assertThat(admin.listTopics().names().get(8, TimeUnit.SECONDS)).doesNotContain(AuctionCreationEvent.COMMAND_TOPIC);
            }
            request(app, "GET", "/actuator/health/readiness", null, null, null, 200);
            request(app, "GET", STATUS, null, receiptKey, null, 401);
            var upload = uploadImage(app);

            Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            body = """
                    {"title":"Catalog Camera","description":"Catalog HTTP fixture","categoryId":"DIGITAL","conditionGrade":"GOOD",
                     "startingPrice":10,"startsAt":"%s","endsAt":"%s","images":[{"uploadId":"%s"}]}
                    """.formatted(now.plusSeconds(720), now.plusSeconds(1800), upload.path("uploadId").asText());
            receipt = request(app, "POST", LISTINGS, "alice", receiptKey, body, 202);
            assertThat(receipt.path("state").asText()).isEqualTo("PENDING");
            assertThat(receipt.has("auctionId")).isFalse();
            assertThat(receipt.has("reasonCode")).isFalse();
            request(app, "POST", LISTINGS, "bob", "stolen-upload", body, 409);
            request(app, "POST", LISTINGS, "alice", receiptKey, body.replace("Catalog Camera", "Another Camera"), 409);
            request(app, "GET", STATUS, "bob", receiptKey, null, 404);

            app.getBean(CatalogOutbox.class).publishPending();
            assertThat(jdbc.queryForObject("select count(*) from catalog_creation_outbox where published_at is null", Integer.class)).isEqualTo(1);
            eventId = jdbc.queryForObject("select event_id from catalog_creation_outbox", UUID.class);
        }
        try (var admin = Admin.create(Map.of("bootstrap.servers", brokers))) {
            admin.createTopics(List.of(new NewTopic(AuctionCreationEvent.COMMAND_TOPIC, 1, (short) 1))).all().get(10, TimeUnit.SECONDS);
        }
        try (var app = start(brokers);
             var reader = new KafkaConsumer<String, String>(Map.of("bootstrap.servers", brokers, "group.id", "catalog-recovery-test",
                     "auto.offset.reset", "earliest", "enable.auto.commit", false), new StringDeserializer(), new StringDeserializer())) {
            assertThat(request(app, "GET", STATUS, "alice", receiptKey, null, 200)).isEqualTo(receipt);
            assertThat(request(app, "POST", LISTINGS, "alice", receiptKey, body, 202)).isEqualTo(receipt);
            reader.subscribe(List.of(AuctionCreationEvent.COMMAND_TOPIC));
            var records = reader.poll(Duration.ofSeconds(1));
            for (int i = 0; i < 15 && records.isEmpty(); i++) records = reader.poll(Duration.ofSeconds(1));
            assertThat(records).hasSize(1);
            ConsumerRecord<String, String> record = records.iterator().next();
            var event = JSON.readTree(record.value());
            assertThat(record.key()).isEqualTo(receipt.path("productId").asText());
            assertThat(event.path("eventId").asText()).isEqualTo(eventId.toString());
            assertThat(event.path("eventType").asText()).isEqualTo(AuctionCreationEvent.REQUESTED);
            assertThat(event.path("occurredAt").isTextual()).isTrue();
            assertThat(event.path("schemaVersion").intValue()).isEqualTo(1);
            assertThat(event.path("payload").path("registrationId").asText()).isEqualTo(receipt.path("registrationId").asText());
            assertThat(event.path("payload").has("objectKey")).isFalse();
            var typed = AuctionCreationEvent.readRequest(record.key(), new EventEnvelope<>(eventId, event.path("eventType").asText(),
                    event.path("schemaVersion").asInt(), Instant.parse(event.path("occurredAt").asText()),
                    event.path("correlationId").asText(), JSON.convertValue(event.path("payload"), new TypeReference<Map<String, Object>>() { })));
            assertThat(typed.productId()).isEqualTo(UUID.fromString(receipt.path("productId").asText()));
            assertThat(reader.poll(Duration.ofMillis(750))).isEmpty();
            var jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("select count(*) from catalog_creation_outbox where published_at is not null", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from catalog_product", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select to_regclass('auction') is null", Boolean.class)).isTrue();
        }
    }

    private JsonNode uploadImage(ConfigurableApplicationContext app) throws Exception {
        return uploadImage(app, new byte[] {1, 2, 3, 4});
    }

    private JsonNode uploadImage(ConfigurableApplicationContext app, byte[] bytes) throws Exception {
        var upload = request(app, "POST", "/api/v1/uploads/presign", "alice", null,
                "{\"contentType\":\"image/png\",\"contentLength\":" + bytes.length + "}", 201);
        var put = HttpRequest.newBuilder(URI.create(upload.path("uploadUrl").asText())).timeout(Duration.ofSeconds(10))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        upload.path("requiredHeaders").properties().forEach(header -> put.header(header.getKey(), header.getValue().asText()));
        assertThat(client.send(put.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        return upload;
    }

    private static ConfigurableApplicationContext start(String brokers) {
        return start(brokers, "local-catalog");
    }

    private static ConfigurableApplicationContext start(String brokers, String profiles, String... extra) {
        var args = new java.util.ArrayList<>(List.of("--spring.profiles.active=" + profiles, "--server.port=0",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + DB.getMappedPort(5432) + "/bidflow_catalog",
                "--spring.datasource.username=" + DB.getUsername(), "--spring.datasource.password=" + DB.getPassword(),
                "--spring.kafka.bootstrap-servers=" + brokers,
                "--bidflow.catalog.storage.endpoint=http://127.0.0.1:" + STORAGE.getMappedPort(8333),
                "--bidflow.catalog.outbox.interval-ms=60000"));
        args.addAll(List.of(extra));
        return CatalogApplication.application().run(args.toArray(String[]::new));
    }

    private JsonNode request(ConfigurableApplicationContext app, String method, String path, String actor, String key,
                             String body, int expected) throws Exception {
        return request(app, method, path, actor, key, body, expected, null);
    }

    private JsonNode request(ConfigurableApplicationContext app, String method, String path, String actor, String key,
                             String body, int expected, String proof) throws Exception {
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(12));
        if (actor != null) request.header("X-Actor-Id", actor);
        if (proof != null) request.header("X-BidFlow-Cutover-Proof", proof);
        if (key != null) request.header("Idempotency-Key", key);
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        else request.method(method, HttpRequest.BodyPublishers.noBody());
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(method + " " + path).isEqualTo(expected);
        if (path.startsWith("/internal/v1/") || expected == 200 && path.equals(STATUS)
                || expected == 201 && path.equals(LISTINGS))
            assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return response.body().isEmpty() ? JSON.nullNode() : JSON.readTree(response.body());
    }
}
