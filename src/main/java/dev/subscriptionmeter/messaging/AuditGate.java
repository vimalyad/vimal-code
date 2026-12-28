package dev.subscriptionmeter.messaging;

import java.time.Duration;

/** Whether audit records may be written now. Waiting is only ever for a fresh check, never acceptance of an old one. */
interface AuditGate {
    boolean ready();
    /** Ready now, or as soon as a fresh check passes within `patience`. */
    boolean awaitReady(Duration patience);
    /** Reserves broker headroom for this many bytes, waiting the same way. */
    boolean awaitReserve(long bytes,Duration patience);
    String describe();
    AuditGate OPEN=new AuditGate(){
        public boolean ready(){return true;}
        public boolean awaitReady(Duration patience){return true;}
        public boolean awaitReserve(long bytes,Duration patience){return true;}
        public String describe(){return "open";}
    };
}
