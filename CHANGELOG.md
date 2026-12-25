# Change Log

## [Unreleased]

## 0.6.342

### Added
- `toyokumo.commons.email.send-grid/new-send-grid`: `:stop-timeout`, the
  milliseconds for which `component/stop` waits for the requests.

### Changed
- **Possibly breaking**: `toyokumo.commons.email.send-grid`: `component/stop`
  waits for up to 10 seconds by default. It was `:connection-timeout` +
  `:socket-timeout` (40 seconds by default) before, which is longer than many
  platforms wait before they kill the process.
  - A request which needs longer fails, although SendGrid may have accepted
    it. Set `:stop-timeout` to 40000 to wait as long as before.
  - The limit no longer follows `:connection-timeout` and `:socket-timeout`.

### Fixed
- `toyokumo.commons.email.send-grid`: `component/stop` did not wait for the
  emails which had just been sent, or which waited for a retry or
  `:rate-limit`, so they failed. It now waits for them too, so it may take
  longer than before, for up to `:stop-timeout`. Stop sending emails before
  you call it: while new ones keep coming, it waits for the whole
  `:stop-timeout`.

## 0.6.339

### Added
- `toyokumo.commons.graceful-shutdown/shutting-down?`, which returns true after
  the shutdown of the JVM has started. Check it before starting the next piece
  of work in a loop.

### Changed
- **Possibly breaking**: `toyokumo.commons.email.send-grid`: a response with
  the status 429 is retried up to `:max-retry` times, as the other failures
  are. It was retried forever before, whatever `:max-retry` was, so callers
  were blocked and emails piled up in memory while SendGrid kept returning
  429. The 429 response is now returned when the retries are used up. If you
  set `:max-retry` to 0, 429 is not retried any more.
- **Possibly breaking**: `toyokumo.commons.email.send-grid/new-send-grid`: the
  default of `:max-retry` is 3 instead of 0. Set `:max-retry` to 0 to turn off
  the retries.
  - A temporary failure, such as a timeout or the status 503, no longer loses
    the email by default.
  - A synchronous call may block longer: up to about 3 minutes instead of
    40 seconds with the default options when every request times out.
  - The same email may be delivered twice if SendGrid accepted it but the
    response did not arrive, such as on a timeout.
- **Possibly breaking**: `toyokumo.commons.graceful-shutdown/with-graceful-shutdown`:
  the body is also executed after the shutdown has started. It threw
  `IllegalStateException` without executing the body before, so a request which
  was still being processed could fail. If a loop relied on the exception to
  stop, check `shutting-down?` instead.
- `toyokumo.commons.graceful-shutdown/with-graceful-shutdown`: all bodies share
  one shutdown hook. Before, a thread was started for every running body when
  the JVM shut down.
- `toyokumo.commons.json`: `json-encode` and `json-decode` with the default
  `*mapper*` are about 10 times faster when the same keys appear again, because
  the converted keys are cached. The results are unchanged. The cache has a
  limit, so keys from outside can not fill the memory. A mapper of your own is
  not affected.
- `toyokumo.commons.db`: `fetch`, `fetch-one`, `execute` and `execute-one` do not
  copy every row any more, so fetching many rows is faster.
- `toyokumo.commons.csv`: `read-all` needs less memory, because it does not hold
  all records of the parser at once any more. It is also faster.

### Fixed
- `toyokumo.commons.email.send-grid`: `component/stop` closed the connections
  of running requests, so the emails sent during a shutdown failed, although
  SendGrid may have accepted them. It now waits for the requests which are
  running or wait for a connection, for up to `:connection-timeout` +
  `:socket-timeout` (40 seconds by default).
- `toyokumo.commons.db`: `fetch`, `fetch-one`, `execute` and `execute-one`
  return the rows made by a custom `:builder-fn` as they are. Records were
  turned into maps before, and arrays threw an exception.

## 0.5.317

