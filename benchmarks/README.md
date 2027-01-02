# JAX-RS client performance

The Java and Scala clients bind JAX-RS methods directly to Dialogue. This change removes the
Feign 8 compatibility layer. See the [migration guide](../readme.md#migrating-from-feign) for
changes to raw responses, exception handling and the public adapters.

## Removing the last Feign dependency

The upstream baseline is `develop` at `6dea5825`. The [parent draft](https://github.com/palantir/conjure-java-runtime/pull/3787)
at `0c7af988` uses Netflix Feign core 8.18.0 for public adapters, raw Feign responses and exceptions.
The [second draft](https://github.com/palantir/conjure-java-runtime/pull/3788) uses the same direct
binder without either Feign distribution. All three revisions ran the same benchmark from `accd13e9`.

Each revision ran the same JMH 1.37 benchmarks on Corretto 21 and 25. Four workers shared a client
except in the creation benchmark, which binds a three-method interface to an existing channel.
HTTP GET includes the HC5 client and the loopback Undertow server. The other calls run in process
and include URL rendering. Runs used CPUs 8–15, two forks, G1, a fixed 512 MiB heap and five 600 ms
intervals each for warmup and measurement. Throughput shows the mean and the half-width of the
99.9% confidence interval. B/op is the GC profiler's normalized allocation. Ratios compare means.

| JDK | Workload | develop ops/s | #3787 ops/s | #3788 ops/s | develop B/op | #3787 B/op | #3788 B/op | vs develop | vs #3787 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 21 | Create client | 77,777 ± 1,543 | 118,850 ± 40,089 | 205,303 ± 3,152 | 68,744 | 24,560 | 24,540 | 2.64× | 1.73× |
| 21 | GET 204 | 1,604,256 ± 161,379 | 8,646,562 ± 119,224 | 6,779,489 ± 1,513,201 | 6,088 | 1,504 | 1,520 | 4.23× | 0.78× |
| 21 | GET JSON | 544,248 ± 26,675 | 1,380,431 ± 605,404 | 2,128,770 ± 89,652 | 16,364 | 4,532 | 4,496 | 3.91× | 1.54× |
| 21 | POST JSON | 631,290 ± 301,527 | 3,651,336 ± 68,952 | 3,234,953 ± 536,818 | 11,705 | 3,064 | 2,940 | 5.12× | 0.89× |
| 21 | HTTP GET | 36,276 ± 3,489 | 42,337 ± 10,121 | 46,006 ± 7,639 | 29,567 | 15,107 | 15,165 | 1.27× | 1.09× |
| 25 | Create client | 193,621 ± 2,024 | 254,239 ± 30,400 | 268,184 ± 6,633 | 36,584 | 19,096 | 19,580 | 1.39× | 1.05× |
| 25 | GET 204 | 1,872,563 ± 38,115 | 8,427,878 ± 974,108 | 8,761,300 ± 163,232 | 5,728 | 1,432 | 1,448 | 4.68× | 1.04× |
| 25 | GET JSON | 582,792 ± 11,653 | 1,862,094 ± 457,600 | 2,153,453 ± 106,395 | 14,796 | 4,408 | 4,436 | 3.70× | 1.16× |
| 25 | POST JSON | 884,925 ± 68,007 | 2,618,947 ± 1,275,260 | 4,157,216 ± 73,870 | 11,376 | 2,604 | 2,576 | 4.70× | 1.59× |
| 25 | HTTP GET | 39,045 ± 7,060 | 50,658 ± 1,621 | 44,899 ± 10,921 | 28,736 | 15,050 | 15,022 | 1.15× | 0.89× |

Against upstream, in-process request throughput rose 3.70–5.12×. Loopback HTTP GET allocated
48–49% less per request. Mean HTTP throughput rose 27% on JDK 21 and 15% on JDK 25, but the HTTP
confidence intervals overlap with both upstream and #3787 on each JDK. The shared host and builds
on separate CPUs contributed to run-to-run variation. These measurements do not establish a
tenfold gain in production or a consistent throughput gain from removing the compatibility layer.

The Java client JAR and required Feign JARs together total about 181 kB on upstream, 195 kB
on #3787 and 51 kB here. These sizes exclude shared dependencies such as Dialogue and Jackson.
Both direct clients avoid creating and reparsing a URL for every call. The parser and typed codecs
are the same in both drafts. A separate comparison matched 3,001 rendered requests to upstream
with each annotation API alone and both together on both JDKs.

## Earlier comparison of Feign execution and direct Dialogue

These measurements cover the three earlier implementations. In the following tables, Direct means
revision `5c8bdff7`, which still used OpenFeign for contract parsing.

| Implementation | What it does | Trade-off |
| --- | --- | --- |
| Netflix Feign 8.18.0 | Builds a URL, then splits and decodes it for Dialogue. Adapts responses back into Feign. | Existing wire behavior, unsupported dependencies and repeated work per request. |
| OpenFeign 13.20 | Retains the Feign invocation and template pipeline. Adapts empty collections, empty headers and percent escapes. | Smaller change to execution, but more allocations and lower in-process throughput than the baseline. |
| Direct Dialogue | Reads OpenFeign metadata once. Binds a channel, parameter writers and typed Jackson readers and writers per method. | Maintains more binding code here. Keeps OpenFeign core for public types, raw responses and codec compatibility. |

Each call has its own request and mutable attachments. Dialogue handles transport policy, retries and tracing.
The caller decodes the response so a completion thread need not block on body reads.
Parameter processing scales with the supplied values and their lengths. The client avoids constructing
and parsing an intermediate URL. It still buffers repeatable request bodies and typed binary streams.

A JFR sample of the first direct POST implementation traced the largest allocation to the 8 KiB
`InputStreamReader` buffer in Jackson. For a declared length up to 8 KiB, the client reads at most
one byte beyond it before choosing a byte-array parser. If more data arrives, the client replays the
prefix and streams the rest. Unknown and larger lengths use the stream parser. This reduced JDK 25
local POST allocation from 11,020 to 2,940 B/op.

### Throughput and allocation

The baseline is `origin/develop` at `6dea5825`. Use `4180f468` to run the same production code with the
benchmark harness, `e96b2ccb` for OpenFeign execution and `5c8bdff7` for direct Dialogue.
All use the same JMH 1.37 benchmark and a shared client with four workers. The runs used Corretto 21.0.13.1
and 25.0.5.1 on a shared AMD EPYC 7R13 host, CPUs 8–15, G1, a 512 MiB fixed heap and two JVM forks.
Each fork ran five 600 ms warmups and five 600 ms measurements. Throughput shows the mean and JMH's 99.9%
confidence interval half-width. B/op is the GC profiler's normalized allocation. Ratios use the means.

- GET 204 calls a fixed path with an empty response.
- GET JSON sends a path value containing a slash, three query values and a header, then reads a JSON list.
- POST JSON serializes a list, writes the request body and decodes the echoed bytes.
- HTTP GET runs the same GET over loopback with a single-URI Dialogue HC5 channel and Undertow.
  It includes client and server allocations. The other cases use Dialogue URL rendering in process.

| JDK | Call | Netflix ops/s | OpenFeign ops/s | Direct ops/s | Netflix B/op | OpenFeign B/op | Direct B/op | Direct / Netflix |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 21 | GET 204 | 1,170,334 ± 363,101 | 1,015,400 ± 62,381 | 6,715,194 ± 1,058,324 | 6,056 | 11,252 | 1,536 | 5.74× |
| 21 | GET JSON | 532,677 ± 79,662 | 221,462 ± 4,059 | 1,300,583 ± 511,904 | 16,372 | 49,352 | 4,452 | 2.44× |
| 21 | POST JSON | 497,396 ± 164,836 | 350,595 ± 16,033 | 3,500,081 ± 228,558 | 11,728 | 36,596 | 3,044 | 7.04× |
| 21 | HTTP GET | 20,539 ± 22,654 | 32,880 ± 1,994 | 29,129 ± 18,245 | 29,811 | 60,856 | 15,103 | 1.42× |
| 25 | GET 204 | 1,871,019 ± 20,056 | 953,924 ± 69,821 | 7,993,089 ± 965,570 | 5,744 | 11,000 | 1,448 | 4.27× |
| 25 | GET JSON | 546,527 ± 19,763 | 225,439 ± 14,989 | 1,572,189 ± 583,197 | 15,948 | 47,344 | 4,456 | 2.88× |
| 25 | POST JSON | 928,783 ± 15,214 | 382,133 ± 36,571 | 3,934,025 ± 306,829 | 11,396 | 36,636 | 2,940 | 4.24× |
| 25 | HTTP GET | 40,234 ± 1,706 | 20,683 ± 13,391 | 37,325 ± 7,937 | 28,844 | 58,861 | 15,148 | 0.93× |

The host was shared and experienced CPU throttling. This affected throughput more than B/op.
The first HTTP intervals for Netflix and direct Dialogue overlap on both JDKs. On JDK 25, the direct
HTTP mean fell by 7% in that run while allocation fell by 47%. Treat the large JDK 21 POST ratio
cautiously because the baseline varied substantially. These tests do not model remote links, TLS,
retries or production queues.

### Repeat HTTP measurements

A second run used five one-second warmups and five one-second measurements per fork.
The worker count, forks, heap and GC profiler stayed the same.

| JDK | Implementation | HTTP GET (ops/s) | Allocation (B/op) |
| --- | --- | ---: | ---: |
| 21 | Netflix | 35,579 ± 2,491 | 29,511 |
| 21 | OpenFeign | 32,016 ± 1,829 | 61,391 |
| 21 | Direct | 47,646 ± 1,728 | 15,097 |
| 25 | Netflix | 29,660 ± 11,445 | 28,878 |
| 25 | OpenFeign | 33,136 ± 3,407 | 59,083 |
| 25 | Direct | 36,407 ± 17,022 | 15,100 |

Direct throughput was 34% higher than Netflix on JDK 21 in the second run. The JDK 25 intervals
still overlap and the ordering changed between runs. The repeatable gain across JDKs was lower
allocation, down 47–49% per HTTP request. Measure throughput on a dedicated host under realistic
service load before using these results for capacity planning.

A separate JDK 25 run sampled latency with the same one-second intervals and no GC profiler.
These percentiles describe the local HTTP server and client together.

| JDK 25 HTTP GET | p50 (µs) | p99 (µs) |
| --- | ---: | ---: |
| Netflix | 113.4 | 255.5 |
| OpenFeign | 114.7 | 205.3 |
| Direct | 80.0 | 150.8 |

### Compatibility at `5c8bdff7`

- Revision `5c8bdff7` requires OpenFeign core 13.20 as its only provider of `feign.*`.
- A separate differential run matched 3,001 requests against Netflix Feign on each JDK. It covered both
  annotation namespaces, encoded path segments, mixed path templates, repeated query values, optional
  parameters and form data. The client verifier and integration tests cover additional payloads and failures.
- Separate arguments with the same query name now each contribute their own value. The old client repeated
  the last argument. Null header arguments no longer emit unresolved placeholders. An omitted dynamic
  content type defaults to JSON. Existing empty optional header behavior is preserved.
- Raw Feign responses retain status and headers. Callers must close them. The direct client bounds its
  initial read even if a custom channel understates the length. This regression test fails on both
  Feign execution paths. OpenFeign requires request metadata, so the adapter supplies the HTTP method
  and path template without argument values.

## Reproduce

Run from the repository root at each revision. For the current comparison, apply the benchmark-only changes from
`4180f468` and `accd13e9` in order to the upstream baseline. For the OpenFeign metadata variant, `accd13e9` already has the same
production code as `5c8bdff7`. Select the benchmark JVM with `-jvm /path/to/bin/java`
in the JMH arguments. Use the same CPU set, JVM and host conditions for each option.

```sh
./gradlew checkJmh
./gradlew :benchmarks:jmh --args='JaxRsClientBenchmark -t 4 -f 2 -wi 5 -w 600ms -i 5 -r 600ms -prof gc -foe true -jvmArgsAppend "-Xms512m -Xmx512m"'
```

For the HTTP repeat, use `JaxRsClientBenchmark.httpGet`, `-w 1s` and `-r 1s`. For latency, replace
`-prof gc` with `-bm sample -tu us` in that command. The comparison used IPv4 loopback and passed
`--add-opens=java.base/java.lang.invoke=ALL-UNNAMED` and `--add-opens=java.base/java.net=ALL-UNNAMED`
to all benchmark JVMs for the Netflix baseline. The current client runs without these flags.
