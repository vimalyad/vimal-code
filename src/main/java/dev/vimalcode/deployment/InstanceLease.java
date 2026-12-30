package dev.vimalcode.deployment;

import java.util.UUID;
import java.util.function.LongSupplier;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import dev.vimalcode.limits.RequestLimiter;
import java.util.concurrent.*;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Each lease generation owns its requests permanently. Only the heartbeat may replace it. */
@Component
@DependsOnDatabaseInitialization
public class InstanceLease implements HealthIndicator {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(InstanceLease.class);
    private static final long LOCAL_TTL=TimeUnit.SECONDS.toNanos(25);
    private record Generation(String id, long deadline, boolean fenced) {}
    private final JdbcTemplate jdbc;
    private final String release;
    private final DeploymentState deployment;
    private final LongSupplier clock;
    private final ThreadLocal<String> pinned=new ThreadLocal<>();
    private volatile Generation current;
    private volatile boolean stopped;
    private final ScheduledExecutorService heartbeats=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("instance-lease-").factory());

    public InstanceLease(JdbcTemplate jdbc,String release) {
        this(jdbc,release,new DeploymentState(),System::nanoTime);
    }
    @Autowired
    public InstanceLease(JdbcTemplate jdbc,@Value("${meter.release:development}") String release,
                         DeploymentState deployment,MeterRegistry registry) {
        this(jdbc,release,deployment,System::nanoTime);
        registry.gauge("meter.lease.healthy",this,lease->lease.healthy()?1:0);
    }
    InstanceLease(JdbcTemplate jdbc,String release,DeploymentState deployment,LongSupplier clock) {
        this.jdbc=new JdbcTemplate(java.util.Objects.requireNonNull(jdbc.getDataSource()));
        this.jdbc.setQueryTimeout(3);
        this.release=release;
        this.deployment=deployment;
        this.clock=clock;
        current=register();
    }
    private Generation register() {
        long started=clock.getAsLong();
        String id=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO gateway_instances(id,release_id,lease_until) VALUES(?,?,?)",id,release,databaseNow()+30000);
        return new Generation(id,started+LOCAL_TTL,false);
    }
    public long databaseNow() { return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", java.sql.Timestamp.class).getTime(); }
    public String id() { return current.id(); }
    public String release() { return release; }
    private boolean valid(Generation generation) {
        return !stopped && !generation.fenced() && clock.getAsLong()-generation.deadline()<0;
    }
    public boolean healthy() { return valid(current); }
    @Override public Health health() { return healthy()?Health.up().build():Health.down().build(); }

    /** Gateway and direct transfers run synchronously on the calling servlet thread. */
    public RequestLimiter.Permit pin() {
        String previous=pinned.get();
        pinned.set(requireOwner());
        return () -> { if(previous==null) pinned.remove(); else pinned.set(previous); };
    }
    public String requireOwner() {
        Generation generation=current;
        String expected=pinned.get();
        if(!valid(generation) || (expected!=null && !expected.equals(generation.id())))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Instance lease unavailable");
        return generation.id();
    }
    public void requireHealthy() { requireOwner(); }
    @PostConstruct void startHeartbeat() { heartbeats.scheduleWithFixedDelay(this::heartbeat,5,5,TimeUnit.SECONDS); }
    @PreDestroy void stopHeartbeat() {
        synchronized(deployment) { stopped=true; }
        heartbeats.shutdownNow();
    }
    private void fence(Generation old) {
        if(old.fenced()) return;
        current=new Generation(old.id(),old.deadline(),true);
        LOG.error("Instance lease lost: {}",old.id());
    }
    public synchronized void heartbeat() {
        if(stopped) return;
        Generation old=current;
        try {
            if(!valid(old)) {
                fence(old);
                // Serialize registration with drain and shutdown, never with admission during normal renewal.
                synchronized(deployment) {
                    if(stopped || deployment.draining()) return;
                    Generation next=register();
                    if(valid(next)) {
                        current=next;
                        LOG.info("Instance lease recovered: {} -> {}",old.id(),next.id());
                    }
                }
                return;
            }
            long started=clock.getAsLong();
            long now=databaseNow();
            // Compare against DB time in the UPDATE itself, even if this process paused after the SELECT.
            if(!valid(old) || jdbc.update("""
                    UPDATE gateway_instances SET lease_until=? WHERE id=?
                    AND lease_until>EXTRACT(EPOCH FROM CURRENT_TIMESTAMP)*1000
                    """,now+30000,old.id())!=1 || !valid(old)) {
                fence(old);
                return;
            }
            current=new Generation(old.id(),started+LOCAL_TTL,false);
        } catch(RuntimeException unavailable) {
            if(!valid(old)) fence(old);
            LOG.warn("Instance lease heartbeat failed for {} ({})",old.id(),unavailable.getClass().getSimpleName());
        }
    }
    @Scheduled(fixedDelay=10000)
    public void recoverAbandoned() {
        if(!healthy()) return;
        try {
            long now=databaseNow();
            // NULL owners belong to the legacy deployment and are never recovered automatically.
            jdbc.update("UPDATE requests SET state='interrupted' WHERE state='pending' AND owner_instance IN (SELECT id FROM gateway_instances WHERE lease_until<?)",now);
            jdbc.update("UPDATE request_details SET capture_state='interrupted' WHERE capture_state='pending' AND EXISTS (SELECT 1 FROM requests r WHERE r.id=request_details.request_id AND r.state='interrupted' AND r.owner_instance IS NOT NULL)");
        } catch(RuntimeException unavailable) {
            // Recovery is retried separately; it never delays the dedicated heartbeat executor.
        }
    }

}
