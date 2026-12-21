# Flash Sale Inventory

[![CI/CD](https://github.com/whyeric92-eng/flash-sale-inventory/actions/workflows/ci-cd.yml/badge.svg)](https://github.com/whyeric92-eng/flash-sale-inventory/actions/workflows/ci-cd.yml)

**Java 17 · Spring Boot · PostgreSQL · Redis · Docker · AWS EC2 · GitHub Actions**

A flash-sale backend where many buyers compete for the same stock.
The first implementation sold **500 units from a stock of 100**. A conditional SQL update fixed
the race. Redis then moved stock checks and order queueing off the database request path.

At 50 concurrent clients, switching from synchronous writes to a queue with four workers raised
HTTP throughput from **341 to 2,920 requests/s** and cut p99 latency from **444 to 38 ms**.
The trade-off was a longer wait for all 5,000 orders to reach PostgreSQL, from 29.36 to 34.80 seconds.

[**Live Swagger UI**](https://eric-flash-sale.duckdns.org/swagger-ui/index.html#/) · [Try an order](#try-an-order) · [Benchmarks](#benchmarks) · [Run locally](#run-locally) · [Deployment](#deployment)

## Try an order

Open the [public demo](https://eric-flash-sale.duckdns.org/swagger-ui/index.html#/) or [Swagger UI locally](http://localhost:8080/swagger-ui.html) after [local setup](#run-locally).
The public demo shares limited stock. Please place only one test order and run load tests locally.

1. Register with `POST /auth/register` using a unique username and a disposable password (8–72 characters).
   Copy the returned `token` into **Authorize**. Swagger adds the Bearer prefix.
2. Use `GET /inventory` to find a row with positive `stockQuantity`. Copy its `productId`, not the inventory row ID.
3. Call `POST /orders` with the product ID and quantity, for example `{"productId": 2, "quantity": 1}`.
4. A `202 Accepted` response contains an `orderNo`. Pass it to `GET /orders/no/{orderNo}`.
   If the status is `QUEUED`, check again shortly. `CREATED` means the order was saved.
   The nested order can still be `PENDING` because it tracks a separate business state.

Insufficient stock returns `409`. A queued order that fails the database stock check becomes `FAILED`.

## How ordering works

```mermaid
sequenceDiagram
    participant C as Buyer
    participant A as Spring Boot
    participant R as Redis
    participant W as Worker
    participant P as PostgreSQL
    C->>A: POST /orders
    A->>R: Lua checks stock
    alt Insufficient stock
        A-->>C: 409 Conflict
    else Stock available
        Note over R: Same script reserves stock, enqueues the order and records QUEUED
        A-->>C: 202 Accepted with orderNo
        W->>R: BLMOVE from queue to processing
        W->>P: Conditional stock update and order insert in one transaction
        P-->>W: Commit
        W->>R: Remove message from processing
        C->>A: GET /orders/no/{orderNo}
        A-->>C: CREATED with the saved order
    end
```

- **Stock checks.** The [reservation script](src/main/resources/scripts/decrease_stock_and_enqueue.lua)
  runs without interleaving other Redis commands. PostgreSQL independently checks
  `stock_quantity >= quantity` in the update that deducts stock.
- **Crash recovery.** On startup, the [consumer](src/main/java/com/flashsale/inventory/service/OrderQueueConsumer.java)
  requeues unfinished messages. If a worker crashed after commit but before acknowledgement, the
  existing `order_no` identifies the replay. A unique constraint handles concurrent duplicates.
  A duplicate counts as success and never triggers a refund.
- **Failure handling.** If PostgreSQL rejects the reservation for insufficient stock, a
  [second Lua script](src/main/resources/scripts/restore_stock_and_remove.lua) restores Redis stock
  and removes the processing entry together. Malformed messages go to a dead-letter list.
  Transient failures currently retry without a limit.
- **Scope.** Multiple workers share one application instance. Startup recovery assumes no other
  instance is processing messages. Deduplication covers replays of the same order number.
  A new `POST /orders` creates a new order number.

Product reads use cache-aside with randomized TTLs, negative caching for missing products and
delayed double deletion after updates. Reads fall back to PostgreSQL when Redis is unavailable.

## Benchmarks

### Order throughput and completion time

Each run sent 10,000 one-unit orders for one product with 5,000 units in stock.
Every run below returned 5,000 successes (`201` synchronous or `202` queued) and 5,000 conflicts
(`409`). PostgreSQL contained exactly 5,000 orders and zero stock. Redis stock also reached zero
in all Redis-backed versions.

| Version | HTTP req/s | HTTP p99 (ms) | All orders saved (s) | Orders saved/s |
|---|---:|---:|---:|---:|
| Atomic SQL (`be338d0`) | 323 | 452.4 | 30.97 | 161.4 |
| Synchronous Redis (`8cd4d70`) | 341 | 444.2 | 29.36 | 170.3 |
| Queue (`c048d8a`), 1 worker | 2,973 | 34.6 | 77.27 | 64.7 |
| 2 workers | 2,882 | 31.4 | 41.03 | 121.9 |
| **4 workers** | **2,920** | **37.5** | **34.80** | **143.7** |
| 8 workers | 2,764 | 33.9 | 35.85 | 139.5 |
| 10 workers | 2,510 | 41.6 | 34.71 | 144.1 |

HTTP throughput includes sold-out responses. Completion time runs from the first request through
the last response plus any time spent waiting for the queue and processing list to drain.
Orders saved/s divides 5,000 by that total time.

For this local workload, I recommend **four workers**. They delivered **2.22×** the persistence
throughput of one worker, while increasing the pool to ten cut median completion time by just
0.09 seconds. That difference was small compared with the variation across the three four-worker
runs (34.80, 31.71 and 57.83 seconds). The application defaults to one worker.

### Sold-out traffic and product reads

| Workload | Baseline | Optimized | Result |
|---|---|---|---|
| 5,000 orders for 100 units | Atomic SQL, 2,427 req/s | Synchronous Redis, 3,683 req/s | Both sold exactly 100 units |
| 5,000 reads of one product | Uncached, 3,190 req/s | Warm cache, 11,722 req/s | All responses were 200, p99 fell from 33 to 13 ms |

The original oversell reproducer (`a272c4f`) used a separate workload of 500 requests for 100 units.
The read comparison used `8cd4d70` and `be2527c`.

**Method.** One Windows laptop ran Java 17, PostgreSQL 16.4, Redis 7.4 and oha 1.16.0.
Each configuration started with a fresh database and a 500-request warm-up at concurrency 10.
Results are per-column medians of three runs at concurrency 50 in a fixed test order.
These numbers describe local comparisons only.

## API access

Send `Authorization: Bearer <token>` on protected routes. Registration creates a `USER`.
Tokens expire after 60 minutes and retain the role granted at login until expiration.

| Access | Routes |
|---|---|
| Public | `POST /auth/register`, `POST /auth/login`, Swagger UI and OpenAPI docs |
| Signed in | `GET /products`, `GET /products/{id}`, `GET /inventory`, `GET /inventory/{id}` |
| Signed in, own orders only | `POST /orders`, `GET /orders`, `GET /orders/{id}`, `GET /orders/no/{orderNo}` |
| Admin | `POST /products`, `PUT /products/{id}`, `DELETE /products/{id}`, `POST /inventory`, `DELETE /inventory/{id}` |

Missing authentication returns `401`, insufficient privileges return `403`, and another buyer's order returns `404`.

## Run locally

Install Java 17 and start Docker with Compose. The following commands use Windows PowerShell.
Keep ports 5432, 6379 and 8080 available.

1. If you don't already have a local `.env`, run `Copy-Item .env.example .env`.
   Set `POSTGRES_PASSWORD` and `JWT_SECRET` in that file. Generate the Base64 secret with
   `openssl rand -base64 48`. Keep the remaining defaults for the commands below.
2. Run `.\mvnw spring-boot:run`. Spring Boot starts [PostgreSQL and Redis](docker-compose.yml)
   through Compose and Flyway applies the [migrations](src/main/resources/db/migration).
3. Register `localadmin` in [local Swagger UI](http://localhost:8080/swagger-ui.html).
   In a second terminal, grant that account admin access in the local database.

   ```powershell
   "UPDATE users SET role = 'ADMIN' WHERE username = 'localadmin';" | docker exec -i flash-sale-postgres psql -U flashsale -d flashsale_inventory
   ```

4. Log in again with `POST /auth/login` to get a fresh token. Use **Authorize**, then create
   a product with `POST /products` and `{"productName":"Demo item"}`. Use the returned ID in
   `POST /inventory`, for example `{"productId":1,"stockQuantity":100}`.
5. Sign out of Swagger and [try an order](#try-an-order) as a regular user.

### Tests

Run `.\mvnw clean test` with Docker running. The [test suite](src/test/java/com/flashsale/inventory)
uses Testcontainers for PostgreSQL and Redis and Awaitility for asynchronous assertions.
Coverage includes competing buyers, concurrent duplicate deliveries for the last item,
queue recovery, cache fallback and role-based access.

### Repeat the local load tests

**Use a disposable local database only.** The order script truncates all orders, resets stock
for product 1 and deletes queue, processing, dead-letter and order status data in Redis.

Install [oha](https://github.com/hatoo/oha), register the local test account `tester` with
password `password123`, and verify that product 1 has an inventory row. To test four workers,
restart the application with
`.\mvnw spring-boot:run "-Dspring-boot.run.arguments=--order-queue.consumer.worker-count=4"`.

```powershell
.\scripts\load-test.ps1 -Concurrency 10 -Requests 500 -Stock 100
.\scripts\load-test.ps1 -Concurrency 50 -Requests 10000 -Stock 5000
.\scripts\load-test-product.ps1 -Concurrency 50 -Requests 5000
```

For the 10,000-request run, check for 5,000 responses each of `202` and `409`, 5,000 units sold,
and zero stock in both stores. The product script clears the cache and warms it with one read.
These commands exercise the current checkout. The historical comparisons used separate builds
of the revisions listed above with the scripts pointed at each build's containers.

## Deployment

The public demo runs on one AWS EC2 instance. nginx terminates HTTPS and rate-limits registration,
login and the exact `/orders` path by IP. Requests over the limit return `429`.
[Production Compose](docker-compose.prod.yml) binds the application to loopback and keeps
PostgreSQL and password-protected Redis on the Docker network with persistent volumes.

1. [GitHub Actions](.github/workflows/ci-cd.yml) runs tests. Successful pushes to `main` publish
   a [Docker image](Dockerfile) to GHCR tagged with the commit SHA and `latest`.
2. A [systemd timer](scripts/systemd/flash-sale-deploy.timer) checks for a new image every five minutes.
   The [deployment script](scripts/deploy.sh) replaces the application container and probes `/v3/api-docs`.
3. If the new image fails the 90-second readiness check, the script restores the previous image.
   Compose files and host scripts are updated separately.

Single-instance deployments briefly interrupt service. Image rollback leaves Flyway migrations
in place, so schema changes must remain compatible with the previous release. Redis uses RDB
snapshots, which can lose recent reservations and queued messages after an abrupt failure.
