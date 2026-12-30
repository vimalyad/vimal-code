package dev.vimalcode.persistence;

import static dev.vimalcode.domain.RequestSource.GATEWAY;
import dev.vimalcode.domain.*;
import dev.vimalcode.deployment.InstanceLease;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcRequestLedger implements RequestLedger {
    private final JdbcTemplate jdbc;
    private final InstanceLease owner;
    private static final tools.jackson.databind.json.JsonMapper JSON=tools.jackson.databind.json.JsonMapper.builder().build();
    public JdbcRequestLedger(JdbcTemplate jdbc) { this.jdbc = jdbc; this.owner=null; }
    @Autowired public JdbcRequestLedger(JdbcTemplate jdbc,InstanceLease owner) { this.jdbc=jdbc; this.owner=owner; }
    public void begin(String id,String memberId,String path,String model) {
        begin(id,memberId,path,model,java.time.Instant.now());
    }
    public void begin(String id,String memberId,String path,String model,java.time.Instant startedAt) {
        String ownerId=owner==null?null:owner.requireOwner();
        jdbc.update("INSERT INTO requests(id,member_id,path,model,owner_instance,started_at,member_key_prefix) VALUES(?,?,?,?,?,?,(SELECT key_prefix FROM members WHERE id=?))", id,memberId,path,model,ownerId,java.sql.Timestamp.from(startedAt),path.startsWith(RequestSource.DIRECT_PREFIX) ? null : memberId);
    }
    public void begin(String id,Member member,String path,String model,java.time.Instant startedAt) {
        String ownerId=owner==null?null:owner.requireOwner();
        jdbc.update("INSERT INTO requests(id,member_id,path,model,owner_instance,started_at,gateway_key_id,member_key_prefix) VALUES(?,?,?,?,?,?,?,?)",
                id,member.id(),path,model,ownerId,java.sql.Timestamp.from(startedAt),member.gatewayKeyId(),member.keyPrefix());
    }
    /** The columns a finished request writes; reconciliation writes exactly the same ones. */
    private static final String FINISH_COLUMNS = """
            UPDATE requests SET state=?,status_code=?,duration_ms=?,upstream_request_id=?,usage_seen=?,
            input_tokens=?,output_tokens=?,cache_creation_input_tokens=?,cache_read_input_tokens=?,
            usage_components=?,usage_complete=? WHERE id=?""";
    private static Object[] finishValues(String id, RequestResult r) {
        Usage u = r.usage();
        return new Object[]{r.state(), r.status(), r.durationMs(), r.upstreamId(), u.seen(),
                u.input(), u.output(), u.cacheCreation(), u.cacheRead(), JSON.writeValueAsString(u.components()), u.complete(), id};
    }
    public void finish(String id, RequestResult r) {
        updateOwned(FINISH_COLUMNS,finishValues(id,r));
    }
    private void updateOwned(String sql,Object... args) {
        if(owner==null) {
            jdbc.update(sql,args);
            return;
        }
        Object[] values=java.util.Arrays.copyOf(args,args.length+1);
        values[args.length]=owner.requireOwner();
        if(jdbc.update(sql+" AND owner_instance=? AND state='pending'",values)!=1)
            throw new dev.vimalcode.audit.AuditUnavailableException("Request owner expired");
    }
    public String requestOwner() {
        return owner==null?null:owner.requireOwner();
    }
    /** Replay may lag recovery. Never overwrite an interruption or another generation's usage. */
    public void projectResult(String id,RequestResult result,String ownerId) {
        Object[] args=finishValues(id,result);
        if(ownerId==null) {
            jdbc.update(FINISH_COLUMNS+" AND state<>'interrupted'",args);
        } else {
            Object[] values=java.util.Arrays.copyOf(args,args.length+1);
            values[args.length]=ownerId;
            jdbc.update(FINISH_COLUMNS+" AND owner_instance=? AND state='pending'",values);
        }
    }
    /**
     * Writes a reconstructed result for a request whose own finish never landed. Same columns as {@link #finish},
     * but only while the row is still interrupted with no usage, so real data is never overwritten.
     * Returns the number of rows changed (0 or 1).
     */
    public int finishInterrupted(String id, RequestResult r) {
        return jdbc.update(FINISH_COLUMNS + " AND " + GATEWAY + " AND state='interrupted' AND usage_seen=FALSE", finishValues(id, r));
    }
    public void identify(String id,String provider,String account,String client) {
        updateOwned("UPDATE requests SET provider=?,upstream_account=?,client_family=? WHERE id=?",provider,account,client,id);
    }
    public void served(String id,String provider,String account,String model) {
        updateOwned("UPDATE requests SET provider=?,upstream_account=?,served_model=? WHERE id=?",provider,account,model,id);
    }
    public void identify(String id,String provider,String account,String client,String session,String agent) {
        updateOwned("UPDATE requests SET provider=?,upstream_account=?,client_family=?,client_session_id=?,client_agent_id=? WHERE id=?",
                provider,account,client,session,agent,id);
    }
    public void markInterrupted() {
        // Recovery is fenced by per-instance leases, never a global boot-time update.
        if(owner!=null) owner.heartbeat();
    }
}
