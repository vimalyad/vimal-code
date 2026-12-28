package dev.subscriptionmeter.portal;

import dev.subscriptionmeter.administration.AdminActionAudit;
import dev.subscriptionmeter.broker.BrokerStore;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AdminDirectKeys {
    private final JdbcTemplate jdbc;
    private final BrokerStore store;
    private final DirectVirtualKeys direct;
    private final AdminActionAudit audit;

    public AdminDirectKeys(JdbcTemplate jdbc, DirectVirtualKeys direct, AdminActionAudit audit) {
        this.jdbc = jdbc;
        this.direct = direct;
        this.audit = audit;
        this.store = new BrokerStore(jdbc, Optional::empty);
    }

    public record Metadata(String id, String name, String prefix, boolean active, DirectVirtualKeys.Limits limits,
                           String ownerAccountId, String ownerUsername, Instant createdAt, Instant revokedAt) {}

    public List<Metadata> list() {
        return jdbc.query("""
            SELECT b.id,b.name,b.key_prefix,b.active,b.created_at,b.revoked_at,b.weekly_budget_usd,b.rpm,
                   b.allowed_models,b.max_output_tokens,a.id AS owner_id,a.username,
                   a.role='admin' AND a.disabled_at IS NULL AND a.temporary_password_hash IS NULL AS owner_active
            FROM broker_keys b JOIN members m ON m.id=b.member_id JOIN portal_accounts a ON a.id=m.admin_direct_owner
            WHERE b.purpose=? ORDER BY b.created_at DESC,b.id
            """, (rs, n) -> new Metadata(rs.getString("id"), rs.getString("name"), rs.getString("key_prefix"),
                rs.getBoolean("active") && rs.getBoolean("owner_active"), new DirectVirtualKeys.Limits(rs.getBigDecimal("weekly_budget_usd"),
                rs.getInt("rpm"), BrokerStore.models(rs.getString("allowed_models")), rs.getInt("max_output_tokens")),
                rs.getString("owner_id"), rs.getString("username"), time(rs, "created_at"), time(rs, "revoked_at")), BrokerStore.ADMIN_DIRECT);
    }

    private static Instant time(ResultSet rs, String column) throws SQLException {
        var timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    @Transactional
    public String issue(String actor, String name, DirectVirtualKeys.Limits limits, HttpServletRequest request) {
        // Also serialize creation of the audit-only identity and recheck current role inside the transaction.
        var usernames = jdbc.queryForList("""
            SELECT username FROM portal_accounts WHERE id=? AND role='admin' AND disabled_at IS NULL
            AND temporary_password_hash IS NULL FOR UPDATE
            """, String.class, actor);
        if (usernames.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        direct.requirePriced(limits.allowedModels());
        String member = jdbc.queryForList("SELECT id FROM members WHERE admin_direct_owner=?", String.class, actor)
                .stream().findFirst().orElseGet(() -> {
                    String id = UUID.randomUUID().toString();
                    jdbc.update("""
                        INSERT INTO members(id,name,key_hash,key_prefix,active,rpm,concurrency_limit,gateway_key_active,admin_direct_owner)
                        VALUES(?,?,?,'',FALSE,1,1,FALSE,?)
                        """, id, "Admin Direct API · @" + usernames.getFirst(), "admin-direct:" + id, actor);
                    return id;
                });
        var issued = store.createAdminDirect(name, member, limits.weeklyBudgetUsd(), limits.rpm(),
                limits.allowedModels(), limits.maxOutputTokens(), actor);
        var details = limits.describe();
        details.put("ownerAccountId", actor);
        audit.record(request, "admin_direct_key.issue", issued.id(), details);
        return issued.key();
    }

    @Transactional
    public void revoke(String id, HttpServletRequest request) {
        jdbc.queryForObject("SELECT name FROM coordination_locks WHERE name='openai_broker' FOR UPDATE", String.class);
        var owners = jdbc.queryForList("""
            SELECT m.admin_direct_owner FROM broker_keys b JOIN members m ON m.id=b.member_id
            WHERE b.id=? AND b.purpose=? AND m.admin_direct_owner IS NOT NULL
            """, String.class, id, BrokerStore.ADMIN_DIRECT);
        if (owners.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (jdbc.update("UPDATE broker_keys SET active=FALSE,revoked_at=CURRENT_TIMESTAMP WHERE id=? AND active=TRUE", id) == 1)
            audit.record(request, "admin_direct_key.revoke", id, Map.of("ownerAccountId", owners.getFirst()));
    }
}
