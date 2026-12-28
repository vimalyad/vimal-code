package dev.subscriptionmeter.web;

import dev.subscriptionmeter.portal.AccountRecovery;
import dev.subscriptionmeter.portal.PortalAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/admin")
public class AccountRecoveryController {
    private final AccountRecovery recovery;
    public AccountRecoveryController(AccountRecovery recovery) { this.recovery=recovery; }
    // These changes need a named administrator. The bootstrap credential identifies nobody.
    private void requireAdministrator(HttpServletRequest request) {
        if(!(request.getAttribute(PortalAuthFilter.ACCOUNT) instanceof String)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
    public record Email(@Size(max=300) String email) {}
    @PutMapping("/accounts/{id}/email") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void email(@PathVariable String id,@Valid @RequestBody Email body,HttpServletRequest request) {
        requireAdministrator(request);
        recovery.setMemberEmail(id,body.email(),request);
    }
    /** The only response that ever contains the temporary password. */
    @PostMapping("/accounts/{id}/temporary-password")
    public AccountRecovery.TemporaryPassword temporaryPassword(@PathVariable String id,HttpServletRequest request) {
        requireAdministrator(request);
        return recovery.setTemporaryPassword(id,request);
    }
    @GetMapping("/password-resets") public List<Map<String,Object>> resets(HttpServletRequest request) {
        requireAdministrator(request);
        return recovery.pendingResets();
    }
    @PostMapping("/password-resets/{id}/dismiss") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void dismiss(@PathVariable String id,HttpServletRequest request) {
        requireAdministrator(request);
        recovery.dismissReset(id,request);
    }
}
