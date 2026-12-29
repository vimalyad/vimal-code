package dev.vimalcode.limits;
import dev.vimalcode.domain.Member;

public interface RequestLimiter {
    Permit acquire(Member member);
    interface Permit extends AutoCloseable { @Override void close(); }
}