### Changed
- `toyokumo.commons.email.send-grid`: requests are sent with blocking I/O on
  `clojure.core.async/io-thread` instead of the asynchronous client of
  clj-http. The functions, their arguments and their return values are
  unchanged, but the following differs.
  - Java 21 or later is recommended. A request runs on a virtual thread there.
    On older versions every running request uses a platform thread, also while
    it waits for `:rate-limit`, a retry or a connection of the pool.
  - The connection pool no longer owns threads. A `SendGrid` component which
    is not stopped does not keep the JVM from exiting any more. Still call
    `component/stop` to close its connections.
  - `:socket-timeout` is accurate. A request could take a few seconds longer to fail.
  - A request on a stopped component returns an exception.
  - A response whose status is 400 or above has an extra key `:type`, which
    clj-http adds.
  - A response with a malformed JSON body is returned with the body as a string.
    `nil` was returned instead of the response before.
- **Possibly breaking**: `toyokumo.commons.email.send-grid`: `:max-retry` also
  applies to a response with the status 500, 502, 503 or 504. Only a request
  which failed without a response, such as a timeout, was retried before. The
  last response is returned when the retries are used up. The default of
  `:max-retry` is 0, so nothing changes unless you set it.
  - The same email may be delivered twice, as with the retry of a timeout.
    SendGrid does not document whether it may have accepted the email of a
    request which it answered with these statuses.

### Removed
- `toyokumo.commons.email.send-grid/new-send-grid`: `:io-thread-count` is
  ignored, because there are no I/O dispatch threads any more.

### Fixed
- `toyokumo.commons.email.send-grid`: a request which failed without a
  response waited for `:retry-wait` even when it was not retried any more. The
  exception was returned 1 second late with the default options. It now waits
  only before a retry.

## 0.5.305

### Security
- `toyokumo.commons.valkey.glide.ring.session/glide-store` used the session
  key from the cookie as a Valkey key as it was. A client could send any key
  name in the cookie, so that the store read the key as its session,
  overwrote it with session data and a TTL, or deleted it. The store now only
  uses keys of the form `<key-prefix>:<lowercase UUID>`, which is the form of
  the keys it generates. A key of any other form is read as no session, and
  writing to it generates a new key.
- `glide-store`: a request that read a session before it was deleted (e.g. on
  logout) or expired could write the session back and restore it. Writing to
  an existing session key now uses `SET ... XX`, so a session that no longer
  exists is not written. carmine 3.8.1 fixes the same two issues in
  `taoensso.carmine.ring/carmine-store`.
- **Possibly breaking**: if you pass session keys of your own form to
  `write-session`, they are no longer used. If you migrated sessions from
  `carmine-store`, use the same `:key-prefix` as carmine did (carmine's
  default is `"carmine:session"`); sessions under another prefix are read as
  no session.

### Changed
- Bump dependencies: `com.taoensso/carmine` 3.8.1, `com.taoensso/nippy`
  3.10.1, `hikari-cp/hikari-cp` 4.1.1, `info.sunng/ring-jetty9-adapter`
  0.40.8 (Jetty 12.1.16), `io.valkey/valkey-glide` 2.7.0.
- carmine 3.8.1 fixes two security issues in carmine's own Ring session store
  (`taoensso.carmine.ring/carmine-store`). This library does not use it, but
  if your project does, this bump brings in the fix.

## 0.5.300

### Fixed
- The API documentation on cljdoc was not generated, because cljdoc could not
  load the namespaces which need the PostgreSQL driver, lacinia, superlifter
  or the Firebase Admin SDK. pom.xml now lists them as optional dependencies.
  They are still not added to your project transitively.

## 0.5.295

### Changed
- `toyokumo.commons.email.send-grid`: a started `SendGrid` component now keeps
  a connection pool and a HTTP client which are shared by every request.
  Before this change every request created its own connection manager and
  I/O threads, sent `Connection: close`, and paid for a TCP + TLS handshake.
- **Possibly breaking**: the pool owns non-daemon threads. Call
  `component/stop` on the component, otherwise the JVM does not exit.
