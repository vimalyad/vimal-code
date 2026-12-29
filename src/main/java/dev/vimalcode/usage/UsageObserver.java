package dev.vimalcode.usage;
import dev.vimalcode.domain.Usage;

public interface UsageObserver {
    void accept(byte[] bytes, int length);
    Usage snapshot();
    boolean complete();
    boolean error();
    default void finishJson() { }
}
