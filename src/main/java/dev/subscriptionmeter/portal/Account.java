package dev.subscriptionmeter.portal;

import java.time.Instant;
import java.util.Objects;

public record Account(String id, String username, String displayName, String passwordHash, String role,
                      String email, String temporaryHash, Instant temporaryExpiresAt) {
    public Account(String id,String username,String displayName,String passwordHash,String role) {
        this(id,username,displayName,passwordHash,role,null,null,null);
    }
    /** An administrator set a temporary password that has not been replaced yet. It may already have expired. */
    public boolean temporary() { return temporaryHash!=null; }
    boolean sameCredential(Account other) {
        return passwordHash.equals(other.passwordHash) && Objects.equals(temporaryHash,other.temporaryHash);
    }
    public Profile profile() { return new Profile(id,username,displayName,role,email); }
    public record Profile(String id,String username,String displayName,String role,String email) {}
    @Override public String toString() { return "Account[id="+id+"]"; }
}