- **Possibly breaking**: the number of simultaneous connections is limited by
  `:max-connections` (default 200). A request over the limit waits until a
  connection is released instead of opening a new one. SendGrid speaks
  HTTP/1.1, so one connection carries one request at a time; raise the limit
  when you send more than about `max-connections / response time in seconds`
  emails per second.
- **Possibly breaking**: requests now time out. `:connection-timeout` defaults
  to 10000 msec and `:socket-timeout` to 30000 msec; there was no timeout
  before. A timed out request is returned as a `Throwable`, as other
  connection errors are.

- `toyokumo.commons.db.postgresql/copy-in` with a sequence of rows writes the
  rows into `COPY` as it reads them. Before this change it built the whole
  CSV in memory first, twice. Copying 1,000,000 rows of about 110 characters
  needed a heap of about 1 GB, and now runs in 64 MB when the rows are not
  held elsewhere.
- **Possibly breaking**: the connection is in the middle of `COPY` while the
  rows are read. A lazy sequence of rows can not run a query on the same
  connection while it is realized by `copy-in`. Realize it first, for example
  with `vec`.

### Added
- `toyokumo.commons.email.send-grid/new-send-grid` accepts `:max-connections`,
  `:connection-ttl`, `:idle-timeout`, `:io-thread-count`,
  `:connection-timeout` and `:socket-timeout`.

### Fixed
- `toyokumo.commons.email.send-grid`: a `429 Too Many Requests` response
  without a usable `X-RateLimit-Reset` header (missing, not a number, or in
  the past) was retried immediately, so requests were sent without a break
  while SendGrid kept returning 429. It now waits for `:retry-wait` before the
  retry. A header which is not a number no longer makes the request return
  `nil`.
- `toyokumo.commons.db.extension.postgresql/read-json`: reading a `json` or
  `jsonb` value which is not an object or an array threw an exception
  (`NullPointerException` for the JSON `null`, `ClassCastException` for a
  string, a number or a boolean). They are now returned as they are.
- `toyokumo.commons.transit` (Clojure): `transit-encode` and `transit-decode`
  converted between bytes and `String` with the default charset of the JVM,
  so non-ASCII characters were broken where it is not UTF-8 (for example
  Java 17 or older without a UTF-8 locale). They now always use UTF-8.
- `toyokumo.commons.db.postgresql/copy-in`: it threw `ClassCastException`
  unless the connection came from HikariCP. It now works with any datasource
  or `java.sql.Connection` which wraps a PostgreSQL connection.
- The health checks of `HikariCP` and `Carmine`, and
  `toyokumo.commons.ring.middleware.health/wrap-health-check` passed the
  exception to `clojure.tools.logging` as a part of the message. It is now
  passed as the throwable, so the logging backend gets the exception itself.
- `toyokumo.commons.db/with-db-transaction` did not start a transaction when
  it was given a `java.sql.Connection` which was not in a transaction: every
  statement was committed on its own, an exception did not roll anything
  back, and the options were ignored. It now starts a transaction on a
  connection which is in auto-commit mode. A connection whose auto-commit is
  turned off is still regarded as being in a transaction, as before.
- `toyokumo.commons.email.send-grid`: an email which waited for `:rate-limit`
  blocked a thread of core.async by `Thread/sleep`, one thread per waiting
  email. The wait is now done without blocking a thread. The rate itself does
  not change.
- `toyokumo.commons.experimental.firebase.admin-sdk`: `component/start` on a
  started `FirebaseAdmin` threw `IllegalStateException` because the default
  `FirebaseApp` already existed. It now returns the component as it is.

## 0.4.262

