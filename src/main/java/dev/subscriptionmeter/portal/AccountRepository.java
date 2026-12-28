package dev.subscriptionmeter.portal;

import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public interface AccountRepository {
    void add(Account account);
    /** Finds an enabled account by normalized username, or by email when the value contains @. */
    Optional<Account> byLogin(String login);
    Optional<Account> byId(String id);
    Account lock(String id);
    void lockEnabled(String id);
    boolean hasAdmin();
    /** Rejects a password check that was overtaken by a password change, a reset or a disabled login. */
    default void lockUnchanged(Account verified) {
        lockEnabled(verified.id());
        if(!lock(verified.id()).sameCredential(verified)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
