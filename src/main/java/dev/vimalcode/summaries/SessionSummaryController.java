package dev.vimalcode.summaries;

import dev.vimalcode.security.ViewerAccess;
import dev.vimalcode.administration.AdminActionAudit;
import dev.vimalcode.domain.RequestSource;
import dev.vimalcode.portal.PortalAuthFilter;
import dev.vimalcode.portal.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Administrator-only (all /admin/** routes pass the admin session filter). */
@RestController
@RequestMapping("/admin")
public class SessionSummaryController {
    private final JdbcTemplate jdbc;
    private final OpenAIApiBudget budget;
    private final OpenAIApiKey key;
    private final AdminActionAudit audit;
    private final SessionService sessions;

    public SessionSummaryController(JdbcTemplate jdbc, OpenAIApiBudget budget, OpenAIApiKey key, AdminActionAudit audit, SessionService sessions) {
        this.jdbc = jdbc; this.budget = budget; this.key = key; this.audit = audit; this.sessions = sessions;
    }

    @GetMapping("/sessions")
    public List<Map<String, Object>> sessions(@RequestParam(defaultValue = "7") int days, @RequestParam(defaultValue = "") String memberId, HttpServletRequest request) {
        if (days < 1 || days > 30 || memberId.length() > 36) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var rows = jdbc.queryForList("""
            SELECT s.member_id AS "memberId",m.name AS "memberName",s.session_id AS "sessionId",s.first_request_at AS "firstRequestAt",
            s.last_request_at AS "lastRequestAt",s.request_count AS "requestCount",s.status,s.summary,s.category,s.model,
            s.cost_usd AS "costUsd",s.last_error AS "lastError",s.summarized_through AS "summarizedThrough",s.updated_at AS "updatedAt"
            FROM session_summaries s LEFT JOIN members m ON m.id=s.member_id
            WHERE s.last_request_at>=? AND (?='' OR s.member_id=?) ORDER BY s.last_request_at DESC LIMIT 500
            """, Timestamp.from(Instant.now().minus(Duration.ofDays(days))), memberId, memberId);
        // A summary describes what was said, so a view-only administrator sees that it exists but not its text.
        if (request.getAttribute(ViewerAccess.ATTRIBUTE) != null) rows.forEach(row -> {
            if (row.get("summary") != null) row.put("summary", "Hidden for view-only access");
            row.put("lastError", null);
        });
        return rows;
    }

    /** Read only: summary generation and retry timing belong to the scheduled summarizer. */
    @GetMapping("/request-search/{id}/session-summary")
    public Map<String, Object> requestSessionSummary(@PathVariable String id, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        // requests (not retained capture or caller-provided IDs) owns the session association.
        return jdbc.queryForList("""
            SELECT CASE WHEN r.%s THEN 'direct'
                        WHEN r.client_session_id IS NULL OR TRIM(r.client_session_id)='' THEN 'no_session'
                        WHEN s.summary IS NULL OR TRIM(s.summary)='' THEN 'empty'
                        ELSE 'available' END AS "state",
                   s.status, s.summary, s.category, s.summarized_through AS "summarizedThrough"
            FROM requests r LEFT JOIN session_summaries s
              ON s.member_id=r.member_id AND s.session_id=r.client_session_id
              AND r.%s AND TRIM(r.client_session_id)<>''
            WHERE r.id=?
            """.formatted(RequestSource.DIRECT, RequestSource.GATEWAY), id)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/openai-api")
    public Map<String, Object> status() { return budget.status(Instant.now(), key.configured()); }

    public record Settings(@NotNull @DecimalMin("0") @DecimalMax("10000") BigDecimal weeklyCapUsd,
                           @NotNull Boolean summariesEnabled,
                           @NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,100}") String summaryModel,
                           @NotNull @DecimalMin("0") @DecimalMax("1000") BigDecimal inputUsdPerMTok,
                           @NotNull @DecimalMin("0") @DecimalMax("1000") BigDecimal cachedInputUsdPerMTok,
                           @NotNull @DecimalMin("0") @DecimalMax("1000") BigDecimal outputUsdPerMTok) {}

    @PutMapping("/openai-api")
    public Map<String, Object> update(@Valid @RequestBody Settings body, HttpServletRequest request) {
        var before = budget.settings();
        String actorLabel = PortalAuthFilter.cookie(request) == null ? "bootstrap" : sessions.actor(request);
        budget.update(body.weeklyCapUsd(), body.summariesEnabled(), body.summaryModel(), body.inputUsdPerMTok(),
                body.cachedInputUsdPerMTok(), body.outputUsdPerMTok(), actorLabel);
        var details = new LinkedHashMap<String, Object>();
        details.put("previousWeeklyCapUsd", before.weeklyCapUsd()); details.put("weeklyCapUsd", body.weeklyCapUsd());
        details.put("previousSummariesEnabled", before.summariesEnabled()); details.put("summariesEnabled", body.summariesEnabled());
        details.put("previousSummaryModel", before.summaryModel()); details.put("summaryModel", body.summaryModel());
        details.put("inputUsdPerMTok", body.inputUsdPerMTok()); details.put("cachedInputUsdPerMTok", body.cachedInputUsdPerMTok());
        details.put("outputUsdPerMTok", body.outputUsdPerMTok());
        audit.record(request, "openai_api.settings.update", "openai_api", details);
        return status();
    }
}
