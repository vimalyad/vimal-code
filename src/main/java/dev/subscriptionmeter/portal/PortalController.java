package dev.subscriptionmeter.portal;

import dev.subscriptionmeter.security.MemberService;
import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/portal/api")
public class PortalController {
    private final AccountService accounts;
    private final SessionService sessions;
    private final PortalAccessService access;
    private final AccountRecovery recovery;
    private final boolean secure;
    private final String mode;
    public PortalController(AccountService accounts,SessionService sessions,PortalAccessService access,AccountRecovery recovery,
            @Value("${meter.portal.secure-cookie:true}") boolean secure,@Value("${meter.mode}") String mode) {
        this.accounts=accounts;this.sessions=sessions;this.access=access;this.recovery=recovery;this.secure=secure;this.mode=mode;
    }
    public record Register(@NotBlank @Pattern(regexp="[A-Za-z0-9][A-Za-z0-9_.-]{2,39}") String username,@NotBlank @Size(max=300) String email,
                           @NotBlank @Size(max=55) String displayName,@Size(min=12,max=128) @NotNull String password) {
        @Override public String toString() { return "Register[username="+username+"]"; }
    }
    public record Login(@NotBlank @Size(max=300) String username,@NotNull @Size(min=1,max=128) String password) {
        @Override public String toString() { return "Login[]"; }
    }
    public record Forgot(@NotBlank @Size(max=300) String username) {}
    public record NewPassword(@NotNull @Size(min=12,max=128) String newPassword) {
        @Override public String toString() { return "NewPassword[]"; }
    }
    public record PasswordChange(@NotNull @Size(min=1,max=128) String currentPassword,@NotNull @Size(min=12,max=128) String newPassword) {
        @Override public String toString() { return "PasswordChange[]"; }
    }
    public record EmailChange(@NotBlank @Size(max=300) String email,@NotNull @Size(min=1,max=128) String currentPassword) {
        @Override public String toString() { return "EmailChange[]"; }
    }
    public record AccessRequest(@NotBlank @Size(max=500) String reason) {}
    private String accountId(HttpServletRequest req) { return (String)req.getAttribute(PortalAuthFilter.ACCOUNT); }
    private void setCookie(HttpServletResponse res,String value,long seconds) {
        res.addHeader("Set-Cookie",ResponseCookie.from(PortalAuthFilter.COOKIE,value).httpOnly(true).secure(secure)
                .sameSite("Strict").path("/").maxAge(seconds).build().toString());
        // Retire the previous cookie path so admin pages use the same account session.
        res.addHeader("Set-Cookie",ResponseCookie.from(PortalAuthFilter.COOKIE,"").httpOnly(true).secure(secure)
                .sameSite("Strict").path("/portal/api").maxAge(0).build().toString());
    }
    private void refreshCookie(HttpServletResponse res,String raw,long age){
        res.addHeader("Set-Cookie",ResponseCookie.from(PortalAuthFilter.REFRESH,raw).httpOnly(true).secure(secure)
                .sameSite("Strict").path("/portal/api").maxAge(age).build().toString());
    }
    private Map<String,Object> tokenResponse(SessionService.Tokens tokens,HttpServletResponse res){
        setCookie(res,tokens.access(),900);refreshCookie(res,tokens.refresh(),400L*86400);
        return Map.of("user",accounts.find(tokens.accountId()).profile(),"csrfToken",tokens.csrf(),"accessExpiresIn",900);
    }
    @PostMapping("/refresh") public Map<String,Object> refresh(HttpServletRequest req,HttpServletResponse res){
        return tokenResponse(sessions.renew(PortalAuthFilter.refreshCookie(req)),res);
    }
    private void ticketCookie(HttpServletResponse res,String raw,long age){
        res.addHeader("Set-Cookie",ResponseCookie.from(PortalAuthFilter.TICKET,raw).httpOnly(true).secure(secure)
                .sameSite("Strict").path("/portal/api/password").maxAge(age).build().toString());
    }
    /** A temporary password signs nobody in. It only opens the choose-a-new-password step. */
    private Map<String,Object> requirePassword(Account account,HttpServletRequest req,HttpServletResponse res) {
        String ticket=recovery.ticket(account);
        sessions.logout(PortalAuthFilter.cookie(req),PortalAuthFilter.refreshCookie(req));
        setCookie(res,"",0);refreshCookie(res,"",0);ticketCookie(res,ticket,900);
        var body=new LinkedHashMap<String,Object>();
        body.put("passwordChangeRequired",true);body.put("user",account.profile());body.put("csrfToken",PortalTokens.csrf(ticket));
        return body;
    }
    private Map<String,Object> signIn(Account account,HttpServletRequest req,HttpServletResponse res) {
        if(account.temporary()) return requirePassword(account,req,res);
        if("1".equals(req.getHeader("X-Portal-Persistent")))
            return tokenResponse(sessions.createPersistent(account,PortalAuthFilter.cookie(req),PortalAuthFilter.refreshCookie(req)),res);
        String raw=sessions.createLegacy(account,PortalAuthFilter.cookie(req),PortalAuthFilter.refreshCookie(req));
        setCookie(res,raw,43200);refreshCookie(res,"",0);
        return Map.of("user",account.profile(),"csrfToken",PortalTokens.csrf(raw));
    }
    @PostMapping(value="/register",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String,Object> register(@Valid @RequestBody Register body,HttpServletRequest req,HttpServletResponse res) {
        return signIn(accounts.register(body.username(),body.email(),body.displayName(),body.password()),req,res);
    }
    @PostMapping(value="/login",consumes=MediaType.APPLICATION_JSON_VALUE)
    public Map<String,Object> login(@Valid @RequestBody Login body,HttpServletRequest req,HttpServletResponse res) {
        return signIn(accounts.login(body.username(),body.password()),req,res);
    }
    /** The answer is the same whether or not the account exists. */
    @PostMapping(value="/password/forgot",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String,Boolean> forgot(@Valid @RequestBody Forgot body) {
        recovery.requestReset(body.username());return Map.of("received",true);
    }
    @PostMapping(value="/password/complete",consumes=MediaType.APPLICATION_JSON_VALUE)
    public Map<String,Object> complete(@Valid @RequestBody NewPassword body,HttpServletRequest req,HttpServletResponse res) {
        var account=recovery.completeReset(PortalAuthFilter.ticketCookie(req),req.getHeader("X-CSRF-Token"),body.newPassword());
        ticketCookie(res,"",0);
        return signIn(account,req,res);
    }
    @PostMapping(value="/account/password",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changePassword(@Valid @RequestBody PasswordChange body,HttpServletRequest req) {
        recovery.changePassword(accountId(req),body.currentPassword(),body.newPassword(),PortalAuthFilter.cookie(req));
    }
    @PostMapping(value="/account/email",consumes=MediaType.APPLICATION_JSON_VALUE)
    public Account.Profile changeEmail(@Valid @RequestBody EmailChange body,HttpServletRequest req) {
        return recovery.changeEmail(accountId(req),body.currentPassword(),body.email()).profile();
    }
    @GetMapping("/session") public Map<String,Object> session(HttpServletRequest req,HttpServletResponse res) {
        if(!sessions.persistent(PortalAuthFilter.cookie(req)))setCookie(res,PortalAuthFilter.cookie(req),43200);
        return Map.of("user",accounts.find(accountId(req)).profile(),"csrfToken",sessions.csrf(PortalAuthFilter.cookie(req)));
    }
    @PostMapping("/logout") public Map<String,Boolean> logout(HttpServletRequest req,HttpServletResponse res) {
        sessions.logout(PortalAuthFilter.cookie(req),PortalAuthFilter.refreshCookie(req));setCookie(res,"",0);refreshCookie(res,"",0);return Map.of("signedOut",true);
    }
    @GetMapping("/access") public Map<String,Object> access(HttpServletRequest req) {
        return Map.of("access",access.status(accountId(req)),"mode",mode);
    }
    @PostMapping(value="/key-requests",consumes=MediaType.APPLICATION_JSON_VALUE)
    public Map<String,Object> request(@Valid @RequestBody AccessRequest body,HttpServletRequest req) {
        access.request(accountId(req),body.reason());return access(req);
    }
    @PostMapping("/token") public MemberService.IssuedKey token(HttpServletRequest req) { return access.issue(accountId(req),false); }
    @PostMapping("/token/rotate") public MemberService.IssuedKey rotate(HttpServletRequest req) { return access.issue(accountId(req),true); }

    public record GatewayKeyInput(@NotBlank @Size(max=100) String label, @Null String preferredDeployment) {}

    @GetMapping("/gateway-keys")
    public Map<String,Object> gatewayKeys(HttpServletRequest req) {
        return access.gatewayKeys(accountId(req));
    }
    @PostMapping(value="/gateway-keys",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public MemberService.IssuedGatewayKey createGatewayKey(@Valid @RequestBody GatewayKeyInput body,HttpServletRequest req) {
        return access.createGatewayKey(accountId(req),body.label());
    }
    @PatchMapping(value="/gateway-keys/{keyId}",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateGatewayKey(@PathVariable String keyId,@Valid @RequestBody GatewayKeyInput body,HttpServletRequest req) {
        access.updateGatewayKey(accountId(req),keyId,body.label());
    }
    @PostMapping("/gateway-keys/{keyId}/rotate")
    public MemberService.IssuedGatewayKey rotateGatewayKey(@PathVariable String keyId,HttpServletRequest req) {
        return access.rotateGatewayKey(accountId(req),keyId);
    }
    @DeleteMapping("/gateway-keys/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeGatewayKey(@PathVariable String keyId,HttpServletRequest req) {
        access.revokeGatewayKey(accountId(req),keyId);
    }
}
