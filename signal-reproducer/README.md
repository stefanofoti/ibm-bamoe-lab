# signal-reproducer

Reproducer for IBM BAMOE `9.4.2-ibm-0002` with JDBC persistence: `ProcessService.signalProcessInstance` loads every waiting instance in order to signal one.

## Observed behaviour

`signalProcessInstance(process, processInstanceId, data, signalName)` targets **one** instance whose id is known. Before delivering the signal, BAMOE checks that the instance is waiting for it, and that check:

1. reads the persisted state (`payload`) of **every** instance of the process that waits for the same signal;
2. does it **twice**: once for `signalName`, once for `"Message-" + signalName`;
3. keeps the whole result set in memory, then compares ids.

So the cost of a signal grows with the number of instances waiting, not with the work done:

- one signal transfers *waiting instances × payload size* from the database, so with tens of thousands of instances it takes seconds instead of milliseconds;
- concurrent signals share the database → application bandwidth, so their times add up;
- each signal holds a connection and a full copy of the result set for the whole transfer: under load the application runs out of heap (`OutOfMemoryError`) and out of pooled connections.

## Root cause

```
ProcessServiceImpl.signalProcessInstance(process, id, data, signalName)
 └─ ProcessInstances.acceptingEventType(signalName, id)       // default method, not overridden by JDBCProcessInstances
     ├─ waitingForEventType(signalName)              → GenericRepository.findAllInternalWaitingFor   full scan #1
     └─ waitingForEventType("Message-" + signalName) → GenericRepository.findAllInternalWaitingFor   full scan #2
```

Confirmed from the 9.4.2 bytecode and from a stack trace of a slow signal.

- `acceptingEventType` already has the instance loaded (`findById`), but checks the waiting state by listing all waiting instances and matching ids. Both scans are arguments of `Stream.concat`, so both always run.
- `findAllInternalWaitingFor` adds every row, payload included, to an `ArrayList` before returning. Its query has no predicate on the instance id:

```sql
SELECT payload, version
FROM event_types, process_instances
WHERE process_instances.id = event_types.process_instance_id
  AND process_id = ? AND event_type = ? AND process_version = ?
```

`EXPLAIN ANALYZE` shows a cheap plan, because it neither detoasts nor sends the `bytea` payloads. The cost appears when the rows are transferred.

**Expected:** signalling one known instance should cost the same however many others are waiting. For example, `acceptingEventType` could check the events of the instance it has already loaded, or query `event_types` by `process_instance_id`. Separately, `findAllInternalWaitingFor` should stream its results instead of collecting them in a list.

## Measurements

Local bench: PostgreSQL 17 in Docker, about 2.4 KB of payload per instance, `-Xmx2g`. The figures show trends, not the timings of a specific installation.

**One signal at a time, no network limit**

| Instances waiting | Payload per scan | `signalProcessInstance` |
|---|---|---|
| 1,006 | 2.4 MB | 44–365 ms |
| 10,006 | 24 MB | 192–519 ms |
| 50,006 | 119 MB | 615–1,050 ms |

**One signal at a time, 50,006 waiting (119 MB), network limited on the database side**

| Network | `signalProcessInstance` |
|---|---|
| delay 20 ms | 1.5–1.7 s |
| 100 Mbit/s | 10.6 s |
| 2 ms + 50 Mbit/s | 21.3 s |

Latency matters little. Bandwidth dominates: time ≈ payload ÷ bandwidth.

**Concurrent signals, 50,000 waiting (119 MB), 100 Mbit/s, pool of 200 connections**

| Concurrent | OK / failed | Median | Slowest |
|---|---|---|---|
| 1 | 1 / 0 | 10.6 s | 10.6 s |
| 5 | 5 / 0 | 51.4 s | 52.9 s |
| 10 | 10 / 0 | 105.2 s | 158.2 s |
| 20 | 20 / 0 | 235.9 s | 368.3 s (heap at 2,027 / 2,048 MB) |
| 100 | 1 / 84, 15 still pending | — | 302 s |

