package dev.subscriptionmeter.portal;

import dev.subscriptionmeter.administration.AdminActionAudit;
import dev.subscriptionmeter.broker.BrokerStore;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DirectVirtualKeys {
    private static final String PURPOSE = "member_direct";
    private final JdbcTemplate jdbc;
    private final BrokerStore store;
    private final AdminActionAudit audit;
    private final String secretFile;

    public DirectVirtualKeys(JdbcTemplate jdbc, AdminActionAudit audit,
                            @Value("${meter.broker.admin-token-file:}") String secretFile) {
        this.jdbc = jdbc; this.audit = audit; this.secretFile = secretFile;
        this.store = new BrokerStore(jdbc, this::sealingSecret);
    }

    private Optional<String> sealingSecret() {
        if (!secretFile.isBlank()) try (var in = Files.newInputStream(Path.of(secretFile))) {
            String value = new String(in.readNBytes(1024), java.nio.charset.StandardCharsets.UTF_8).strip();
            if (value.matches("[A-Za-z0-9_-]{32,200}")) return Optional.of(value);
        } catch (IOException ignored) { }
        return Optional.empty();
    }

    /** Limits an administrator sets on a direct key. */
    public record Limits(BigDecimal weeklyBudgetUsd, Integer rpm, List<String> allowedModels, int maxOutputTokens) {
        Map<String, Object> describe() {
            var details = new LinkedHashMap<String, Object>();
            details.put("weeklyBudgetUsd", weeklyBudgetUsd); details.put("rpm", rpm);
            details.put("allowedModels", allowedModels); details.put("maxOutputTokens", maxOutputTokens);
            return details;
        }
    }

    @Transactional
    public void provision(String id, String admin, Limits limits, HttpServletRequest actor) {
        var rows = jdbc.queryForList("SELECT account_id,state,broker_key_id FROM virtual_key_requests WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var row = rows.getFirst();
        if (row.get("broker_key_id") != null || !Set.of("pending", "approved_awaiting_provisioning").contains(row.get("state")))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Request is not awaiting provisioning");
        String member = activeMember((String) row.get("account_id"));
        requirePriced(limits.allowedModels());
        if (sealingSecret().isEmpty()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Key sealing unavailable");
        var issued = store.create("Direct API · " + id, PURPOSE, member, limits.weeklyBudgetUsd(), limits.rpm(),
                String.join(",", limits.allowedModels()), limits.maxOutputTokens(), null, admin);
        if (store.reveal(issued.id()).isEmpty()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Key sealing unavailable");
        jdbc.update("UPDATE virtual_key_requests SET state='approved_awaiting_provisioning',decided_at=CURRENT_TIMESTAMP,broker_key_id=? WHERE id=?", issued.id(), id);
        audit.record(actor, "virtual_key_request.provision", id, limits.describe());
    }

    /** Replaces the limits of an active key. Its secret, name and expiry stay as they are. */
    @Transactional
    public void updateLimits(String id, Limits limits, HttpServletRequest actor) {
        // The lock revoke() takes, so an edit cannot race a revocation.
        jdbc.queryForObject("SELECT name FROM coordination_locks WHERE name='openai_broker' FOR UPDATE", String.class);
        var rows = jdbc.queryForList("""
            SELECT r.account_id,b.id,b.weekly_budget_usd,b.rpm,b.allowed_models,b.max_output_tokens
            FROM virtual_key_requests r JOIN broker_keys b ON b.id=r.broker_key_id
            WHERE r.id=? AND b.purpose=? AND b.active=TRUE AND (b.expires_at IS NULL OR b.expires_at>CURRENT_TIMESTAMP)
            """, id, PURPOSE);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "No active key to edit");
        var row = rows.getFirst();
        activeMember((String) row.get("account_id"));
        requirePriced(limits.allowedModels());
        var previous = new Limits((BigDecimal) row.get("weekly_budget_usd"), row.get("rpm") == null ? null : ((Number) row.get("rpm")).intValue(),
                BrokerStore.models((String) row.get("allowed_models")), ((Number) row.get("max_output_tokens")).intValue());
        jdbc.update("UPDATE broker_keys SET weekly_budget_usd=?,rpm=?,allowed_models=?,max_output_tokens=? WHERE id=?",
                limits.weeklyBudgetUsd(), limits.rpm(), String.join(",", limits.allowedModels()), limits.maxOutputTokens(), row.get("id"));
        var details = limits.describe();
        details.put("previous", previous.describe());
        audit.record(actor, "virtual_key_request.update_limits", id, details);
    }

    private String activeMember(String account) {
        var links = jdbc.queryForList("""
            SELECT m.id FROM portal_key_requests k JOIN members m ON m.id=k.member_id JOIN portal_accounts a ON a.id=k.account_id
            WHERE k.account_id=? AND k.state='active' AND m.active=TRUE AND a.role='member'
            """, String.class, account);
        if (links.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Member needs active workspace access");
        return links.getFirst();
    }

    void requirePriced(List<String> models) {
        if (models.stream().anyMatch(model -> !store.priced(model)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No price is set for one or more selected models. Choose priced models.");
    }

    @Transactional
    public void revoke(String id, HttpServletRequest actor) {
        jdbc.queryForObject("SELECT name FROM coordination_locks WHERE name='openai_broker' FOR UPDATE", String.class);
        int changed = jdbc.update("UPDATE broker_keys SET active=FALSE,revoked_at=CURRENT_TIMESTAMP WHERE active=TRUE AND purpose=? AND id=(SELECT broker_key_id FROM virtual_key_requests WHERE id=?)", PURPOSE, id);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "No active key to revoke");
        audit.record(actor, "virtual_key_request.revoke", id, Map.of());
    }

    private static final String ELIGIBLE = """
        FROM virtual_key_requests r JOIN broker_keys b ON b.id=r.broker_key_id
        JOIN portal_accounts a ON a.id=r.account_id JOIN portal_key_requests k ON k.account_id=a.id AND k.member_id=b.member_id
        JOIN members m ON m.id=k.member_id
        WHERE r.state='approved_awaiting_provisioning' AND a.role='member' AND k.state='active' AND m.active=TRUE AND b.active=TRUE
          AND b.purpose='member_direct' AND (b.expires_at IS NULL OR b.expires_at>CURRENT_TIMESTAMP)
          AND b.weekly_budget_usd IS NOT NULL AND b.rpm IS NOT NULL AND NULLIF(TRIM(b.allowed_models),'') IS NOT NULL
        """;

    public String reveal(String account) {
        return jdbc.queryForList("SELECT b.id " + ELIGIBLE + " AND r.account_id=?", String.class, account).stream().findFirst()
            .flatMap(store::reveal).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No usable direct API key"));
    }

    public record EmbeddingUsage(String model, long requests, long items, long promptTokens, long totalTokens) {}

    public List<EmbeddingUsage> embeddingUsage(String account) {
        return jdbc.query("""
            SELECT c.model, COUNT(*) AS requests, SUM(c.item_count) AS items,
                   SUM(c.input_tokens) AS prompt_tokens, SUM(c.total_tokens) AS total_tokens
            FROM broker_calls c
            WHERE c.key_id IN (SELECT b.id\s""" + ELIGIBLE + " AND r.account_id=?)" + """
              AND c.operation='embeddings' AND c.state='settled' AND c.created_at>=?
            GROUP BY c.model ORDER BY c.model
            """, (rs, row) -> new EmbeddingUsage(rs.getString("model"), rs.getLong("requests"), rs.getLong("items"),
                rs.getLong("prompt_tokens"), rs.getLong("total_tokens")), account,
                java.sql.Timestamp.from(Instant.now().minus(java.time.Duration.ofDays(30))));
    }

    public boolean authorized(String token) {
        return owner(token).isPresent();
    }

    public Optional<String> owner(String token) {
        if (BrokerStore.adminDirectToken(token)) {
            return jdbc.queryForList("SELECT b.member_id " + BrokerStore.ADMIN_DIRECT_ELIGIBLE + " AND b.key_hash=?",
                    String.class, BrokerStore.hash(token)).stream().findFirst();
        }
        if (token == null || !token.matches("cuvk_[A-Za-z0-9_-]{43}")) return Optional.empty();
        return jdbc.queryForList("SELECT b.member_id " + ELIGIBLE + " AND b.key_hash=?",
                String.class, BrokerStore.hash(token)).stream().findFirst();
    }
}
