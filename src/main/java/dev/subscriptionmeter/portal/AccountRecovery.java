package dev.subscriptionmeter.portal;

import dev.subscriptionmeter.administration.AdminActionAudit;
import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Password changes, temporary passwords, reset requests and email changes. Gateway keys are never touched.
 * Passwords are hashed before a transaction starts, then the account is locked and rechecked.
 */
@Service
public class AccountRecovery {
    static final Duration TEMPORARY=Duration.ofHours(24), TICKET=Duration.ofMinutes(15);
    private static final String ALPHABET="abcdefghjkmnpqrstuvwxyz23456789"; // no 0/o, 1/l/i
    private static final long RESET_WINDOW_MS=Duration.ofMinutes(15).toMillis();
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AccountService logins;
    private final AccountRepository accounts;
    private final SessionService sessions;
    private final PasswordHasher passwords;
    private final AdminActionAudit audit;
    private final SecureRandom random=new SecureRandom();
    public AccountRecovery(JdbcTemplate jdbc,PlatformTransactionManager manager,AccountService logins,AccountRepository accounts,
            SessionService sessions,PasswordHasher passwords,AdminActionAudit audit) {
        this.jdbc=jdbc; tx=new TransactionTemplate(manager); this.logins=logins; this.accounts=accounts;
        this.sessions=sessions; this.passwords=passwords; this.audit=audit;
    }
    private static ResponseStatusException error(HttpStatus status) { return new ResponseStatusException(status); }

    // Signed-in changes. 422 means the current password is wrong; 401 would look like an expired login.

    private <T> T confirmed(Account account,String current,Supplier<T> then) {
        return logins.hashing(account.username(),()->{
            if(!passwords.matches(current,account.passwordHash())) throw error(HttpStatus.UNPROCESSABLE_ENTITY);
            return then.get();
        });
    }
    public void changePassword(String accountId,String current,String next,String session) {
        if(next.equals(current)) throw error(HttpStatus.BAD_REQUEST);
        var account=logins.find(accountId);
        String hash=confirmed(account,current,()->passwords.encode(next));
        tx.executeWithoutResult(s->{
            accounts.lockUnchanged(account);
            jdbc.update("UPDATE portal_accounts SET password_hash=? WHERE id=?",hash,accountId);
            sessions.endOthers(accountId,session);
        });
    }
    public Account changeEmail(String accountId,String current,String email) {
        String address=AccountService.email(email);
        var account=logins.find(accountId);
        confirmed(account,current,()->null);
        tx.executeWithoutResult(s->{ accounts.lockUnchanged(account); saveEmail(accountId,address); });
        return logins.find(accountId);
    }
    private void saveEmail(String accountId,String email) {
        try { jdbc.update("UPDATE portal_accounts SET email=? WHERE id=?",email,accountId); }
        catch(DuplicateKeyException e) { throw error(HttpStatus.CONFLICT); }
    }

    // Temporary passwords. A ticket is separate from portal sessions, so every other endpoint rejects it.

    /** Exchanges a just-verified temporary password for a ticket. */
    public String ticket(Account verified) {
        String raw=PortalTokens.generate();
        tx.executeWithoutResult(s->{
            accounts.lockUnchanged(verified);
            Instant now=Instant.now(),expires=now.plus(TICKET);
            if(expires.isAfter(verified.temporaryExpiresAt())) expires=verified.temporaryExpiresAt();
            jdbc.update("DELETE FROM portal_password_tickets WHERE expires_at<=?",Timestamp.from(now));
            jdbc.update("INSERT INTO portal_password_tickets(token_hash,account_id,expires_at) VALUES(?,?,?)",
                    PortalTokens.hash(raw),verified.id(),Timestamp.from(expires));
        });
        return raw;
    }
    private Account ticketOwner(String ticket) {
        if(ticket==null || ticket.length()>100) throw error(HttpStatus.UNAUTHORIZED);
        var now=Instant.now();
        return jdbc.queryForList("SELECT account_id FROM portal_password_tickets WHERE token_hash=? AND expires_at>?",
                String.class,PortalTokens.hash(ticket),Timestamp.from(now)).stream().findFirst().flatMap(accounts::byId)
                .filter(a->a.temporary() && a.temporaryExpiresAt().isAfter(now))
                .orElseThrow(()->error(HttpStatus.UNAUTHORIZED));
    }
    public Account completeReset(String ticket,String csrf,String next) {
        var account=ticketOwner(ticket);
        if(!PortalTokens.equal(PortalTokens.csrf(ticket),csrf)) throw error(HttpStatus.FORBIDDEN);
        String hash=logins.hashing(account.username(),()->{
            // The administrator knows the temporary password, so it cannot become the permanent one.
            if(passwords.matches(next,account.temporaryHash())) throw error(HttpStatus.BAD_REQUEST);
            return passwords.encode(next);
        });
        tx.executeWithoutResult(s->{
            accounts.lockUnchanged(account);
            ticketOwner(ticket);
            jdbc.update("UPDATE portal_accounts SET password_hash=?,temporary_password_hash=NULL,temporary_password_expires_at=NULL WHERE id=?",hash,account.id());
            endAll(account.id());
        });
        return logins.find(account.id());
    }
    private int endAll(String accountId) {
        jdbc.update("DELETE FROM portal_password_tickets WHERE account_id=?",accountId);
        return jdbc.update("DELETE FROM portal_sessions WHERE account_id=?",accountId);
    }

    // Administrator actions. Another administrator's login can never be changed from the console.

