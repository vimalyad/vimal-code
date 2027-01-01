import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.vimalcode.deployment.InstanceLease;
import dev.vimalcode.domain.Member;
import dev.vimalcode.limits.PostgresRequestLimiter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.*;
import java.util.concurrent.*;

/** Run only against a disposable local database. All writes use a new private schema. */
class Admission {
    static final int CLIENTS = 16, LOOPS = 100;

    public static void main(String[] args) throws Exception {
        String schema = "bench_" + UUID.randomUUID().toString().replace("-", "");
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://127.0.0.1:35479/postgres");
        config.setUsername("postgres");
        config.setPassword(Objects.requireNonNull(System.getenv("BENCH_PASS")));
        config.setMaximumPoolSize(22);
        config.setConnectionInitSql("SET search_path TO " + schema);
        try (var ds = new HikariDataSource(config)) {
            var db = new JdbcTemplate(ds);
            db.execute("CREATE SCHEMA " + schema);
            try {
                var sql = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/schema.sql"));
                for (var statement : sql.replaceAll("(?m)^--.*$", "").split(";")) {
                    var ddl = statement.strip();
                    if (ddl.startsWith("CREATE TABLE IF NOT EXISTS gateway_instances ")
                            || ddl.startsWith("CREATE TABLE IF NOT EXISTS coordination_locks ")
                            || ddl.startsWith("CREATE TABLE IF NOT EXISTS gateway_admissions ")
                            || ddl.startsWith("ALTER TABLE gateway_admissions ")
                            || ddl.startsWith("CREATE INDEX IF NOT EXISTS admission_member")) db.execute(ddl);
                }
                db.execute("INSERT INTO coordination_locks VALUES ('admission')");
                run(ds, db);
            } finally {
                db.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    static void run(HikariDataSource ds, JdbcTemplate db) throws Exception {
        var a = new InstanceLease(db, "bench-A");
        var b = new InstanceLease(db, "bench-B");
        var tx = new DataSourceTransactionManager(ds);
        var gates = List.of(new PostgresRequestLimiter(db, tx, a, 300),
                new PostgresRequestLimiter(db, tx, b, 300));
        try (var pool = Executors.newFixedThreadPool(CLIENTS);
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            timer.scheduleAtFixedRate(() -> { a.heartbeat(); b.heartbeat(); }, 5, 5, TimeUnit.SECONDS);
            try {
                for (String mode : List.of("warmup", "base", "indexed", "indexed", "base", "base", "indexed")) {
                    db.execute("TRUNCATE gateway_admissions");
                    db.execute("DROP INDEX IF EXISTS admission_time");
                    if (!mode.equals("base")) db.execute("CREATE INDEX admission_time ON gateway_admissions(admitted_at)");
                    db.update("""
                        INSERT INTO gateway_admissions(id, member_id, owner_instance, admitted_at,
                            expires_at, closed, gateway_key_id)
                        SELECT i::text, (i%1000)::text, ?, ?-(i%30000), ?+300000, true, (i%1000)::text
                        FROM generate_series(1,50000) i
                        """, a.id(), a.databaseNow(), a.databaseNow());
                    db.execute("ANALYZE gateway_admissions");
                    var times = new long[CLIENTS * LOOPS];
                    var futures = new ArrayList<Future<?>>();
                    long start = System.nanoTime();
                    for (int i = 0; i < CLIENTS; i++) {
                        final int id = i;
                        futures.add(pool.submit(() -> {
                            var member = new Member(""+id, "bench", "", true, 1000, 2);
                            for (int n = 0; n < LOOPS; n++) {
                                long t = System.nanoTime();
                                try (var permit = gates.get((id+n)%2).acquire(member)) { }
                                times[id * LOOPS + n] = System.nanoTime() - t;
                            }
                        }));
                    }
                    for (var f : futures) f.get();
                    double sec = (System.nanoTime() - start) / 1e9;
                    int closed = db.queryForObject("SELECT count(*) FROM gateway_admissions WHERE closed", Integer.class);
                    if (!a.healthy() || !b.healthy() || closed != 50000 + times.length) throw new AssertionError();
                    Arrays.sort(times);
                    System.out.printf(Locale.ROOT, "%s n=%d ops/s=%.1f p95_ms=%.2f%n",
                            mode, times.length, times.length/sec, times[times.length*95/100-1]/1e6);
                }
            } finally {
                timer.shutdownNow();
            }
        }
    }
}
