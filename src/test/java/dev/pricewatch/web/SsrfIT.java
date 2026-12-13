package dev.pricewatch.web;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;

/**
 * With the guard on, as in production: neither adding a target nor "Find price" can point the
 * server at itself or the network it sits on.
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pricewatch.scheduler.enabled=false",
        "pricewatch.http.allow-private-addresses=false"})
@Import(PostgresTestConfig.class)
class SsrfIT {

    @Autowired
    TestRestTemplate rest;

    @Test
    void previewCannotReachInternalAddresses() {
        for (String url : new String[] {"http://127.0.0.1:5432/", "http://169.254.169.254/latest/meta-data/", "http://localhost/"}) {
            ResponseEntity<JsonNode> res = rest.postForEntity("/targets/preview", Map.of("url", url), JsonNode.class);
            assertThat(res.getStatusCode()).as(url).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(res.getBody().get("detail").asString()).as(url).contains("private or internal");
        }
    }

    @Test
    void aTargetCannotBeAddedForAnInternalAddress() {
        ResponseEntity<JsonNode> res = rest.postForEntity("/targets", Map.of(
                "url", "http://10.0.0.1/admin", "selector", ".price", "threshold", new BigDecimal("10"),
                "currency", "GBP", "intervalSeconds", 900), JsonNode.class);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(res.getBody().get("detail").asString()).contains("private or internal");
    }
}