    public record TemporaryPassword(String temporaryPassword,Instant expiresAt) {
        @Override public String toString() { return "TemporaryPassword[expiresAt="+expiresAt+"]"; }
    }
    private record Target(String role,String email,boolean disabled) {}
    private Target member(String accountId,boolean lock) {
        var target=jdbc.query("SELECT role,email,disabled_at FROM portal_accounts WHERE id=?"+(lock?" FOR UPDATE":""),
                (r,n)->new Target(r.getString(1),r.getString(2),r.getTimestamp(3)!=null),accountId)
                .stream().findFirst().orElseThrow(()->error(HttpStatus.NOT_FOUND));
        if(!"member".equals(target.role())) throw error(HttpStatus.CONFLICT);
        return target;
    }
    private void resettable(String accountId,boolean lock) {
        if(member(accountId,lock).disabled()) throw error(HttpStatus.CONFLICT);
    }
    private String generate() {
        var value=new StringBuilder();
        for(int i=0;i<20;i++) {
            if(i>0 && i%5==0) value.append('-');
            value.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return value.toString();
    }
    public TemporaryPassword setTemporaryPassword(String accountId,HttpServletRequest request) {
        resettable(accountId,false);
        String password=generate(),hash=logins.hashing("temporary-password:"+accountId,()->passwords.encode(password));
        return tx.execute(s->{
            resettable(accountId,true);
            Instant now=Instant.now(),expires=now.plus(TEMPORARY);
            // The forgotten password stops working too, including on an older release still serving traffic.
            jdbc.update("UPDATE portal_accounts SET password_hash=?,temporary_password_hash=?,temporary_password_expires_at=? WHERE id=?",
                    logins.unusableHash(),hash,Timestamp.from(expires),accountId);
            int ended=endAll(accountId);
            int requests=jdbc.update("UPDATE password_reset_requests SET state='fulfilled',resolved_at=?,resolved_by=? WHERE account_id=? AND state='pending'",
                    Timestamp.from(now),audit.actor(request),accountId);
            audit.record(request,"account.temporary_password.set",accountId,
                    Map.of("expiresAt",expires.toString(),"sessionsEnded",ended,"resetRequested",requests>0));
            return new TemporaryPassword(password,expires);
        });
    }
    public void setMemberEmail(String accountId,String email,HttpServletRequest request) {
        String address=email==null || email.isBlank()?null:AccountService.email(email);
        tx.executeWithoutResult(s->{
            var before=member(accountId,true);
            saveEmail(accountId,address);
            audit.record(request,"account.email.set",accountId,
                    Map.of("previousEmail",Objects.toString(before.email(),""),"email",Objects.toString(address,"")));
        });
    }

    // Reset requests

    /**
     * Records at most one pending request per account. Known, unknown and repeated identifiers take the same path
     * and get the same answer. Only the shared limit is reported, because it says nothing about an account.
     */
    public void requestReset(String identifier) {
        String login=AccountService.normalize(identifier);
        var account=accounts.byLogin(login);
        String subject=PortalTokens.hash("password-reset:"+account.map(Account::username).orElse(login));
        tx.executeWithoutResult(s->{
            jdbc.queryForObject("SELECT name FROM coordination_locks WHERE name='authentication' FOR UPDATE",String.class);
            var now=Instant.now(); long time=now.toEpochMilli();
            jdbc.update("DELETE FROM password_reset_attempts WHERE attempted_at<=?",time-RESET_WINDOW_MS);
            if(jdbc.queryForObject("SELECT COUNT(*) FROM password_reset_attempts",Integer.class)>=60) throw error(HttpStatus.TOO_MANY_REQUESTS);
            boolean allowed=jdbc.queryForObject("SELECT COUNT(*) FROM password_reset_attempts WHERE subject_hash=?",Integer.class,subject)<3;
            jdbc.update("INSERT INTO password_reset_attempts(id,subject_hash,attempted_at) VALUES(?,?,?)",UUID.randomUUID().toString(),subject,time);
            String id=allowed?account.map(Account::id).orElse(""):"";
            int repeated=jdbc.update("UPDATE password_reset_requests SET last_requested_at=?,request_count=request_count+1 WHERE account_id=? AND state='pending'",
                    Timestamp.from(now),id);
            if(repeated==0) jdbc.update("INSERT INTO password_reset_requests(id,account_id,requested_at,last_requested_at) SELECT ?,id,?,? FROM portal_accounts WHERE id=?",
                    UUID.randomUUID().toString(),Timestamp.from(now),Timestamp.from(now),id);
        });
    }
    public List<Map<String,Object>> pendingResets() {
        return jdbc.queryForList("""
                SELECT r.id,r.account_id,r.requested_at,r.last_requested_at,r.request_count,
                       a.username,a.display_name,a.email,a.role,a.disabled_at
                  FROM password_reset_requests r JOIN portal_accounts a ON a.id=r.account_id
                 WHERE r.state='pending' ORDER BY r.requested_at,r.id LIMIT 200
                """);
    }
    public void dismissReset(String id,HttpServletRequest request) {
        tx.executeWithoutResult(s->{
            if(jdbc.update("UPDATE password_reset_requests SET state='dismissed',resolved_at=?,resolved_by=? WHERE id=? AND state='pending'",
                    Timestamp.from(Instant.now()),audit.actor(request),id)!=1) throw error(HttpStatus.NOT_FOUND);
            String account=jdbc.queryForObject("SELECT account_id FROM password_reset_requests WHERE id=?",String.class,id);
            audit.record(request,"password_reset.dismiss",account,Map.of("requestId",id));
        });
    }
}
