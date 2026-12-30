package dev.vimalcode.messaging;

import dev.vimalcode.audit.*;
import org.springframework.mock.web.*;
import dev.vimalcode.messaging.KafkaAuditSafetyGuard.Reason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** A pause leaves the last broker check out of date. Writes wait for the next check; they never use the old one. */
class AuditGuardWaitTest {
    static final Duration WAIT=Duration.ofSeconds(5);
    static KafkaAuditSafetyGuard guard(){return KafkaAuditSafetyGuard.withoutProbes();}
    static long millis(Runnable work){long start=System.nanoTime();work.run();return (System.nanoTime()-start)/1_000_000;}
    static void later(long delay,Runnable work){CompletableFuture.delayedExecutor(delay,TimeUnit.MILLISECONDS).execute(work);}

    @Test void aStaleCheckIsWaitedOutNotAccepted(){
        try(var guard=guard()){
            guard.passed(Duration.ofMillis(2600)); // the probe finished before a 2.6 s pause
            assertThat(guard.ready()).isFalse();
            assertThat(guard.reserve(1)).isFalse();
            later(300,()->guard.passed(Duration.ZERO));
            assertThat(millis(()->assertThat(guard.awaitReserve(1,WAIT)).isTrue())).isBetween(200L,3000L);
        }
    }
    @Test void aProbeThatTimedOutDuringThePauseIsAlsoWaitedOut(){
        try(var guard=guard()){
            guard.passed(Duration.ZERO);guard.failed(Reason.DEPENDENCY_UNAVAILABLE);
            assertThat(guard.ready()).isFalse();
            later(200,()->guard.passed(Duration.ZERO));
            assertThat(guard.awaitReady(WAIT)).isTrue();
        }
    }
    @Test void measuredProblemsRefuseAtOnce(){
        for(var reason:Reason.values()){
            if(reason==Reason.READY||reason==Reason.DEPENDENCY_UNAVAILABLE||reason==Reason.LEADER_UNAVAILABLE)continue;
            try(var guard=guard()){
                guard.passed(Duration.ZERO);guard.failed(reason);
                assertThat(millis(()->assertThat(guard.awaitReserve(1,WAIT)).as(reason.name()).isFalse())).isLessThan(500);
                assertThat(guard.describe()).contains(reason.name());
            }
        }
    }
    @Test void aProblemFoundWhileWaitingEndsTheWait(){
        try(var guard=guard()){
            guard.passed(Duration.ofSeconds(3));
            later(200,()->guard.failed(Reason.DISK_HEADROOM));
            assertThat(millis(()->assertThat(guard.awaitReady(WAIT)).isFalse())).isLessThan(2500);
        }
    }
    @Test void aRealOutageStillFailsClosedAndCostsOneWaitInTotal(){
        try(var guard=guard()){
            guard.failed(Reason.DEPENDENCY_UNAVAILABLE);
            var patience=Duration.ofMillis(600);
            assertThat(millis(()->assertThat(guard.awaitReserve(1,patience)).isFalse())).isBetween(500L,3000L);
            assertThat(millis(()->{for(int i=0;i<5;i++)assertThat(guard.awaitReserve(1,patience)).isFalse();})).isLessThan(500);
            guard.passed(Duration.ZERO); // recovery gives the next outage its own wait
            guard.failed(Reason.DEPENDENCY_UNAVAILABLE);
            assertThat(millis(()->assertThat(guard.awaitReady(patience)).isFalse())).isGreaterThan(500);
        }
    }
    @Test void manyWritersShareOneWaitAndAllRecover()throws Exception{
        try(var guard=guard();var threads=Executors.newVirtualThreadPerTaskExecutor()){
            guard.passed(Duration.ofSeconds(3));
            var results=new ArrayList<Future<Boolean>>();
            for(int i=0;i<200;i++)results.add(threads.submit(()->guard.awaitReserve(1024,WAIT)));
            later(300,()->guard.passed(Duration.ZERO));
            for(var result:results)assertThat(result.get(4,TimeUnit.SECONDS)).isTrue();
            guard.failed(Reason.DEPENDENCY_UNAVAILABLE);results.clear();
            long started=System.nanoTime();
            for(int i=0;i<200;i++)results.add(threads.submit(()->guard.awaitReserve(1024,Duration.ofMillis(600))));
            for(var result:results)assertThat(result.get(4,TimeUnit.SECONDS)).isFalse();
            assertThat((System.nanoTime()-started)/1_000_000).isLessThan(2500);
        }
    }
    @Test void oversizedWritesAreRefusedWithoutWaiting(){
        try(var guard=guard()){
            guard.passed(Duration.ZERO);
            assertThat(millis(()->assertThat(guard.awaitReserve(65L*1024*1024,WAIT)).isFalse())).isLessThan(500);
        }
    }
    @Test void thePublisherDeliversAfterAPauseAndExplainsARefusal(){
        var operation=new AuditOperation("r:RESULT","r","RESULT","2026-12-29T00:00:00Z",Map.of("state","complete"));
        try(var guard=guard();var producer=new MockProducer<>(true,null,new StringSerializer(),new ByteArraySerializer());
                var publisher=new KafkaAuditPublisher(producer,"audit",new SimpleMeterRegistry(),1,guard)){
            guard.passed(Duration.ofMillis(2600));
            later(300,()->guard.passed(Duration.ZERO));
            publisher.publish(List.of(operation));
            assertThat(producer.history()).hasSize(1);
            guard.failed(Reason.BACKLOG_LIMIT);
            assertThatThrownBy(()->publisher.publish(List.of(operation))).isInstanceOf(AuditUnavailableException.class)
                    .cause().hasMessageContaining("BACKLOG_LIMIT");
            assertThat(producer.history()).hasSize(1);
        }
    }

