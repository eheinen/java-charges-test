package com.taller.charges;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Adversarial tests for UC-01 — idempotent charge creation.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IdempotencyBugTest {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    private final ObjectMapper mapper = new ObjectMapper();

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private String chargeJson(String idempotencyKey, String email) {
        return "{"
                + "\"idempotencyKey\":\"" + idempotencyKey + "\","
                + "\"amount\":12.50,"
                + "\"currency\":\"USD\","
                + "\"customerEmail\":\"" + email + "\","
                + "\"cardToken\":\"tok_visa\""
                + "}";
    }

    private String extractChargeId(String body) throws Exception {
        JsonNode node = mapper.readTree(body);
        return node.get("id").asText();
    }

    @Test
    void replaySameIdempotencyKeyReturnsSameChargeId() throws Exception {
        String key = "replay_key_" + System.nanoTime();
        String json = chargeJson(key, "replay@example.com");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<String> entity = new HttpEntity<>(json, headers);

        ResponseEntity<String> first = rest.exchange(
                url("/charges"), HttpMethod.POST, entity, String.class);
        ResponseEntity<String> second = rest.exchange(
                url("/charges"), HttpMethod.POST, entity, String.class);

        assertEquals(201, first.getStatusCode().value());
        assertEquals(201, second.getStatusCode().value());
        assertEquals(extractChargeId(first.getBody()), extractChargeId(second.getBody()));
    }

    @Test
    void concurrentSameIdempotencyKeyCreatesOnlyOneCharge() throws Exception {
        String key = "concurrent_key_" + System.nanoTime();
        String email = "race@example.com";
        String json = chargeJson(key, email);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        Set<String> chargeIds = Collections.synchronizedSet(new HashSet<>());

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    ResponseEntity<String> resp = rest.exchange(
                            url("/charges"),
                            HttpMethod.POST,
                            new HttpEntity<>(json, headers),
                            String.class);
                    if (resp.getStatusCode().value() == 201 && resp.getBody() != null) {
                        chargeIds.add(extractChargeId(resp.getBody()));
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));

        assertEquals(1, chargeIds.size(),
                "expected one charge id for one idempotency key; got: " + chargeIds);

        ResponseEntity<String> search = rest.exchange(
                url("/customers/search?email=" + email),
                HttpMethod.GET,
                null,
                String.class);
        JsonNode results = mapper.readTree(search.getBody());
        assertEquals(1, results.size(),
                "search by email should return one charge, not duplicates");
    }
}
