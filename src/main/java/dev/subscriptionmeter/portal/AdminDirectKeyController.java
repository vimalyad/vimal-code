package dev.subscriptionmeter.portal;

import dev.subscriptionmeter.audit.CredentialRedactor;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Administration only through the verified administrator session and CSRF filter. */
@RestController
@RequestMapping(AdminDirectKeyController.PATH)
public class AdminDirectKeyController {
    public static final String PATH = "/admin/direct-api-keys";
    private final AdminDirectKeys keys;
    private final CredentialRedactor redact;

    public AdminDirectKeyController(AdminDirectKeys keys, CredentialRedactor redact) {
        this.keys = keys;
        this.redact = redact;
    }

    @GetMapping
    public List<AdminDirectKeys.Metadata> list(HttpServletRequest request) {
        actor(request);
        return keys.list();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> issue(HttpServletRequest request) throws IOException {
        String actor = actor(request);
        var body = VirtualKeyRequestController.object(request);
        var field = body.path("name");
        if (!field.isString()) throw VirtualKeyRequestController.invalid();
        String name = field.asString().strip();
        if (name.isBlank() || name.length() > 100 || name.chars().anyMatch(Character::isISOControl)
                || !name.equals(redact.text(name))) throw VirtualKeyRequestController.invalid();
        var limits = VirtualKeyRequestController.limits(body, true, 1);
        if (limits.allowedModels().stream().anyMatch(m -> !m.equals(redact.text(m))))
            throw VirtualKeyRequestController.invalid();
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(Map.of("key", keys.issue(actor, name, limits, request)));
    }

    @PostMapping("/{id}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable String id, HttpServletRequest request) {
        actor(request);
        if (!id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        keys.revoke(id, request);
    }

    private static String actor(HttpServletRequest request) {
        if (request.getAttribute(PortalAuthFilter.ACCOUNT) instanceof String id) return id;
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> error(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("error", ex.getReason() == null ? "Request failed" : ex.getReason()));
    }
}
