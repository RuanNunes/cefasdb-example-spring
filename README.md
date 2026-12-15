# CefasDB + Spring Boot: product catalog

A REST API that stores products as documents in [CefasDB](https://github.com/CefasDB/cefasdb-core). Each product is keyed by `id`. The example stores prices as integer cents (`N` on the wire) and uses a strong read to fetch the product just written.

## Run with Docker Compose

With Docker and Compose running, from this project directory:

```sh
docker compose up -d --build --wait
curl -fsS http://127.0.0.1:8081/readyz
```

The application waits for CefasDB to pass `/readyz`. The application's own `/readyz` returns HTTP 204 when the database is ready and HTTP 503 otherwise. It listens on `127.0.0.1:8081`; set `APP_PORT` to change the host port. Stop with `docker compose down`; data remains in the named volume. `docker compose down -v` also deletes that data.

The database image uses the checksum-verified CefasDB v0.9.4 release binary (Linux amd64/arm64), persistent storage, and a durable single-node profile inspired by CefasDB's `deploy/docker-compose.yml`. The database is only available on the Compose network.

## Run without Docker

Requires Java 21+ and Maven 3.9+. Download the `cefas-server` binary for your platform from the [CefasDB v0.9.4 release](https://github.com/CefasDB/cefasdb-core/releases/tag/v0.9.4) and start it in a separate terminal (Linux x86-64 shown):

```sh
chmod +x cefas-server-linux-amd64
./cefas-server-linux-amd64 -data ./demo-data -http 127.0.0.1:8080
```

```sh
mvn package
java -jar target/product-catalog-0.1.0.jar
```

Set `CEFAS_URL` to override the database URL. The application creates `spring_products` on startup and listens on `127.0.0.1:8081`.

```sh
curl -i -H 'Content-Type: application/json' -d '{"id":"pen-01","name":"Blue pen","priceCents":299}' http://127.0.0.1:8081/products
curl -fsS http://127.0.0.1:8081/products/pen-01
curl -i http://127.0.0.1:8081/products/not-seeded
```

Expected: HTTP 201, the same document on GET, and HTTP 404 for an unknown ID. Posting a known ID replaces its document. This is a local demo without authentication; do not expose it publicly.
