# Admission cleanup under load

The global cleanup statement runs under the admission lock on every acquisition. Neither existing index starts with time. An index on admitted_at avoids checking every recent row when nothing has expired.

Run [plan.sql](plan.sql) in a disposable PostgreSQL 16 database. It uses temporary tables and rolls back. The fixed clock is 100,000 ms and the 50,000 closed rows are all less than 30 seconds old. The unindexed plan filtered 50,000 rows. The time index found the empty range directly. With persistent, warm tables, the cleanup statement went from 417 shared buffer hits to 2, excluding planning. Recheck with your workload, especially mass expiration. Every insert has to maintain one extra index.

## Acquisition and release

We ran two instances of PostgresRequestLimiter on JDK 26 with independent leases, 16 concurrent clients and a local PostgreSQL 16 container capped at 3 CPUs. Each client alternated between the instances and acquired and closed 100 permits. The pool held up to 22 connections. Each run reset 50,000 recent closed admissions spread across 1,000 members. All 1,600 new permits had to close and both leases had to remain healthy. The indexed warmup was excluded.

|Run order|Index|Acquire + close pairs/s|p95 ms|
|---|---|---:|---:|
|1|off|144.3|156.11|
|2|on|197.9|138.50|
|3|on|159.0|134.94|
|4|off|129.4|158.21|
|5|off|144.6|143.19|
|6|on|185.9|130.22|

Median throughput rose from 144.3 to 185.9 pairs/s (+28.8%). This isolates the limiter on a shared ARM64 machine. It excludes model requests, HTTP and Kafka. On large installations, build the same index concurrently before deploying the schema change to avoid blocking writers during initial creation.

### Reproduction

Use an empty disposable PostgreSQL 16 container published on loopback port 35479 with 3 CPUs. Set BENCH_PASS to its postgres password. The harness uses a generated schema and removes it afterward. From the repo root on JDK 26, run the following.

    mvn -q -Dexec.skip=true compile dependency:build-classpath -Dmdep.outputFile=target/admission.cp
    java -Xmx768m -cp "target/classes:$(cat target/admission.cp)" benchmarks/admission/Admission.java

The first version of the harness used a dedicated disposable database. The repeat below uses schema isolation.

The [repeat](repeat.txt) measured 223.0 versus 343.2 pairs/s (+53.9%). Across the two batches the absolute times varied substantially. Report the range of within-batch gains, 29–54%, alongside the 50k-row starting condition. Both tests used synthetic admissions.
