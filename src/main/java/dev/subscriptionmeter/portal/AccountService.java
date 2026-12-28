package dev.subscriptionmeter.portal;

import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AccountService {
    // ASCII only, so Java and database lowercasing always agree.
    private static final Pattern EMAIL=Pattern.compile("[a-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[a-z0-9-]+(\\.[a-z0-9-]+)+");
    private final AccountRepository accounts;
    private final PasswordHasher passwords;
    private final AuthThrottle throttle;
    private final String dummyHash;
    public AccountService(AccountRepository accounts,PasswordHasher passwords,AuthThrottle throttle) {
        this.accounts=accounts; this.passwords=passwords; this.throttle=throttle;
        dummyHash=passwords.encode(PortalTokens.generate());
    }
    static String normalize(String login) { return login.strip().toLowerCase(Locale.ROOT); }
    static String email(String value) {
        String email=normalize(value);
        if(email.length()>254 || !EMAIL.matcher(email).matches())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter a complete email address");
        return email;
    }
    /** A valid hash whose password nobody knows. */
    String unusableHash() { return dummyHash; }
    /** Runs password hashing within the shared attempt limits. */
    <T> T hashing(String subject,Supplier<T> work) {
        try(var permit=throttle.acquire(subject)) { return work.get(); }
        catch(RuntimeException e) { throw e; }
        catch(Exception e) { throw new IllegalStateException(e); }
    }
    public Account register(String username,String email,String name,String password) {
        String login=normalize(username),address=email(email);
        return hashing(login,()->{
            try {
                var account=new Account(UUID.randomUUID().toString(),login,name.strip(),passwords.encode(password),"member",address,null,null);
                accounts.add(account); return account;
            } catch(DuplicateKeyException e) { throw new ResponseStatusException(HttpStatus.CONFLICT,"Username or email unavailable"); }
        });
    }
    /** The result may carry a temporary password, which permits only choosing a new one. */
    public Account login(String identifier,String password) {
        String login=normalize(identifier);
        var found=accounts.byLogin(login);
        // The username is the one throttle subject, so an account's email does not add attempts.
        return hashing(found.map(Account::username).orElse(login),()->{
            // Exactly one hash comparison for unknown, normal, temporary and expired credentials.
            boolean valid=passwords.matches(password,found.map(a->a.temporary()?a.temporaryHash():a.passwordHash()).orElse(dummyHash));
            if(!valid || found.isEmpty() || (found.get().temporary() && !found.get().temporaryExpiresAt().isAfter(Instant.now())))
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid sign-in details");
            return found.get();
        });
    }
    public Account find(String id) {
        return accounts.byId(id).orElseThrow(()->new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }
}