### Security
- Bump `com.taoensso/nippy` to 3.10.0 and `com.taoensso/carmine` to 3.8.0,
  which fix [GHSA-3j76-gphv-mwch](https://github.com/taoensso/nippy/security/advisories/GHSA-3j76-gphv-mwch)
  and [GHSA-r257-vm5v-7wqc](https://github.com/taoensso/nippy/security/advisories/GHSA-r257-vm5v-7wqc):
  thawing bytes that an untrusted party can supply or modify could run
  arbitrary code. `toyokumo.commons.valkey.glide` (both codecs, and the Ring
  session store on top of them) and `toyokumo.commons.redis.carmine` thaw
  values read from Valkey/Redis with nippy. If your project pins
  `com.taoensso/nippy` or `com.taoensso/carmine` itself, bump the pin as well.

### Changed
- **Possibly breaking**: with nippy 3.10.0, a stored exception (or other Java
  `Serializable` object) that contains a class outside nippy's thaw allowlist
  is no longer thawed. Reading such a value returns a
  `{:nippy/unthawable {...}}` quarantine map in place of the object, e.g. an
  `ex-info` whose cause is a library exception or whose ex-data holds a
  `java.io.File`. Ordinary Clojure data, and exceptions made only of
  `java.*` / `clojure.lang.*` exceptions and ordinary data, are read as
  before. See the
  [nippy 3.10.0 release notes](https://github.com/taoensso/nippy/releases/tag/v3.10.0)
  for how to allow additional classes.
- **Possibly breaking**: carmine 3.6.0 (included in the bump from 3.5.0 to
  3.8.0) makes connection setup fail on AUTH/SELECT errors that were silently
  ignored before, and changes Pub/Sub listener and message queue worker
  behaviour. See the
  [carmine changelog](https://github.com/taoensso/carmine/blob/v3.8.0/CHANGELOG.md).
- Bump dependencies: `org.clojure/clojure` 1.12.8,
  `com.cognitect/transit-clj` 1.2.372, `commons-codec/commons-codec` 1.23.0,
  `ring/ring-core` 1.15.6, `info.sunng/ring-jetty9-adapter` 0.40.7,
  `com.github.seancorfield/next.jdbc` 1.4.72, `metosin/jsonista` 1.0.2,
  `io.valkey/valkey-glide` 2.6.0, `org.clojure/tools.logging` 1.3.2.

## 0.4.258

### Added
- `toyokumo.commons.experimental.firebase.admin-sdk/FirebaseAdmin` accepts
  the service account key as a JSON string via `:service-account-key`, for
  environments that provide the key through an environment variable or a
  secret store rather than a file. A non-blank `:service-account-key` takes
  precedence over `:service-account-key-path`; one of the two is required.

## 0.4.254
### Changed
- Bump dependencies.

## 0.4.247

### Added
- Add set commands to `toyokumo.commons.valkey.glide`: `sadd`, `srem` (both
  variadic) and `sscan` (a single SSCAN iteration taking a cursor and
  returning the next one with that page's members, so a scan can be paged and
  resumed by the caller; optional COUNT and MATCH).
  See `doc/valkey-glide.md`.

## 0.4.240

### Added
- Add `toyokumo.commons.valkey.glide/getdel`: returns the value of a key and
  deletes it in one command.

## 0.4.234

### Added
- Add `toyokumo.commons.valkey.glide`: a Valkey client on top of the Valkey
  GLIDE Java SDK, supporting standalone and cluster mode (e.g. ElastiCache
  Serverless). Provides a `Glide` component (Lifecycle + HealthCheck), basic
  commands, pluggable codecs (`default` and `carmine-compat` for migrating
  from carmine), public low-level building blocks for defining additional
  commands in application code, and a glide-backed Ring session store
  (`toyokumo.commons.valkey.glide.ring.session/glide-store`).
  See `doc/valkey-glide.md`.
- Add direct dependencies: `io.valkey/valkey-glide`, `com.taoensso/nippy`,
  `ring/ring-core`.

### Changed
- Local/CI test infrastructure now runs `valkey/valkey:8.1-alpine` instead of
  `redis:alpine` (protocol-compatible; existing carmine tests are unaffected).

## 0.4.225

### Added
- `toyokumo.commons.server.jetty9/Jetty9Server` now performs graceful shutdown by
  default: on SIGTERM the server drains in-flight HTTP requests (rejecting new
  requests with 503) before stopping, waiting up to `default-stop-timeout-ms`
  (25s). Pass `:graceful-shutdown {:stop-timeout-ms N}` to override the timeout.
  If an explicit `:configurator` is given, it takes priority and graceful
  shutdown is not applied.

## 0.4.218

### Breaking
- Drop Java 11 support. Supported Java versions are now 17, 21, and 25.

### Changed
- Bump dependencies.

## 0.3.209
### Added
- Add `executors` option to Lacinia component. If you want to set custom executors, you can use this option.

## 0.3.205
### Added
- Add `with-graceful-shutdown` macro.

## 0.3.199
### Breaking
- Add `enable-introspection` option to Lacinia component. If you want to enable introspection, you need to set `enable-introspection` to `true` explicitly.

## 0.3.195
### Changed
- Bump whole dependencies.

## 0.3.182
### Changed
- Updated to use `org.eclipse.angus/angus-mail` instead of `com.sun.mail/jakarta.mail`.
  - Jakarta Mail implementation had been moved to Eclipse Angus.

## 0.3.174
### Changed
- Bumped lacinia to 1.2.

## 0.3.171
### Changed
- Enabled `toyokumo.commons.experimental.firebase.admin-sdk/FirebaseAdmin` to specify `FirebaseOptions$Builder` via the `options-builder` option.

## 0.3.167
### Fixed
- Fixed `toyokumo.commons.ring.response/attachment` to work correctly with Safari.

## 0.3.164
### Changed
- Changed to use build.edn to build and deploy this library.
### Breaking
- Make SendGrid API base URL customizable and remove them from vars.

## 0.3.156
### Changed
- Exclude `slf4j-api` from dependencies.

### Fixed
- Fix `toyokumo.commons.ring.response/attachment` to handle filenames containing spaces correctly.

## 0.3.151
### Breaking
- Remove deprecated codes for PostgreSQL. Use `toyokumo.commons.db.postgresql` and `toyokumo.commons.db.extension.postgresql`

### Fixed
- Fix cljdoc to be able to generate documents correctly.

### Added
- Experimental support for GraphQL.

## 0.3.139
### Added
- Improve and add lint settings
- Add Intellij settings
- Add PostgreSQL specific namespaces

## 0.3.121
### Breaking
- Use deps.edn instead of Leiningen.

### Changed
- Use GitHub actions instead of CircleCI.

## 0.3.0
### Breaking
- JDK 8 support was dropped because updated to Jetty 10.

## 0.2.3
### Changed and breaking
- Bump versions #7, which includes [this breaking change](https://github.com/ptaoussanis/carmine/blob/master/CHANGELOG.md#v300--2020-sep-22).

## 0.2.2
### Added
- Add email quote and unquote util
- Add email protocol and SendGrid implementation

### Fixed
- Fix `qualified-name` to work on cljs

### Changed
- Make transit enable to use from cljs
- Add response types
- Upgrade Jetty9
- Upgrade jakarta mail

## 0.2.1
### Added
- Add `qualified-name`

## 0.2.0
### Added
- Add components such as Jetty9Server, HikariCP and Carmine and functions to use them
- Add ring middlewares such as wrap-health-check and wrap-trailing-slash

### Changed
- Use jsonista for encoding and decoding JSON

## 0.1.5
### Fixed
- Fix `toyokumo.commons.ring.response/attachment` to work on IE

## 0.1.4
### Added
- Add `toyokumo.commons.io/excluding-bom-reader`

## 0.1.3
### Added
- Add session utilities to `toyokumo.commons.ring.response`

## 0.1.2
### Added
- Add `charset` option to `url-encode`, `url-decode` in `toyokumo.commons.url` and `html`, `json` and `csv` in `toyokumo.commons.ring.response`

### Breaking
- Divide `toyokumo.commons.ring.response/csv` into `attachment` and `csv`

## 0.1.1
### Fixed
- Remove schema from a cljc file

## 0.1.0
Initial release.
