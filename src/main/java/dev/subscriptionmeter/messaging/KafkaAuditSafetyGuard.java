package dev.subscriptionmeter.messaging;

import org.apache.kafka.clients.admin.*;
import org.apache.kafka.common.*;
import org.apache.kafka.common.config.ConfigResource;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.time.Duration;

/** Fail-closed cached probes plus a bounded write reservation between disk probes. */
public final class KafkaAuditSafetyGuard implements AuditGate, AutoCloseable {
    /** Reason names are monitoring labels: append new ones, never rename. */
    public enum Reason { WARMING_UP,READY,TOPIC_PARTITIONS,RETENTION_POLICY,CONSUMER_WATERMARK,BACKLOG_LIMIT,DISK_HEADROOM,LOG_BUDGET,DEPENDENCY_UNAVAILABLE,WORKER_STALLED }
    /** Defaults: a burst may queue this many records; a worker that commits nothing for this long while records wait is stuck. */
    public static final long DEFAULT_MAX_BACKLOG=500_000,DEFAULT_STALL_SECONDS=120;

    /**
     * A backlog alone is not a fault: bursts queue records the worker drains a little later. What must stop admission is
     * a worker that no longer makes progress (dead, crash-looping on a record, or blocked on its database). Progress means
     * the committed offsets moved, or nothing was waiting. A very large backlog is still refused as a last bound.
     */
    static final class BacklogWatch {
        private final long maxBacklog,stallNanos;
        private boolean seen;
        private long lastCommitted,progressAt;
        BacklogWatch(long maxBacklog,long stallSeconds){
            if(maxBacklog<1||stallSeconds<1)throw new IllegalArgumentException("Invalid audit backlog bounds");
            this.maxBacklog=maxBacklog;this.stallNanos=TimeUnit.SECONDS.toNanos(stallSeconds);
        }
        /** Null when admission may continue. committed is the sum of committed offsets; nowNanos is monotonic. */
        Reason check(long backlog,long committed,long nowNanos){
            if(!seen||backlog==0||committed!=lastCommitted){seen=true;lastCommitted=committed;progressAt=nowNanos;}
            if(backlog>maxBacklog)return Reason.BACKLOG_LIMIT;
            if(nowNanos-progressAt>stallNanos)return Reason.WORKER_STALLED;
            return null;
        }
    }
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(KafkaAuditSafetyGuard.class);
    private static final long BURST_BYTES=64L*1024*1024,MIN_FREE=2L*1024*1024*1024,MAX_LOG=4096L*1024*1024; // admission stops at MAX_LOG-4*BURST_BYTES (3.75 GiB); bursts outran a 768 MiB budget
    private static final long WAIT_STEP_MILLIS=50;
    private final Admin admin;
    private final String topic,group;
    private final int partitions;
    private final ScheduledExecutorService probes=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).factory());
    private long checkedAt,reserved, measuredAt, logBytes=-1;
    private boolean safe,outage;
    private long outageAt;
    private final BacklogWatch backlogWatch;
    private volatile Reason reason=Reason.WARMING_UP;
    private volatile long backlog=-1;
    public KafkaAuditSafetyGuard(Admin admin,String topic,String group,int partitions){
        this(admin,topic,group,partitions,DEFAULT_MAX_BACKLOG,DEFAULT_STALL_SECONDS);
    }
    public KafkaAuditSafetyGuard(Admin admin,String topic,String group,int partitions,long maxBacklog,long stallSeconds){
        this(admin,topic,group,partitions,new BacklogWatch(maxBacklog,stallSeconds));
        probes.scheduleWithFixedDelay(this::probe,0,250,TimeUnit.MILLISECONDS);
    }
    private KafkaAuditSafetyGuard(Admin admin,String topic,String group,int partitions,BacklogWatch watch){
        this.admin=admin;this.topic=topic;this.group=group;this.partitions=partitions;this.backlogWatch=watch;
    }
    /** For tests: results come from passed() and failed(), not a broker. */
    static KafkaAuditSafetyGuard withoutProbes(){return new KafkaAuditSafetyGuard(null,"","",1,new BacklogWatch(1,1));}
    public synchronized boolean ready(){return safe&&System.nanoTime()-checkedAt<TimeUnit.SECONDS.toNanos(2);}
    /**
     * Waits for a fresh probe, for at most `patience`. A pause of this process (garbage collection, a busy host) leaves the
     * last probe out of date while the broker is healthy; the next one normally completes within a second. Never accepts
     * old data. Only a stale or failed probe is worth waiting for: a measured problem (disk, backlog, retention, stalled
     * worker) refuses at once. The wait is counted from when the outage began, so a real outage costs callers one wait
     * between them, not one each.
     */
    public boolean awaitReady(Duration patience){return await(this::ready,patience);}
    /** Like {@link #reserve(long)}, waiting for a fresh probe as {@link #awaitReady(Duration)} does. */
    public boolean awaitReserve(long bytes,Duration patience){
        if(bytes<0||bytes>BURST_BYTES)return false;
        return await(()->reserve(bytes),patience);
    }
    private boolean await(BooleanSupplier attempt,Duration patience){
        if(attempt.getAsBoolean())return true;
        long limit=waitUntil(patience);
        try{
            while(waitable()&&limit-System.nanoTime()>0){
                long slept=System.nanoTime();
                Thread.sleep(WAIT_STEP_MILLIS); // outside the monitor, so probes and other callers proceed
                long frozen=System.nanoTime()-slept-TimeUnit.MILLISECONDS.toNanos(WAIT_STEP_MILLIS);
                if(frozen>TimeUnit.MILLISECONDS.toNanos(500))limit+=frozen; // probes stood still too; do not count it
                if(attempt.getAsBoolean())return true;
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
        return false;
    }
    private synchronized boolean waitable(){return safe||reason==Reason.DEPENDENCY_UNAVAILABLE;}
    /** The end of the wait shared by everyone refused since the last good probe. */
    private synchronized long waitUntil(Duration patience){
        long now=System.nanoTime();
        if(!outage){outage=true;outageAt=now;LOG.warn("Audit admission waiting: {}",describe());}
        return outageAt+patience.toNanos();
    }
    /** For logs: why the guard refuses, and how old its last good probe is. */
    public synchronized String describe(){
        return "reason="+reason+", lastGoodCheckMs="+(checkedAt==0?"none":(System.nanoTime()-checkedAt)/1_000_000)+", reservedBytes="+reserved;
    }
    public Reason reason(){return reason;}
    /** Records published but not yet committed by the worker at the last probe; -1 before the first. */
    public long backlog(){return backlog;}
    public synchronized long logBytes(){return System.nanoTime()-measuredAt<TimeUnit.SECONDS.toNanos(2)?logBytes:-1;}
    private static void require(boolean condition,Reason reason){if(!condition)throw new GuardFailure(reason);}
    private static final class GuardFailure extends RuntimeException {final Reason reason;GuardFailure(Reason reason){this.reason=reason;}}
    /** Records a good probe; `age` is only for tests of an old one. */
    synchronized void passed(Duration age){
        if(outage)LOG.info("Audit admission resumed {} ms after the first refusal",(System.nanoTime()-outageAt)/1_000_000);
        safe=true;reason=Reason.READY;checkedAt=System.nanoTime()-age.toNanos();reserved=0;outage=false;
    }
    synchronized void failed(Reason next){safe=false;if(reason!=next)LOG.warn("Audit admission unavailable: {}",next);reason=next;}
    public synchronized boolean reserve(long bytes){
        if(!ready()||bytes<0||bytes>BURST_BYTES-reserved)return false;
        reserved+=bytes;return true;
    }
    private <T>T get(KafkaFuture<T> value)throws Exception{return value.get(2,TimeUnit.SECONDS);}
    private void probe(){
        try{
            var description=get(admin.describeTopics(List.of(topic)).allTopicNames()).get(topic);
            require(description.partitions().size()==partitions,Reason.TOPIC_PARTITIONS);
            Set<Integer> brokers=new HashSet<>();Map<TopicPartition,OffsetSpec> starts=new HashMap<>(),ends=new HashMap<>();
            for(var partition:description.partitions()){
                require(partition.leader()!=null&&partition.leader().id()>=0,Reason.TOPIC_PARTITIONS);
                brokers.add(partition.leader().id());var tp=new TopicPartition(topic,partition.partition());
                starts.put(tp,OffsetSpec.earliest());ends.put(tp,OffsetSpec.latest());
            }
            var resource=new ConfigResource(ConfigResource.Type.TOPIC,topic);
            var config=get(admin.describeConfigs(List.of(resource)).all()).get(resource);
            require("-1".equals(config.get("retention.ms").value())&&"-1".equals(config.get("retention.bytes").value())
                    &&"delete".equals(config.get("cleanup.policy").value()),Reason.RETENTION_POLICY);
            var committed=get(admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata());
            var earliest=get(admin.listOffsets(starts).all());var latest=get(admin.listOffsets(ends).all());
            long waiting=0,position=0;
            for(var tp:starts.keySet()){
                var offset=committed.get(tp);
                require(offset!=null&&offset.offset()>=earliest.get(tp).offset()&&offset.offset()<=latest.get(tp).offset(),Reason.CONSUMER_WATERMARK);
                waiting+=latest.get(tp).offset()-offset.offset();position+=offset.offset();
            }
            backlog=waiting;
            var stuck=backlogWatch.check(waiting,position,System.nanoTime());
            require(stuck==null,stuck);
            var directories=get(admin.describeLogDirs(brokers).allDescriptions());long bytes=0;
            for(var broker:directories.values())for(var directory:broker.values()){
                require(directory.error()==null&&directory.usableBytes().orElse(0)>=MIN_FREE,Reason.DISK_HEADROOM);
                for(var replica:directory.replicaInfos().values())bytes+=replica.size();
            }
            synchronized(this){logBytes=bytes;measuredAt=System.nanoTime();}
            // Headroom for two gateway colors and requests already in an acknowledgement window.
            require(bytes<=MAX_LOG-4*BURST_BYTES,Reason.LOG_BUDGET);
            passed(Duration.ZERO);
        }catch(InterruptedException e){Thread.currentThread().interrupt();failed(Reason.DEPENDENCY_UNAVAILABLE);}
        catch(GuardFailure e){failed(e.reason);}
        catch(Exception e){failed(Reason.DEPENDENCY_UNAVAILABLE);}
    }
    public void close(){probes.shutdownNow();}
}