    private int request(KafkaAuditPublisher publisher)throws Exception {
        var filter=new GatewayAccessFilter(new KafkaAuditStore(publisher,null),new CredentialRedactor(),new SimpleMeterRegistry());
        var request=new MockHttpServletRequest("POST","/v1/messages");
        request.setServletPath("/v1/messages");
        var response=new MockHttpServletResponse();
        filter.doFilter(request,response,(req,res)->response.setStatus(204));
        return response.getStatus();
    }

    @Test void thirtySecondStallRecoversButLongerOutageFailsClosed()throws Exception {
        try(var stalled=guard();var unavailable=guard();
            var first=new MockProducer<>(true,null,new StringSerializer(),new ByteArraySerializer());
            var second=new MockProducer<>(true,null,new StringSerializer(),new ByteArraySerializer());
            var recovering=new KafkaAuditPublisher(first,"audit",new SimpleMeterRegistry(),1,stalled);
            var down=new KafkaAuditPublisher(second,"audit",new SimpleMeterRegistry(),1,unavailable);
            var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            stalled.failed(Reason.LEADER_UNAVAILABLE);
            unavailable.failed(Reason.DEPENDENCY_UNAVAILABLE);
            long start=System.nanoTime();
            var refusal=pool.submit(()->request(down));
            var admitted=pool.submit(()->request(recovering));
            var write=pool.submit(()->recovering.publish(List.of(new AuditOperation(
                    "r:RESULT","r","RESULT","2026-12-29T00:00:00Z",Map.of("state","complete")))));
            Thread.sleep(30000);
            assertThat(admitted.isDone()).isFalse();
            assertThat(write.isDone()).isFalse();
            stalled.passed(Duration.ZERO);
            assertThat(admitted.get(5,TimeUnit.SECONDS)).isEqualTo(204);
            write.get(5,TimeUnit.SECONDS);
            assertThat(first.history()).hasSize(2);
            assertThat(refusal.get(20,TimeUnit.SECONDS)).isEqualTo(503);
            assertThat(Duration.ofNanos(System.nanoTime()-start).toSeconds()).isBetween(44L,51L);
            assertThat(second.history()).isEmpty();
        }
    }
}
