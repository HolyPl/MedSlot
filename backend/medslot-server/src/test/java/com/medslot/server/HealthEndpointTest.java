package com.medslot.server;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HealthEndpointTest {

    @Autowired
    private TestRestTemplate http;

    @Test void apiDocumentationIsDisabledByDefault() {
        assertThat(http.getForEntity("/v3/api-docs",String.class).getStatusCode()).isNotEqualTo(HttpStatus.OK);
        assertThat(http.getForEntity("/swagger-ui/index.html",String.class).getStatusCode()).isNotEqualTo(HttpStatus.OK);
    }
    @Test
    void healthReportsUpWithoutExposingComponents() {
        var response = http.getForEntity("/actuator/health", JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().path("status").asText()).isEqualTo("UP");
        assertThat(response.getBody().has("components")).isFalse();
        assertThat(response.getBody().has("details")).isFalse();
    }

    @Test
    void livenessAndReadinessAreAvailable() {
        for (var group : new String[]{"liveness", "readiness"}) {
            var response = http.getForEntity("/actuator/health/" + group, JsonNode.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().path("status").asText()).isEqualTo("UP");
        }
    }

    @Test
    void operationalAndConfigurationEndpointsAreNotExposed() {
        for (var endpoint : new String[]{"env", "configprops", "beans", "metrics", "info"}) {
            var response = http.getForEntity("/actuator/" + endpoint, String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }
}
