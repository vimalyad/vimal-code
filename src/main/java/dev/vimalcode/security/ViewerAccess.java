package dev.vimalcode.security;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a view-only administrator may open. Everything not listed is refused, so a new endpoint stays closed until it is
 * added here. Never list anything that returns captured prompts or replies, a key, or another person's sessions.
 */
public final class ViewerAccess {
    public static final String ROLE="viewer";
    /** Set on requests from a viewer, for the few pages that hide a field instead of refusing. */
    public static final String ATTRIBUTE="admin.viewer";
    private static final Set<String> READABLE=Set.of(
            "/admin/usage-overview","/admin/request-search","/admin/request-search/activity","/admin/sessions","/admin/metrics",
            "/admin/quota-usage","/admin/accounting","/admin/subscription-invoices","/admin/members","/admin/accounts",
            "/admin/key-requests","/admin/password-resets","/admin/virtual-key-requests","/admin/direct-api-keys","/admin/action-log",
            "/admin/status","/admin/operations","/admin/recovery","/admin/backup-capacity","/admin/routing","/admin/openai-api",
            "/admin/broker/state","/admin/broker/calls","/admin/broker/log",
            "/admin/api/profiles","/admin/api/member-keys","/admin/api/managed-keys","/admin/api/connectors");
    private static final Pattern PROFILE=Pattern.compile("/admin/api/profiles/[A-Za-z0-9_-]{1,36}(/keys)?");
    private ViewerAccess() {}
    public static boolean allows(String method,String path) {
        return "GET".equals(method) && (READABLE.contains(path) || PROFILE.matcher(path).matches());
    }
}
