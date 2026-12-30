package dev.vimalcode.deployment;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;

class InstanceLeaseTest {
    final JdbcTemplate jdbc=new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa",""));
    final DeploymentState deployment=new DeploymentState();
    final AtomicLong clock=new AtomicLong();
    final InstanceLease lease;

    InstanceLeaseTest() {
        jdbc.execute("CREATE TABLE gateway_instances(id VARCHAR PRIMARY KEY,release_id VARCHAR,lease_until BIGINT)");
        lease=new InstanceLease(jdbc,"test",deployment,clock::get);
    }

    @Test void localExpiryAndDatabaseFailureRequireFreshRegistration() {
        String old=lease.id();
        clock.set(26_000_000_000L);
        assertThat(lease.health().getStatus().getCode()).isEqualTo("DOWN");
        jdbc.execute("ALTER TABLE gateway_instances RENAME TO offline_instances");
        lease.heartbeat();
        assertThat(lease.healthy()).isFalse();
        jdbc.execute("ALTER TABLE offline_instances RENAME TO gateway_instances");
        lease.heartbeat();
        assertThat(lease.id()).isNotEqualTo(old);
        assertThat(lease.healthy()).isTrue();
        String next=lease.id();
        lease.heartbeat();
        assertThat(lease.id()).isEqualTo(next);
        assertThat(lease.healthy()).isTrue();
    }

    @Test void noRegistrationDuringDrainOrShutdown() {
        deployment.drain();
        clock.set(26_000_000_000L);
        lease.heartbeat();
        lease.heartbeat();
        assertThat(lease.healthy()).isFalse();
        lease.stopHeartbeat();
        deployment.resume();
        lease.heartbeat();
        assertThat(lease.healthy()).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM gateway_instances",Integer.class)).isOne();
    }
}
