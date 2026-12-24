# toyokumo-commons

[![cljdoc badge](https://cljdoc.org/badge/toyokumo/toyokumo-commons)](https://cljdoc.org/d/toyokumo/toyokumo-commons/CURRENT)
[![Clojars Project](https://img.shields.io/clojars/v/toyokumo/toyokumo-commons.svg)](https://clojars.org/toyokumo/toyokumo-commons)

Utility functions that are used in multiple products of Toyokumo, Inc.

It is made for our own products first. The version is still 0.x, and a
release can contain breaking changes; they are marked in the
[CHANGELOG](CHANGELOG.md).

## Installation

Use the version shown in the Clojars badge above.

```clojure
;; deps.edn
toyokumo/toyokumo-commons {:mvn/version "x.y.z"}

;; project.clj
[toyokumo/toyokumo-commons "x.y.z"]
```

Some namespaces need a library which is not added to your project
transitively. Add it yourself when you use them:

| Namespace | Library |
|-----------|---------|
| `toyokumo.commons.db.postgresql`, `toyokumo.commons.db.extension.postgresql` | `org.postgresql/postgresql` |
| `toyokumo.commons.experimental.graphql.lacinia` | `com.walmartlabs/lacinia` |
| `toyokumo.commons.experimental.ring.middleware.superlifter` | `superlifter/superlifter` |
| `toyokumo.commons.experimental.firebase.admin-sdk` | `com.google.firebase/firebase-admin` |

## What's inside

Components for [Stuart Sierra's component](https://github.com/stuartsierra/component).
`db.hikari-cp`, `valkey.glide` and `redis.carmine` implement
`toyokumo.commons.health/HealthCheck`.

| Namespace | Description |
|-----------|-------------|
| `toyokumo.commons.db.hikari-cp` | Connection pool with HikariCP |
| `toyokumo.commons.server.jetty9` | Jetty 9 server with graceful shutdown |
| `toyokumo.commons.valkey.glide` | Valkey client on top of the Valkey GLIDE Java SDK ([guide](doc/valkey-glide.md)) |
| `toyokumo.commons.redis.carmine` | Redis client with carmine (legacy; use `valkey.glide` for new code) |
| `toyokumo.commons.email.send-grid` | Sending emails and managing bounces with SendGrid |

Functions:

| Namespace | Description |
|-----------|-------------|
| `toyokumo.commons.db` | `fetch` / `execute` / transactions on top of next.jdbc, with kebab-case keys |
| `toyokumo.commons.db.postgresql` | PostgreSQL helpers such as `copy-in` ([guide](doc/postgresql.md)) |
| `toyokumo.commons.ring.response` | Ring responses: status codes, attachments, flash messages |
| `toyokumo.commons.ring.middleware.health` | Health check endpoint for `HealthCheck` components |
| `toyokumo.commons.ring.middleware.trailing-slash` | Removing the trailing slash of the request URI |
| `toyokumo.commons.valkey.glide.ring.session` | Ring session store backed by Valkey |
| `toyokumo.commons.csv`, `json`, `transit`, `url`, `io` | Encoding and decoding |
| `toyokumo.commons.graceful-shutdown` | Waiting for a while on SIGTERM before the shutdown goes on |
| `toyokumo.commons.core`, `util` | Small helpers for Clojure and ClojureScript |

Namespaces under `toyokumo.commons.experimental` (GraphQL with lacinia,
superlifter, Firebase Admin SDK) may change more than the others.

See [cljdoc](https://cljdoc.org/d/toyokumo/toyokumo-commons/CURRENT) for the API.

### Retries of `email.send-grid`

A request which fails without a response, such as a timeout, or with the
status 429, 500, 502, 503 or 504 is retried up to `:max-retry` times (default
3). It waits for `:retry-wait` before each retry, or after 429 until the time
SendGrid gives in `X-RateLimit-Reset`.

- When the retries are used up, the last response or exception is returned.
  Check it with `toyokumo.commons.email/success?`, and send the email again
  later if it must be delivered.
- `email` blocks until then: up to about 3 minutes with the default options
  when every request times out. Use `email-async`, or lower `:max-retry` or
  `:socket-timeout`, where that is too long.
- Set `:rate-limit` (emails per second, no limit by default) when you send many
  emails at once, so that you do not reach the limit of SendGrid. It applies to
  one component, so divide the limit by the number of your processes.

## Development

```sh
make docker-up   # start PostgreSQL and Valkey for the tests
make test
make lint
```

Add user-facing changes under `## [Unreleased]` in [CHANGELOG.md](CHANGELOG.md).

To release, run the "Tag and Release" workflow on `main` from GitHub Actions.
It deploys to Clojars, creates the tag and the GitHub release, and adds the
version heading to CHANGELOG.md. The version is
`<major>.<minor>.<commit count>`; to bump the major or minor version, change
`:version` in [build.edn](build.edn) before the release.

## License

Copyright 2020-2026 Toyokumo, Inc.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
