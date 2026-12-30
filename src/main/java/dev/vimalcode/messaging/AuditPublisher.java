package dev.vimalcode.messaging;

import java.util.List;

public interface AuditPublisher {
    /** Returns only after every part has been acknowledged; throws on uncertainty. */
    void publish(List<AuditOperation> operations);
    /** Revalidate ownership after any wait for storage and before submitting a terminal result. */
    default void publishChecked(List<AuditOperation> operations,Runnable check) {
        check.run();
        publish(operations);
    }
}
