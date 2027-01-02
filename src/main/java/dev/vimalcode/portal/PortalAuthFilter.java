package dev.vimalcode.portal;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import dev.vimalcode.security.ViewerAccess;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

@Component
@Order(10)
public class PortalAuthFilter extends OncePerRequestFilter {
    public static final String COOKIE="meter_session", REFRESH="meter_refresh", TICKET="meter_password_ticket", ACCOUNT="portal.account";
    private final SessionService sessions;
    private final AccountRepository accounts;
    public PortalAuthFilter(SessionService sessions,AccountRepository accounts) { this.sessions=sessions;this.accounts=accounts; }
    public static String cookie(HttpServletRequest req) {
        return cookie(req,COOKIE);
    }
    public static String refreshCookie(HttpServletRequest req){return cookie(req,REFRESH);}
    public static String ticketCookie(HttpServletRequest req){return cookie(req,TICKET);}
    private static String cookie(HttpServletRequest req,String name) {
        if(req.getCookies()==null) return null;
        return Arrays.stream(req.getCookies()).filter(c->c.getName().equals(name)).map(Cookie::getValue).findFirst().orElse(null);
    }
    protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws IOException,ServletException {
        String path=req.getServletPath();
        if(!path.startsWith("/portal/api/")) { chain.doFilter(req,res); return; }
        res.setHeader("Cache-Control","no-store");
        res.setHeader("X-Content-Type-Options","nosniff");
        boolean write=!Set.of("GET","HEAD","OPTIONS").contains(req.getMethod());
        // Custom headers require CORS preflight; no cross-origin access is enabled.
        if(write && (!"1".equals(req.getHeader("X-Portal-Request")) ||
                "cross-site".equals(req.getHeader("Sec-Fetch-Site")))) { reject(res,403); return; }
        // Completing a reset checks its own ticket and CSRF token. A ticket is never a session, so all other paths reject it.
        boolean publicAuth=Set.of("/portal/api/register","/portal/api/login","/portal/api/refresh",
                "/portal/api/password/forgot","/portal/api/password/complete").contains(path);
        if(!publicAuth) {
            String raw=cookie(req);
            try { req.setAttribute(ACCOUNT,sessions.authenticate(raw)); }
            catch(ResponseStatusException e) { reject(res,401); return; }
            if(write && !PortalTokens.equal(sessions.csrf(raw),req.getHeader("X-CSRF-Token"))) { reject(res,403); return; }
            // A view-only administrator changes nothing, not even their own account.
            if(write && !path.equals("/portal/api/logout") && accounts.byId((String)req.getAttribute(ACCOUNT))
                    .filter(account->ViewerAccess.ROLE.equals(account.role())).isPresent()) { reject(res,403); return; }
        }
        chain.doFilter(req,res);
    }
    private void reject(HttpServletResponse res,int status) throws IOException {
        res.setStatus(status);res.setContentType("application/json");
        res.getWriter().write("{\"error\":\""+(status==401?"Sign in required":"Request verification failed")+"\"}");
    }
}
