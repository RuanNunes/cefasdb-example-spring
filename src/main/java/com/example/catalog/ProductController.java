package com.example.catalog;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@RestController
class ProductController {
    private static final String TABLE = "products";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final long MAX_PRICE_CENTS = 1_000_000_000L;
    private static final int MAX_NAME_LENGTH = 200;

    private final RestClient cefas;
    private final ObjectMapper json;

    ProductController(RestClient.Builder builder, ObjectMapper json,
                      @Value("${cefas.url:http://127.0.0.1:8080}") String endpoint) {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.cefas = builder.baseUrl(endpoint).requestFactory(factory).build();
        this.json = json;
        var status = call("/v1/tables", Map.of("name", TABLE, "keySchema", Map.of("pk", "id"))).status();
        if (status != 201 && status != 409) {
            throw new IllegalStateException("CefasDB table creation failed (HTTP " + status + ")");
        }
    }

    @GetMapping("/readyz")
    ResponseEntity<Void> ready() {
        try {
            cefas.get().uri("/readyz").retrieve().toBodilessEntity();
            return ResponseEntity.noContent().build();
        } catch (RestClientException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CefasDB is not ready");
        }
    }

    @PostMapping("/products")
    ResponseEntity<Product> create(@RequestBody(required = false) String body) {
        var fields = parse(body);
        var product = product(fields.path("id").isTextual() ? fields.get("id").textValue() : null, fields);
        if (write(product, "attribute_not_exists(id)") == 412) {
            throw new ApiException(HttpStatus.CONFLICT, "Product already exists");
        }
        return ResponseEntity.created(URI.create("/products/" + product.id())).body(product);
    }

    @GetMapping("/products/{id}")
    Product read(@PathVariable String id) {
        requireKnownId(id);
        var response = call("/v1/GetItem", Map.of("table", TABLE, "key", key(id), "consistency", "strong"));
        var body = response.body();
        if (response.status() != 200 || body == null || !body.path("found").isBoolean()) {
            throw badGateway(response.status());
        }
        if (!body.get("found").booleanValue()) {
            throw notFound();
        }
        var item = body.path("item");
        var name = item.path("name").path("S");
        var cents = item.path("priceCents").path("N");
        try {
            if (!name.isTextual() || !cents.isTextual()) {
                throw new NumberFormatException("Missing product attributes");
            }
            return new Product(id, name.textValue(), Long.parseLong(cents.textValue()));
        } catch (NumberFormatException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Invalid stored product");
        }
    }

    @PutMapping("/products/{id}")
    Product update(@PathVariable String id, @RequestBody(required = false) String body) {
        requireKnownId(id);
        var product = product(id, parse(body));
        if (write(product, "attribute_exists(id)") == 412) {
            throw notFound();
        }
        return product;
    }

    @DeleteMapping("/products/{id}")
    ResponseEntity<Void> delete(@PathVariable String id) {
        requireKnownId(id);
        var status = call("/v1/DeleteItem", Map.of("table", TABLE, "key", key(id),
            "condition", "attribute_exists(id)")).status();
        if (status == 412) {
            throw notFound();
        }
        if (status != 200) {
            throw badGateway(status);
        }
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, String>> handle(ApiException e) {
        return ResponseEntity.status(e.status).contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("error", e.getMessage()));
    }

    private int write(Product product, String condition) {
        var status = call("/v1/PutItem", Map.of("table", TABLE, "condition", condition, "item", Map.of(
            "id", Map.of("S", product.id()),
            "name", Map.of("S", product.name()),
            "priceCents", Map.of("N", Long.toString(product.priceCents()))
        ))).status();
        if (status != 200 && status != 412) {
            throw badGateway(status);
        }
        return status;
    }

    private Result call(String path, Map<String, ?> payload) {
        try {
            return cefas.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(payload)
                .exchange((request, response) -> {
                    var status = response.getStatusCode().value();
                    return new Result(status, status == 200 ? response.bodyTo(JsonNode.class) : null);
                });
        } catch (RestClientException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "CefasDB request failed");
        }
    }

    private JsonNode parse(String body) {
        try {
            var node = body == null ? null : json.readTree(body);
            if (node == null || !node.isObject()) {
                throw invalid();
            }
            return node;
        } catch (JsonProcessingException e) {
            throw invalid();
        }
    }

    private static Product product(String id, JsonNode fields) {
        var name = fields.path("name");
        var price = fields.path("priceCents");
        if (id == null || !ID.matcher(id).matches()
                || !name.isTextual() || name.textValue().isBlank() || name.textValue().length() > MAX_NAME_LENGTH
                || !price.isIntegralNumber() || !price.canConvertToLong()
                || price.longValue() < 0 || price.longValue() > MAX_PRICE_CENTS) {
            throw invalid();
        }
        return new Product(id, name.textValue(), price.longValue());
    }

    private static void requireKnownId(String id) {
        if (!ID.matcher(id).matches()) {
            throw notFound();
        }
    }

    private static Map<String, ?> key(String id) {
        return Map.of("id", Map.of("S", id));
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "Invalid product");
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "Product not found");
    }

    private static ApiException badGateway(int status) {
        return new ApiException(HttpStatus.BAD_GATEWAY, "CefasDB returned HTTP " + status);
    }

    record Product(String id, String name, long priceCents) {}

    private record Result(int status, JsonNode body) {}

    private static final class ApiException extends RuntimeException {
        private final HttpStatus status;

        ApiException(HttpStatus status, String message) {
            super(message, null, false, false);
            this.status = status;
        }
    }
}