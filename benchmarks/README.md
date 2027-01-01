# JAX-RS client performance

The current client reads JAX-RS annotations and binds each method to Dialogue at client creation.
It removes the OpenFeign metadata and codec adapters from [#3787](https://github.com/palantir/conjure-java-runtime/pull/3787).
The Java and Scala factories retain their signatures. See the [migration guide](../readme.md#migrating-from-feign)
for changes to raw responses, exception handling and the public Feign adapters.

## Removing the last Feign dependency

The upstream baseline is `develop` at `6dea5825`. The parent is `5c8bdff7` from #3787, with direct Dialogue
execution and OpenFeign core 13.20. The last column for each metric uses the client without either Feign
distribution. All three revisions ran the benchmark from `accd13e9`. The creation benchmark binds a
three-method interface to an existing channel and runtime. It excludes connection setup and socket I/O.
Each request benchmark reuses one client across four workers.

The runs used JMH 1.37, Corretto 21 and 25, two JVM forks per case, G1, a fixed 512 MiB heap and
five 600 ms intervals each for warmup and measurement. The host was shared. Runs used CPUs 8–15.
Throughput shows the mean and JMH's 99.9% confidence interval half-width. B/op is the GC profiler's
normalized allocation. The two rightmost columns compare mean throughput. HTTP GET includes both
the client and the local Undertow server. The other workloads run in process.

| JDK | Workload | develop ops/s | #3787 ops/s | No Feign ops/s | develop B/op | #3787 B/op | No Feign B/op | vs develop | vs #3787 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 21 | Create client | 78,200 ± 1,380 | 79,213 ± 6,876 | 205,887 ± 2,921 | 68,776 | 66,632 | 24,280 | 2.63× | 2.60× |
| 21 | GET 204 | 1,876,686 ± 43,337 | 8,235,706 ± 420,687 | 8,602,130 ± 362,300 | 5,992 | 1,524 | 1,512 | 4.58× | 1.04× |
| 21 | GET JSON | 580,554 ± 15,362 | 2,104,877 ± 74,627 | 2,101,289 ± 136,130 | 16,424 | 4,460 | 4,512 | 3.62× | 1.00× |
| 21 | POST JSON | 880,075 ± 14,093 | 3,815,713 ± 177,482 | 3,829,580 ± 42,603 | 11,708 | 3,028 | 2,940 | 4.35× | 1.00× |
| 21 | HTTP GET | 38,728 ± 995 | 46,692 ± 1,350 | 48,143 ± 2,395 | 29,672 | 15,139 | 15,144 | 1.24× | 1.03× |
| 25 | Create client | 189,495 ± 4,770 | 92,378 ± 2,214 | 270,402 ± 4,257 | 37,036 | 60,044 | 18,824 | 1.43× | 2.93× |
| 25 | GET 204 | 1,862,373 ± 18,740 | 6,912,927 ± 1,209,307 | 8,776,877 ± 414,624 | 5,744 | 1,540 | 1,488 | 4.71× | 1.27× |
| 25 | GET JSON | 509,827 ± 102,116 | 2,292,204 ± 138,547 | 2,313,023 ± 41,889 | 14,960 | 4,412 | 4,476 | 4.54× | 1.01× |
| 25 | POST JSON | 892,706 ± 27,772 | 2,531,623 ± 720,510 | 4,007,248 ± 152,659 | 11,332 | 2,696 | 2,804 | 4.49× | 1.58× |
| 25 | HTTP GET | 41,253 ± 544 | 36,533 ± 14,577 | 51,439 ± 2,858 | 28,824 | 15,022 | 15,119 | 1.25× | 1.41× |

The main gain over #3787 was client creation. It allocated 64% less on JDK 21 and 69% less on JDK 25.
For request throughput, compare the intervals as well as the means. Some control measurements
overlapped the repository build on a separate CPU set. The shared host limits comparisons,
especially for HTTP. For example, the #3787 JDK 25 POST rate varied from 3.93 million ops/s in
the earlier run below to 2.53 million ops/s here. Treat differences in request rate from #3787
as estimates. These measurements do not establish a tenfold increase in production throughput.

The Java client JAR and its Feign JARs totaled about 181 kB on upstream and 397 kB on #3787.
The current Java client JAR is about 45 kB and needs no Feign JARs. These sizes exclude shared
libraries such as Dialogue and Jackson. The local measurements do not cover network failures,
TLS or failover. The transport policy still belongs to Dialogue.

On each JDK, a separate comparison matched 3,001 generated requests to upstream with each annotation
API alone and both together. Tests also cover inherited types, form fields, encoded paths, streamed
responses, malformed payloads and QoS errors. The new parser handles regex quantifiers and class-level
path constraints. It rejects conflicts between form fields and request bodies in either order.

## Earlier comparison of Feign execution and direct Dialogue

These measurements cover the three earlier implementations. In the following tables, Direct means
the parent revision `5c8bdff7`, which still used OpenFeign for contract parsing.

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

### Compatibility on the parent revision

- The parent revision requires OpenFeign core 13.20 as its only provider of `feign.*`.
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
`4180f468` and `accd13e9` in order to the upstream baseline. For the parent, `accd13e9` already has the same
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
