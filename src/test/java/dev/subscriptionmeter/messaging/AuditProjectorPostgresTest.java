package dev.subscriptionmeter.messaging;

import dev.subscriptionmeter.audit.AuditUnavailableException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.*;
import static org.assertj.core.api.Assertions.*;

/**
 * Projects the same records with the current projector and with {@link PreviousAuditProjector} and compares every row,
 * so either worker version can replay, or take over from, the other. Runs only against compose.audit-test.yaml.
 */
@EnabledIfEnvironmentVariable(named="AUDIT_INTEGRATION",matches="true")
class AuditProjectorPostgresTest {
    private static final List<String> TABLES=List.of("audit_operations","audit_payload_parts","requests","request_details","request_events","gateway_access");
    private static final Instant START=Instant.parse("2026-12-29T10:00:00.123456Z");
    private final AuditCodec codec=new AuditCodec();
    private final List<HikariHolder> open=new ArrayList<>();
    private record HikariHolder(com.zaxxer.hikari.HikariDataSource ds,String schema){}
    private JdbcTemplate admin;
    private String url;

    /** One worker database of its own: the projection tables and the admitted requests, nothing projected yet. */
    private final class Side {
        final com.zaxxer.hikari.HikariDataSource pool=new com.zaxxer.hikari.HikariDataSource();
        final JdbcTemplate jdbc;final AtomicInteger statements=new AtomicInteger();
        final Consumer<List<AuditEnvelope>> current,previous;
        Side()throws Exception{
            String schema="projector_"+UUID.randomUUID().toString().replace("-","");
            admin.execute("CREATE SCHEMA "+schema);
            pool.setJdbcUrl(url+(url.contains("?")?"&":"?")+"currentSchema="+schema);pool.setUsername("audit_test");pool.setPassword("local-integration-only");
            pool.setMaximumPoolSize(3);pool.setMinimumIdle(1);open.add(new HikariHolder(pool,schema));
            jdbc=new JdbcTemplate(pool);
            for(String file:List.of("src/main/resources/schema.sql","deploy/migrations/V003__audit_pipeline.sql","deploy/migrations/V018__audit_operations_incomplete_index.sql"))
                jdbc.execute(Files.readString(Path.of(file)));
            jdbc.update("INSERT INTO members(id,name,key_hash,key_prefix,active,rpm,concurrency_limit) VALUES('member','Test','hash','test',TRUE,20,2)");
            var counted=new AbstractDataSource(){
                public Connection getConnection()throws SQLException{
                    var real=pool.getConnection();
                    return (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
                        if(method.getName().equals("prepareStatement"))statements.incrementAndGet();
                        try{return method.invoke(real,args);}catch(InvocationTargetException e){throw e.getCause();}
                    });
                }
                public Connection getConnection(String user,String password)throws SQLException{return getConnection();}
            };
            var template=new JdbcTemplate(counted);var tx=new TransactionTemplate(new DataSourceTransactionManager(counted));
            current=new JdbcAuditProjector(template,tx,0,0)::acceptBatch;previous=new PreviousAuditProjector(template,tx,0,0)::acceptBatch;
        }
        void reset(Collection<String> requests){
            jdbc.execute("TRUNCATE audit_payload_parts,audit_operations,requests,request_details,request_events,gateway_access");
            for(String id:requests)jdbc.update("INSERT INTO requests(id,member_id,path,model,started_at) VALUES(?,'member','/v1/messages','model',?)",id,Timestamp.from(START));
        }
        /** Every column of every row; only the time of completion may differ between runs, so just its presence is kept. */
        Map<String,List<String>> rows(){
            var all=new LinkedHashMap<String,List<String>>();
            for(String table:TABLES)all.put(table,jdbc.query("SELECT * FROM "+table,(rs,n)->{
                var row=new StringBuilder();var meta=rs.getMetaData();
                for(int i=1;i<=meta.getColumnCount();i++){
                    Object value=rs.getObject(i);
                    row.append(meta.getColumnName(i)).append('=').append(meta.getColumnName(i).equals("completed_at")?value!=null:value).append('|');
                }
                return row.toString();
            }).stream().sorted().toList());
            return all;
        }
    }
    @BeforeEach void connect(){
        url=System.getenv().getOrDefault("AUDIT_TEST_JDBC_URL","jdbc:postgresql://127.0.0.1:25432/audit_test");
        if(!url.startsWith("jdbc:postgresql://127.0.0.1:25432/"))throw new IllegalArgumentException("Only isolated audit-test PostgreSQL is allowed");
        admin=new JdbcTemplate(new DriverManagerDataSource(url,"audit_test","local-integration-only"));
    }
    @AfterEach void cleanup(){for(var side:open){side.ds().close();admin.execute("DROP SCHEMA "+side.schema()+" CASCADE");}}

    private AuditEnvelope whole(String request,String kind,String suffix,Map<String,Object> fields){return parts(request,kind,suffix,fields).getFirst();}
    private List<AuditEnvelope> parts(String request,String kind,String suffix,Map<String,Object> fields){
        var out=new ArrayList<AuditEnvelope>();
        codec.split(new AuditOperation(request+":"+kind+suffix,request,kind,START.plusMillis(suffix.length()*7L).toString(),fields)).forEach(out::add);
        return out;
    }
    private static Map<String,Object> context(){
        return new HashMap<>(Map.of("started_at",START.toString(),"method","POST","path","/v1/messages","peer_address","localhost","protocol","HTTP/1.1","member_id","member","headers","{}"));
    }
    private List<AuditEnvelope> begin(String request,String body){
        var m=context();m.put("mode","subscription");m.put("query",null);m.put("body",body);return parts(request,"BEGIN","",m);
    }
    private AuditEnvelope event(String request,int sequence,String data){
        return whole(request,"EVENT",":"+sequence,Map.of("started_at",START.toString(),"sequence",sequence,"elapsed_ms",sequence*3,"type","delta","data",data,"truncated",false));
    }
    private List<AuditEnvelope> finish(String request,String state,int events,String response){
        var m=new HashMap<String,Object>();
        m.put("capture_state",state);m.put("response_headers","{\"a\":\"b\"}");m.put("response_body",response);m.put("response_bytes",90);m.put("captured_bytes",80);
        m.put("request_bytes",70);m.put("event_count",events);m.put("truncated",false);m.put("upstream_headers_ms",null);m.put("first_byte_ms",5);
        m.put("error_type","");m.put("error_message",null);return parts(request,"FINISH","",m);
    }
    private AuditEnvelope result(String request,String state){
        var m=new HashMap<String,Object>(Map.of("state",state,"status",200,"duration_ms",42,"input",17,"output",23,"cache_creation",5,"cache_read",9,
                "seen",true,"components",Map.of("input_tokens",17,"output_tokens",23),"complete",true));m.put("upstream_id",null);
        return whole(request,"RESULT","",m);
    }
    private AuditEnvelope access(String request){var m=context();m.put("status",200);m.put("elapsed_ms",44);m.put("query","a=1");return whole(request,"ACCESS","",m);}

    /** Interleaved requests: one- and three-part bodies, a two-part response, awkward text, partial captures and an unread request. */
    private List<AuditEnvelope> stream(){
        var a=new ArrayList<AuditEnvelope>();var b=new ArrayList<AuditEnvelope>();var c=new ArrayList<AuditEnvelope>();
        a.addAll(begin("a","{\"text\":\"short \\\\ \\\" 🌏 $1\"}"));
        a.add(whole("a","HEADERS","",Map.of("response_headers","{}","upstream_headers_ms",11,"streaming",true)));
        for(int i=1;i<=9;i++)a.add(event("a",i,i==4?"":"{\"n\":"+i+",\"t\":\"é\u2028漢\"}"));
        a.addAll(finish("a","complete",9,""));a.add(result("a","complete"));a.add(access("a"));
        b.addAll(begin("b","large body 🌏 ".repeat(32000)));b.add(event("b",1,"x".repeat(100_000)));
        b.addAll(finish("b","disconnected",7,"response ".repeat(30000)));b.add(result("b","disconnected"));b.add(access("b"));
        c.addAll(begin("c",""));c.addAll(finish("c","complete",0,"{}"));c.add(result("c","complete"));
        assertThat(b.stream().mapToInt(AuditEnvelope::parts).max().orElse(0)).isGreaterThanOrEqualTo(3);
        var out=new ArrayList<AuditEnvelope>();var lanes=List.of(a.iterator(),b.iterator(),c.iterator());var random=new Random(7);
        while(lanes.stream().anyMatch(Iterator::hasNext)){var lane=lanes.get(random.nextInt(3));if(lane.hasNext())out.add(lane.next());}
        return out;
    }
    private static void project(Consumer<List<AuditEnvelope>> projector,List<AuditEnvelope> records,int batch){
        for(int i=0;i<records.size();i+=batch)projector.accept(records.subList(i,Math.min(records.size(),i+batch)));
    }
    private static final List<String> REQUESTS=List.of("a","b","c");

    @Test void sameRecordsGiveTheSameRowsInEveryBatchSizeAndOnReplay()throws Exception{
        var records=stream();var side=new Side();
        side.reset(REQUESTS);project(side.previous,records,1);var expected=side.rows();
        assertThat(expected.get("audit_operations")).hasSize((int)records.stream().map(AuditEnvelope::operationId).distinct().count()).allMatch(row->row.contains("completed=true")&&row.contains("completed_at=true"));
        assertThat(expected.get("audit_payload_parts")).isEmpty();assertThat(expected.get("request_events")).hasSize(10);assertThat(expected.get("request_details")).hasSize(3);
        for(int batch:List.of(1,5,256)){
            side.reset(REQUESTS);project(side.current,records,batch);
            assertThat(side.rows()).as("batch %d",batch).isEqualTo(expected);
            project(side.current,records,batch);assertThat(side.rows()).as("whole topic replayed, batch %d",batch).isEqualTo(expected);
            project(side.previous,records,batch);assertThat(side.rows()).as("replayed by the previous worker").isEqualTo(expected);
        }
        // Every record delivered twice in a row, inside one transaction.
        side.reset(REQUESTS);var twice=new ArrayList<AuditEnvelope>();for(var e:records){twice.add(e);twice.add(e);}
        project(side.current,twice,256);assertThat(side.rows()).isEqualTo(expected);
    }
    /** At every record: one worker commits up to there and dies before committing its offset, the other repeats some and goes on. */
    @Test void eitherWorkerTakesOverAtAnyRecord()throws Exception{
        var records=stream();var side=new Side();side.reset(REQUESTS);project(side.previous,records,256);var expected=side.rows();
        boolean unfinishedSeen=false;
        for(int cut=0;cut<=records.size();cut++)for(boolean upgrade:List.of(true,false)){
            var first=upgrade?side.previous:side.current;var second=upgrade?side.current:side.previous;
            side.reset(REQUESTS);project(first,records.subList(0,cut),4);
            unfinishedSeen|=!side.rows().get("audit_payload_parts").isEmpty();
            project(second,records.subList(Math.max(0,cut-cut%4-4),records.size()),4);
            assertThat(side.rows()).as("cut %d, %s",cut,upgrade?"previous to current":"current to previous").isEqualTo(expected);
        }
        assertThat(unfinishedSeen).as("some cuts leave a half-finished operation").isTrue();
    }
    @Test void refusesTheSameRecordsForTheSameReasonAndLeavesNothingBehind()throws Exception{
        var old=new Side();var now=new Side();
        var good=event("a",1,"{}");var body=begin("a","text").getFirst();var large=begin("b","y".repeat(500_000));
        String otherSha=AuditCodec.digest("other".getBytes());
        Function<AuditEnvelope,AuditEnvelope> badSum=e->copy(e,e.requestId(),e.kind(),e.payloadBytes(),otherSha,e.data());
        String corrupted=Base64.getEncoder().encodeToString("x".repeat(good.payloadBytes()).getBytes());
        var cases=new LinkedHashMap<String,List<AuditEnvelope>>();
        cases.put("bad checksum",List.of(badSum.apply(good)));
        cases.put("changed data",List.of(copy(good,"a","EVENT",good.payloadBytes(),good.sha256(),corrupted)));
        cases.put("wrong size",List.of(copy(good,"a","EVENT",good.payloadBytes()+1,good.sha256(),good.data())));
        cases.put("not base64",List.of(copy(good,"a","EVENT",good.payloadBytes(),good.sha256(),"***")));
        cases.put("same identity, other checksum",List.of(body,good,badSum.apply(good)));
        cases.put("same identity, other request",List.of(good,copy(good,"b","EVENT",good.payloadBytes(),good.sha256(),good.data())));
        cases.put("same identity, other kind",List.of(good,copy(good,"a","ACCESS",good.payloadBytes(),good.sha256(),good.data())));
        cases.put("same identity, other size",List.of(good,copy(good,"a","EVENT",good.payloadBytes()+1,good.sha256(),good.data())));
        cases.put("same identity, more parts",List.of(copy(large.getFirst(),"b","BEGIN",large.getFirst().payloadBytes(),otherSha,large.getFirst().data()),large.getFirst()));
        cases.put("bad checksum in last of several parts",replaceLast(large,copy(large.getLast(),"b","BEGIN",large.getLast().payloadBytes(),large.getLast().sha256(),flip(large.getLast().data()))));
        cases.put("headers before begin",List.of(whole("a","HEADERS","",Map.of("response_headers","{}","upstream_headers_ms",1))));
        cases.put("finish before begin",finish("a","complete",0,""));
        cases.put("missing event",List.of(body,event("a",2,"{}"),finish("a","complete",1,"").getFirst()));
        cases.put("result without admission",List.of(result("unknown","complete")));
        cases.put("unknown kind",List.of(whole("a","BAD","",Map.of())));
        cases.put("event under a second identity",List.of(good,new AuditEnvelope(1,"a:EVENT:other","a","EVENT",good.observedAt(),0,1,good.payloadBytes(),good.sha256(),good.data())));
        for(var entry:cases.entrySet())for(boolean oneBatch:List.of(true,false)){
            var failures=new ArrayList<String>();var states=new ArrayList<Map<String,List<String>>>();
            for(var side:List.of(old,now)){
                side.reset(REQUESTS);side.current.accept(List.of(access("c")));   // earlier work that must survive the failure
                var before=side.rows();
                var error=catchThrowable(()->project(side==old?side.previous:side.current,entry.getValue(),oneBatch?256:1));
                assertThat(error).as(entry.getKey()).isInstanceOf(RuntimeException.class);
                if(oneBatch)assertThat(side.rows()).as("%s rolls back the whole batch",entry.getKey()).isEqualTo(before);
                failures.add(error.getClass().getName()+":"+(error instanceof AuditUnavailableException?error.getMessage():""));states.add(side.rows());
            }
            assertThat(failures.get(1)).as(entry.getKey()).isEqualTo(failures.get(0));
            assertThat(states.get(1)).as(entry.getKey()).isEqualTo(states.get(0));
        }
        // A completed operation is recognised by its identity; both versions skip the repeat without reading its data.
        for(var side:List.of(old,now)){
            side.reset(REQUESTS);var project=side==old?side.previous:side.current;project.accept(List.of(good));var before=side.rows();
            project.accept(List.of(copy(good,"a","EVENT",good.payloadBytes(),good.sha256(),corrupted)));assertThat(side.rows()).isEqualTo(before);
        }
    }
    private static AuditEnvelope copy(AuditEnvelope e,String request,String kind,int bytes,String sha,String data){
        return new AuditEnvelope(1,e.operationId(),request,kind,e.observedAt(),e.part(),e.parts(),bytes,sha,data);
    }
    private static List<AuditEnvelope> replaceLast(List<AuditEnvelope> list,AuditEnvelope last){var out=new ArrayList<>(list);out.set(out.size()-1,last);return out;}
    private static String flip(String data){return (data.charAt(0)=='A'?'B':'A')+data.substring(1);}

    /** Two workers briefly alive at once: the second waits for the first's transaction, then repeats or skips its record. */
    @Test void overlappingWorkersApplyARecordOnce()throws Exception{
        var side=new Side();var record=event("a",1,"{}");
        for(boolean firstIsPrevious:List.of(true,false))for(boolean firstCommits:List.of(true,false)){
            side.reset(REQUESTS);
            var tx=new TransactionTemplate(new DataSourceTransactionManager(side.pool));var jdbc=new JdbcTemplate(side.pool);
            Consumer<List<AuditEnvelope>> first=firstIsPrevious?new PreviousAuditProjector(jdbc,tx,0,0)::acceptBatch:new JdbcAuditProjector(jdbc,tx,0,0)::acceptBatch;
            var second=firstIsPrevious?side.current:side.previous;
            try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
                var waiting=new CompletableFuture<Future<?>>();
                tx.executeWithoutResult(status->{
                    first.accept(List.of(record));                                 // joins this open transaction
                    var other=executor.submit(()->second.accept(List.of(record)));waiting.complete(other);
                    assertThatThrownBy(()->other.get(500,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                    if(!firstCommits)status.setRollbackOnly();
                });
                waiting.get().get(10,TimeUnit.SECONDS);
            }
            assertThat(side.rows().get("request_events")).hasSize(1);assertThat(side.rows().get("audit_operations")).hasSize(1).allMatch(row->row.contains("completed=true"));
        }
    }
    @Test void expiryStillLeavesATombstoneAndNothingElse()throws Exception{
        var side=new Side();side.reset(REQUESTS);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(side.pool));
        var old=new AuditOperation("a:ACCESS","a","ACCESS",Instant.now().minus(Duration.ofDays(31)).toString(),context());
        var record=codec.split(old).iterator().next();
        var projector=new JdbcAuditProjector(side.jdbc,tx,30,90);projector.accept(record);projector.accept(record);
        assertThat(side.rows().get("gateway_access")).isEmpty();
        assertThat(side.rows().get("audit_operations")).hasSize(1).allMatch(row->row.contains("completed=true")&&row.contains("discard_reason=retention_expired"));
    }
    @Test void aNewWholeEventNeedsOnlyItsRecordAndItsRow()throws Exception{
        var side=new Side();side.reset(REQUESTS);
        side.statements.set(0);side.previous.accept(List.of(event("a",1,"{}")));int before=side.statements.get();
        side.statements.set(0);side.current.accept(List.of(event("a",2,"{}")));
        assertThat(side.statements.get()).isEqualTo(2);assertThat(before).isEqualTo(9);
        assertThat(side.rows().get("audit_payload_parts")).isEmpty();
    }
}
