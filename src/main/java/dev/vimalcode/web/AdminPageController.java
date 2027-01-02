package dev.vimalcode.web;

import dev.vimalcode.portal.AccountRepository;
import dev.vimalcode.portal.PortalAuthFilter;
import dev.vimalcode.portal.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import dev.vimalcode.security.ViewerAccess;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** The dashboard document is private too, not just the APIs it calls. */
@RestController
public class AdminPageController {
    private final SessionService sessions;
    private final AccountRepository accounts;
    @Value("${meter.release:development}") private String release="development";
    public AdminPageController(SessionService sessions,AccountRepository accounts) {
        this.sessions=sessions;this.accounts=accounts;
    }
    @GetMapping({"/manage","/manage/"})
    public ResponseEntity<Resource> page(HttpServletRequest request) throws IOException {
        String accountId;
        try { accountId=sessions.authenticate(PortalAuthFilter.cookie(request)); }
        catch (ResponseStatusException expired) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create("/"))
                    .cacheControl(CacheControl.noStore()).build();
        }
        if (!accounts.byId(accountId).map(account->account.role().equals("admin") || account.role().equals(ViewerAccess.ROLE)).orElse(false))
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).cacheControl(CacheControl.noStore())
                .body(document());
    }
    private Resource document() throws IOException {
        Resource source=new ClassPathResource("admin/manage.html");
        if(!release.matches("[0-9a-f]{40}")) return source;
        String html;
        try(var input=source.getInputStream()) { html=new String(input.readAllBytes(),StandardCharsets.UTF_8); }
        // Built files are named after their content, so browsers keep them across releases. scripts/blue_green.py publishes both folders.
        String own="/assets/releases/"+release+"/";
        return new ByteArrayResource(html.replace("/assets/",own).replace(own+"react/","/assets/releases/shared/react/").getBytes(StandardCharsets.UTF_8));
    }
}
