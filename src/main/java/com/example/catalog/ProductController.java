package com.example.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ProductController {
    private static final String TABLE = "spring_products";
    private final RestClient cefas;

    ProductController(RestClient.Builder builder,
                      @Value("${cefas.url:http://127.0.0.1:8080}") String endpoint) {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(5));
        cefas = builder.baseUrl(endpoint).requestFactory(factory).build();
        try {
            cefas.post().uri("/v1/tables").body(Map.of("name", TABLE, "keySchema", Map.of("pk", "id")))
                .retrieve().toBodilessEntity();
        } catch (RestClientResponseException e) {
            if (e.getStatusCode() != HttpStatus.CONFLICT) {
                throw e;
            }
        }
    }

    @GetMapping("/readyz")
    ResponseEntity<Void> ready() {
        try {
            cefas.get().uri("/readyz").retrieve().toBodilessEntity();
            return ResponseEntity.noContent().build();
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "CefasDB is not ready", e);
        }
    }

    @PostMapping("/products")
    ResponseEntity<Product> put(@RequestBody Product product) {
        if (product.id() == null || !product.id().matches("[a-zA-Z0-9_-]{1,40}")
                || product.name() == null || product.name().isBlank()
                || product.priceCents() == null || product.priceCents() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected id, name and nonnegative priceCents");
        }
        try {
            cefas.post().uri("/v1/PutItem").body(Map.of("table", TABLE, "item", Map.of(
                "id", Map.of("S", product.id()),
                "name", Map.of("S", product.name()),
                "priceCents", Map.of("N", product.priceCents().toString())
            ))).retrieve().toBodilessEntity();
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "CefasDB write failed", e);
        }
        return ResponseEntity.created(URI.create("/products/" + product.id())).body(product);
    }

    @GetMapping("/products/{id}")
    ResponseEntity<Product> get(@PathVariable String id) {
        try {
            var response = cefas.post().uri("/v1/GetItem")
                .body(Map.of("table", TABLE, "key", Map.of("id", Map.of("S", id)), "consistency", "strong"))
                .retrieve().body(JsonNode.class);
            if (response == null || !response.path("found").isBoolean()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid CefasDB read response");
            }
            if (!response.path("found").booleanValue()) {
                return ResponseEntity.notFound().build();
            }
            var item = response.path("item");
            var name = item.path("name").path("S");
            var cents = item.path("priceCents").path("N");
            if (!name.isTextual() || !cents.isTextual()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid stored product");
            }
            return ResponseEntity.ok(new Product(id, name.textValue(), Integer.valueOf(cents.textValue())));
        } catch (RestClientException | NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "CefasDB read failed", e);
        }
    }

    record Product(String id, String name, Integer priceCents) {}
}
