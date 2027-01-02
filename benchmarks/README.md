# JAX-RS client performance

The client reads JAX-RS annotations at creation time and binds each method to a Dialogue channel.
It passes values to Dialogue for URL encoding and uses the configured Jackson mappers directly.
The public Feign 8 adapters still work. Calls use Feign types only for legacy raw responses and
exceptions. See [Feign 8 compatibility](../readme.md#feign-8-compatibility).

## Direct binding with Feign 8 compatibility

The baseline is `develop` at `6dea5825`. The earlier OpenFeign metadata run used `5c8bdff7`, which already
called Dialogue directly but parsed contracts and used fallback codecs through OpenFeign 13.20.
The Feign 8 compatibility column uses the direct annotation parser and codecs at `0c7af988`.
Neither direct client uses the Feign invocation or retry loop.

Each revision ran the same JMH 1.37 benchmarks on Corretto 21 and 25. Four workers shared a client
except in the creation benchmark, which binds a three-method interface to an existing channel.
HTTP GET includes the HC5 client and the loopback Undertow server. The other calls run in process
and include URL rendering. Runs used CPUs 8–15, two forks, G1, a fixed 512 MiB heap and five 600 ms
intervals each for warmup and measurement. Throughput shows the mean and the half-width of the
99.9% confidence interval. B/op is the GC profiler's normalized allocation. Ratios compare means.

| JDK | Workload | develop ops/s | OpenFeign metadata ops/s | Feign 8 compatibility ops/s | develop B/op | OpenFeign metadata B/op | Feign 8 compatibility B/op | vs develop | vs OpenFeign metadata |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 21 | Create client | 77,777 ± 1,543 | 79,213 ± 6,876 | 118,850 ± 40,089 | 68,744 | 66,632 | 24,560 | 1.53× | 1.50× |
| 21 | GET 204 | 1,604,256 ± 161,379 | 8,235,706 ± 420,687 | 8,646,562 ± 119,224 | 6,088 | 1,524 | 1,504 | 5.39× | 1.05× |
| 21 | GET JSON | 544,248 ± 26,675 | 2,104,877 ± 74,627 | 1,380,431 ± 605,404 | 16,364 | 4,460 | 4,532 | 2.54× | 0.66× |
| 21 | POST JSON | 631,290 ± 301,527 | 3,815,713 ± 177,482 | 3,651,336 ± 68,952 | 11,705 | 3,028 | 3,064 | 5.78× | 0.96× |
| 21 | HTTP GET | 36,276 ± 3,489 | 46,692 ± 1,350 | 42,337 ± 10,121 | 29,567 | 15,139 | 15,107 | 1.17× | 0.91× |
| 25 | Create client | 193,621 ± 2,024 | 92,378 ± 2,214 | 254,239 ± 30,400 | 36,584 | 60,044 | 19,096 | 1.31× | 2.75× |
| 25 | GET 204 | 1,872,563 ± 38,115 | 6,912,927 ± 1,209,307 | 8,427,878 ± 974,108 | 5,728 | 1,540 | 1,432 | 4.50× | 1.22× |
| 25 | GET JSON | 582,792 ± 11,653 | 2,292,204 ± 138,547 | 1,862,094 ± 457,600 | 14,796 | 4,412 | 4,408 | 3.20× | 0.81× |
| 25 | POST JSON | 884,925 ± 68,007 | 2,531,623 ± 720,510 | 2,618,947 ± 1,275,260 | 11,376 | 2,696 | 2,604 | 2.96× | 1.03× |
| 25 | HTTP GET | 39,045 ± 7,060 | 36,533 ± 14,577 | 50,658 ± 1,621 | 28,736 | 15,022 | 15,050 | 1.30× | 1.39× |

The direct client processed 2.54–5.78× as many in-process requests per second as upstream.
Mean loopback HTTP throughput rose 17% on JDK 21 and 30% on JDK 25. The JDK 21 HTTP intervals
overlap. HTTP allocation fell 48–49%. These runs do not establish a tenfold production gain.

Compared with the earlier OpenFeign metadata run, client creation allocated 63–68% less.
The direct client had a lower mean for JSON GET on both JDKs. The shared host introduces
substantial uncertainty, especially for JDK 21 JSON GET and JDK 25 JSON POST. Some builds ran
on separate CPUs during measurement. The benchmarks exclude TLS, packet loss, remote latency
and failover.

Both direct variants avoid creating and reparsing a URL on every request. Maintaining the JAX-RS
parser and codecs here adds compatibility work. The new parser handles regex quantifiers and rejects
ambiguous parameter bindings before the first call. Fixed query values are bound once.
Only methods with a URI argument also need to decode a path prefix at request time.
A separate comparison checked 3,001 generated requests with each annotation API alone and both
together. Tests cover error mapping, response ownership, concurrent calls and incorrectly declared
content lengths.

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