At 100 concurrent signals: 51 `OutOfMemoryError: Java heap space`, 51 `Connection is not available, request timed out after 60000ms`, 78 Hikari `Apparent connection leak detected`.

**Queries of a single signal** (20,000 waiting, 2 ms + 100 Mbit/s, 5 concurrent; from `queries.csv`)

| Rows | Bytes | ms | Parameters |
|---|---|---|---|
| 1 | 2,497 | 516 | `<id>` (load by id) |
| **19,993** | **49,922,521** | **16,565** | `approval-A` (scan #1) |
| 0 | 0 | 974 | `Message-approval-A` (scan #2) |
| 1 | 2,497 | 900 | `<id>` |
| 1 | 2,497 | 843 | `<id>` |

## Running it

Requires Docker with Compose, plus `bash`, `curl` and `jq`.

```bash
docker compose up -d             # database, network simulation, application (port 8088)
./init-instances.sh 20000        # 20,000 instances waiting for the signal "approval-A"
./send-signals.sh 10 1000        # 1,000 signals, 10 at a time, each to a different instance
```

| File | Purpose |
|---|---|
| `Dockerfile` | Multi-stage build. BAMOE artifacts come from the `quay.io/bamoe/maven-repository:9.4.2-ibm-0002` image, so no repository needs to be running. The image is published as `ghcr.io/stefanofoti/signal-reproducer` by `.github/workflows/publish-signal-reproducer.yml` (manual run, tag as input). |
| `docker-compose.yaml` | `db` (PostgreSQL 17), `db-network` (applies `tc netem` to what the database sends), `app` |
| `.env` | `DB_LATENCY` and `DB_BANDWIDTH` (`0` = no limit), `APP_IMAGE_TAG`, `APP_HEAP`, `HIKARI_POOL_SIZE`, `APP_PORT`, `SIGNAL_TIMEOUT` (default 45 s) |
| `init-instances.sh <count> [payloadBytes]` | Creates instances waiting for `approval-A`. `payloadBytes` (default 2048) sets the payload size. |
| `send-signals.sh <parallel> <total> [timeoutSeconds]` | Sends the signals with `ProcessService.signalProcessInstance` and measures each one. A signal with no response within the timeout (default `SIGNAL_TIMEOUT`) is recorded as `TIMEOUT`; the server keeps processing it. |
| `src/main/resources/signal/reproducer/SignalWaitProcess.bpmn2` | start → catch signal `approval-#{category}` → end |

The application image is pulled from `ghcr.io/stefanofoti/signal-reproducer:${APP_IMAGE_TAG}`. To run your own build instead: `docker build -t ghcr.io/stefanofoti/signal-reproducer:1.0.0 .` before `docker compose up -d`.

To change the network limits while the stack is running, edit `.env`, then run `docker compose up -d --force-recreate db-network`.

### Monitoring

For every signal the application records each database query: rows, bytes read and elapsed time, transfer included. `send-signals.sh`:

- prints the network limits actually applied, then one line per signal:
  `ok 200 client=20745ms signal=20739ms queries=6 rows=19995 bytes=49927515`
- writes `runs/<timestamp>/signals.csv` (one row per signal) and `runs/<timestamp>/queries.csv` (one row per database response: rows, bytes, ms, parameters, SQL);
- ends with a summary: successes, timeouts and failures, throughput, signal time (min, median, p95, max), and the size of the scans.

`docker compose logs -f app` shows one line per signal, plus any Hikari warnings and `OutOfMemoryError`.

### Notes

- `kie-addons-springboot-persistence-jdbc` is not a transitive dependency of `jbpm-with-drools-spring-boot-starter` in 9.4.2, so the `pom.xml` declares it explicitly.
- `kogito-maven-plugin` needs an explicit `generateModel` execution. Without it the application fails at startup (`ConfigBean` missing).
