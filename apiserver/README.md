# API Server

This is the coherent gateway for the Bob cluster having the REST API, schema checks, health checks for all the services and useful overviews like system status and metrics.

## How does this work

- This is implemented in Clojure/JVM
- Implements a [spec-first](https://www.atlassian.com/blog/technology/spec-first-api-development) REST API with this OpenAPI 3.0+ [schema](/apiserver/src/main/resources/bob/api.yaml)
- Uses [NATS](https://nats.io/) JetStream for the work queues, event streams and cluster state

## Configuration

[Aero](https://github.com/juxt/aero) is used and therefore several variables can be set by specifying them as environment variables. Possible variables are:

| Environment variables         | defaults                  |
| ----------------------------- | ------------------------- |
| BOB_STORAGE_URLS              | nats://localhost:4222     |
| BOB_STORAGE_MAX_HISTORY       | 64                        |
| BOB_QUEUE_URL                 | nats://localhost:4222     |
| BOB_COMMS_TIMEOUT             | 10000                     |
| BOB_API_HOST                  | 0.0.0.0                   |
| BOB_API_PORT                  | 7777                      |
| BOB_HEALTH_CHECK_FREQ         | 10000                     |
| BOB_STALE_CUTOFF_FACTOR      | 3                         |
| BOB_CONNECTION_RETRY_ATTEMPTS | 10                        |
| BOB_CONNECTION_RETRY_DELAY    | 2000                      |
| BOB_STREAM_NAME               | bob_broadcast             |
| BOB_STREAM_SUBJECT            | bob.events                |
| BOB_STREAM_URL                | nats://localhost:4222     |
| BOB_STREAM_RETENTION_DAYS     | 7                         |

## Building and Running

### Requirements, min versions, latest recommended.

- JDK 19+
- NATS 2+ with JetStream enabled
- Clojure [tools.deps](https://clojure.org/guides/getting_started)
- [Babashka](https://github.com/babashka/babashka#installation)
- A bob logger like [logger-local](https://github.com/bob-cd/logger-local)
- (Optional) A bob artifact store like [artifact-local](https://github.com/bob-cd/artifact-local)

### Ways of connecting APIServer to the cluster

- To build an uberjar run `bb compile` to obtain an `apiserver.jar`. Running `java --enable-preview -jar apiserver.jar` should connect to it.
- To run directly without building a JAR, run `clojure -J--enable-preview -M -m apiserver.main` from this dir.

## Setting up the dev environment with the REPL

- This uses [Integrant](https://github.com/weavejester/integrant) to manage state across the app.
- When loaded into the editor/REPL, find the `reset` fn in this [namespace](/apiserver/src/apiserver/system.clj). Eval this when there is change to reload the state cleanly.

### Running integration tests

Run `bb test` from this dir. (needs docker)
