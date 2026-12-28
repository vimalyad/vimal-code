package dev.subscriptionmeter;

import dev.subscriptionmeter.portal.*;
import dev.subscriptionmeter.security.*;
import jakarta.servlet.http.Cookie;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** Sign-in identifiers, temporary passwords, reset requests and password changes over HTTP. */
@SpringBootTest(properties={"spring.sql.init.mode=always","spring.datasource.username=${RECOVERY_TEST_DB_USER:sa}","spring.datasource.password=",
        "meter.audit.timescale-enabled=false","meter.mode=subscription"})
class AccountRecoveryTest {
    private static final String ADMIN="test-admin-"+UUID.randomUUID(), PASSWORD="a strong test password", NEXT="another strong password";
    private static final JsonMapper JSON=JsonMapper.builder().build();
    @DynamicPropertySource static void settings(DynamicPropertyRegistry r) throws Exception {
        Path dir=Files.createTempDirectory("recovery-test-");
        Files.writeString(dir.resolve("admin"),ADMIN);Files.writeString(dir.resolve("metrics"),"metrics-"+UUID.randomUUID());Files.writeString(dir.resolve("upstream"),"");
        r.add("meter.admin-token-file",()->dir.resolve("admin").toString());
        r.add("meter.metrics-token-file",()->dir.resolve("metrics").toString());
        r.add("meter.upstream-token-file",()->dir.resolve("upstream").toString());
        // Set RECOVERY_TEST_JDBC_URL to a disposable local PostgreSQL database to run the same checks there.
        String url=System.getenv().getOrDefault("RECOVERY_TEST_JDBC_URL","jdbc:h2:mem:recovery;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        if(!url.startsWith("jdbc:h2:mem:") && !url.startsWith("jdbc:postgresql://127.0.0.1:")) throw new IllegalArgumentException("Local databases only");
        r.add("spring.datasource.url",()->url);
    }
    @Autowired WebApplicationContext context;
    @Autowired PortalAuthFilter portalFilter;
    @Autowired AdminAuthFilter adminFilter;
    @Autowired JdbcTemplate jdbc;
    @Autowired MemberService members;
    @Autowired AccountRepository accounts;
    @Autowired SessionService sessions;
    @Autowired AccountService logins;
    MockMvc mvc;
    record User(String id,String username,String email,Cookie[] cookies,String csrf) {}
    User admin;

    @BeforeEach void setup() throws Exception {
        mvc=MockMvcBuilders.webAppContextSetup(context).addFilters(portalFilter,adminFilter).build();
        clearLimits();
        admin=register();
        jdbc.update("UPDATE portal_accounts SET role='admin' WHERE id=?",admin.id());
    }
    @AfterEach void demote() { jdbc.update("UPDATE portal_accounts SET role='member' WHERE role='admin'"); }
    void clearLimits() { jdbc.update("DELETE FROM auth_attempts");jdbc.update("DELETE FROM password_reset_attempts"); }

    MockHttpServletResponse call(HttpMethod method,String path,User user,Object body) throws Exception {
        var call=request(method,path).servletPath(path).header("X-Portal-Request","1").header("X-Portal-Persistent","1")
                .contentType("application/json").content(JSON.writeValueAsString(body));
        if(user!=null) call.cookie(user.cookies()).header("X-CSRF-Token",user.csrf());
        return mvc.perform(call).andReturn().getResponse();
    }
    MockHttpServletResponse post(String path,User user,Object body) throws Exception { return call(HttpMethod.POST,path,user,body); }
    JsonNode json(MockHttpServletResponse response) throws Exception { return JSON.readTree(response.getContentAsString()); }
    User user(MockHttpServletResponse response) throws Exception {
        var user=json(response).path("user");
        var live=Arrays.stream(response.getCookies()).filter(c->c.getMaxAge()>0).toArray(Cookie[]::new);
        return new User(user.path("id").asString(),user.path("username").asString(),user.path("email").asString(),live,json(response).path("csrfToken").asString());
    }
    MockHttpServletResponse registration(String username,String email) throws Exception {
        return post("/portal/api/register",null,Map.of("username",username,"email",email,"displayName","Tester","password",PASSWORD));
    }
    User register() throws Exception {
        String name="u"+UUID.randomUUID().toString().replace("-","").substring(0,12);
        var response=registration(name,name+"@example.test");
        assertThat(response.getStatus()).isEqualTo(201);
        return user(response);
    }
    MockHttpServletResponse login(String identifier,String password) throws Exception {
        return post("/portal/api/login",null,Map.of("username",identifier,"password",password));
    }
    int session(User user) throws Exception { return call(HttpMethod.GET,"/portal/api/session",user,Map.of()).getStatus(); }
    String temporary(User target) throws Exception {
        var response=post("/admin/accounts/"+target.id()+"/temporary-password",admin,Map.of());
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(Instant.parse(json(response).path("expiresAt").asString())).isBetween(Instant.now().plusSeconds(86300),Instant.now().plusSeconds(86401));
        return json(response).path("temporaryPassword").asString();
    }
    List<Map<String,Object>> requests(User user) {
        return jdbc.queryForList("SELECT * FROM password_reset_requests WHERE account_id=? ORDER BY requested_at",user.id());
    }
    MockHttpServletResponse forgot(String identifier) throws Exception { return post("/portal/api/password/forgot",null,Map.of("username",identifier)); }

    @Test void eitherIdentifierSignsInWithoutCaseOrSpacing() throws Exception {
        var user=register();
        for(String identifier:List.of(user.username(),user.username().toUpperCase(Locale.ROOT),user.email()," "+user.email().toUpperCase(Locale.ROOT)+" ")) {
            var response=login(identifier,PASSWORD);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(user(response).id()).isEqualTo(user.id());
        }
    }
    @Test void emailsAreNormalizedUniqueAndSeparateFromUsernames() throws Exception {
        var user=register(); String other="o"+user.username().substring(1);
        var created=registration(other,"  "+other.toUpperCase(Locale.ROOT)+"@Example.TEST ");
        assertThat(user(created).email()).isEqualTo(other+"@example.test");
        assertThat(registration("fresh-name",user.email().toUpperCase(Locale.ROOT)).getStatus()).isEqualTo(409);
        assertThat(registration(user.username().toUpperCase(Locale.ROOT),"unused@example.test").getStatus()).isEqualTo(409);
        assertThat(registration(user.email(),"unused@example.test").getStatus()).as("a username cannot look like an email").isEqualTo(400);
        for(String bad:List.of("missing-at.example.test","a@b","two@@example.test","spa ce@example.test","é@example.test"))
            assertThat(registration("fresh-name",bad).getStatus()).as(bad).isEqualTo(400);
        assertThat(post("/portal/api/register",null,Map.of("username","fresh-name","displayName","Tester","password",PASSWORD)).getStatus()).isEqualTo(400);
        assertThatThrownBy(()->jdbc.update("UPDATE portal_accounts SET email='Upper@example.test' WHERE id=?",user.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
    @Test void accountsWithoutEmailKeepWorkingAndCanAddOne() throws Exception {
        var first=register();var second=register();
        jdbc.update("UPDATE portal_accounts SET email=NULL WHERE id IN (?,?)",first.id(),second.id());
        var user=user(login(first.username(),PASSWORD));
        assertThat(json(call(HttpMethod.GET,"/portal/api/session",user,Map.of())).path("user").path("email").isNull()).isTrue();
        assertThat(login(second.username(),PASSWORD).getStatus()).isEqualTo(200);
        String path="/portal/api/account/email";
        assertThat(post(path,user,Map.of("email",first.email(),"currentPassword","wrong password")).getStatus()).isEqualTo(422);
        assertThat(post(path,user,Map.of("email","nope","currentPassword",PASSWORD)).getStatus()).isEqualTo(400);
        assertThat(post(path,user,Map.of("email",admin.email().toUpperCase(Locale.ROOT),"currentPassword",PASSWORD)).getStatus()).isEqualTo(409);
        var saved=post(path,user,Map.of("email"," New-"+first.email().toUpperCase(Locale.ROOT),"currentPassword",PASSWORD));
        assertThat(json(saved).path("email").asString()).isEqualTo("new-"+first.email());
        assertThat(session(user)).isEqualTo(200);
        assertThat(login("new-"+first.email(),PASSWORD).getStatus()).isEqualTo(200);
    }
    @Test void unknownAccountsAndWrongPasswordsLookTheSame() throws Exception {
        var user=register();var expired=register();temporary(expired);
        String password=temporary(expired);
        jdbc.update("UPDATE portal_accounts SET temporary_password_expires_at=? WHERE id=?",Timestamp.from(Instant.now().minusSeconds(1)),expired.id());
        var answers=new HashSet<String>();
        for(var response:List.of(login(user.username(),"wrong"),login(user.email(),"wrong"),login("nobody-here","wrong"),login("nobody@example.test","wrong"),
                login(expired.username(),password),login(expired.username(),PASSWORD)))
            answers.add(response.getStatus()+response.getContentAsString()+response.getHeaders("Set-Cookie"));
        assertThat(answers).containsExactly("401[]");
    }
    @Test void bothIdentifiersShareOneAttemptLimit() throws Exception {
        var user=register();clearLimits();
        for(int i=0;i<10;i++) assertThat(login(i%2==0?user.username():user.email(),"wrong").getStatus()).isEqualTo(401);
        assertThat(login(user.username(),PASSWORD).getStatus()).isEqualTo(429);
        assertThat(login(user.email(),PASSWORD).getStatus()).isEqualTo(429);
        assertThat(post("/portal/api/account/password",user,Map.of("currentPassword",PASSWORD,"newPassword",NEXT)).getStatus()).isEqualTo(429);
        assertThat(login(admin.email(),PASSWORD).getStatus()).isEqualTo(200);
    }
    @Test void temporaryPasswordOnlyAllowsChoosingANewOneAndIsSingleUse() throws Exception {
        var user=register();
        String memberKey=members.create("Recovery member",60,2).key();
        jdbc.update("INSERT INTO portal_key_requests(id,account_id,state,reason,member_id) VALUES(?,?,'active','test',?)",
                UUID.randomUUID().toString(),user.id(),members.authenticate(memberKey).id());
        String secret=temporary(user);
        assertThat(secret).matches("([a-z2-9]{5}-){3}[a-z2-9]{5}");
        assertThat(jdbc.queryForMap("SELECT * FROM portal_accounts WHERE id=?",user.id()).toString()).doesNotContain(secret);
        assertThat(session(user)).as("old sessions end").isEqualTo(401);
        assertThat(post("/portal/api/refresh",user,Map.of()).getStatus()).isEqualTo(401);
        assertThat(login(user.username(),PASSWORD).getStatus()).as("the forgotten password stops working").isEqualTo(401);
        assertThat(members.authenticate(memberKey)).as("gateway keys keep working").isNotNull();

        var response=login(user.email(),secret);
        assertThat(json(response).path("passwordChangeRequired").asBoolean()).isTrue();
        assertThat(response.getHeaders("Set-Cookie").toString()).contains("meter_password_ticket=","HttpOnly","SameSite=Strict","Secure");
        var restricted=user(response);
        assertThat(restricted.cookies()).extracting(Cookie::getName).containsExactly("meter_password_ticket");
        String ticket=restricted.cookies()[0].getValue();
        // Presenting the ticket as every kind of login cookie must not open anything else.
        var forged=new User(user.id(),user.username(),user.email(),new Cookie[]{restricted.cookies()[0],
                new Cookie("meter_session",ticket),new Cookie("meter_refresh",ticket)},restricted.csrf());
        for(String path:List.of("/portal/api/session","/portal/api/access","/portal/api/gateway-keys","/portal/api/connectors",
                "/portal/api/usage-overview","/portal/api/virtual-key-requests","/admin/accounts","/admin/members","/admin/password-resets","/admin/action-log"))
            assertThat(call(HttpMethod.GET,path,forged,Map.of()).getStatus()).as(path).isEqualTo(401);
        for(String path:List.of("/portal/api/token","/portal/api/token/rotate","/portal/api/gateway-keys","/portal/api/key-requests","/portal/api/account/password",
                "/portal/api/account/email","/portal/api/refresh","/portal/api/logout","/admin/members","/admin/accounts/"+user.id()+"/temporary-password"))
            assertThat(post(path,forged,Map.of()).getStatus()).as(path).isEqualTo(401);
        assertThat(call(HttpMethod.GET,"/manage",forged,Map.of()).getStatus()).isEqualTo(303);

        String complete="/portal/api/password/complete";
        assertThat(post(complete,null,Map.of("newPassword",NEXT)).getStatus()).isEqualTo(401);
        assertThat(post(complete,new User("","","",restricted.cookies(),"wrong"),Map.of("newPassword",NEXT)).getStatus()).isEqualTo(403);
        assertThat(post(complete,restricted,Map.of("newPassword",secret)).getStatus()).as("the admin knows this one").isEqualTo(400);
        assertThat(post(complete,restricted,Map.of("newPassword","short")).getStatus()).isEqualTo(400);
        var done=post(complete,restricted,Map.of("newPassword",NEXT));
        assertThat(done.getStatus()).isEqualTo(200);
        assertThat(json(done).has("passwordChangeRequired")).isFalse();
        assertThat(session(user(done))).isEqualTo(200);
        assertThat(post(complete,restricted,Map.of("newPassword",PASSWORD)).getStatus()).isEqualTo(401);
        assertThat(login(user.username(),secret).getStatus()).isEqualTo(401);
        assertThat(login(user.username(),NEXT).getStatus()).isEqualTo(200);
        assertThat(members.authenticate(memberKey)).isNotNull();
    }
    @Test void temporaryPasswordAndTicketExpireAndAReplacementCancelsBoth() throws Exception {
        var user=register(); String first=temporary(user);
        var restricted=user(login(user.username(),first));
        String second=temporary(user), complete="/portal/api/password/complete";
        assertThat(post(complete,restricted,Map.of("newPassword",NEXT)).getStatus()).isEqualTo(401);
        assertThat(login(user.username(),first).getStatus()).isEqualTo(401);
        var again=user(login(user.username(),second));
        jdbc.update("UPDATE portal_accounts SET temporary_password_expires_at=? WHERE id=?",Timestamp.from(Instant.now().minusSeconds(1)),user.id());
        assertThat(post(complete,again,Map.of("newPassword",NEXT)).getStatus()).isEqualTo(401);
        assertThat(login(user.username(),second).getStatus()).isEqualTo(401);
        var ticket=user(login(user.username(),temporary(user)));
        jdbc.update("UPDATE portal_password_tickets SET expires_at=?",Timestamp.from(Instant.now().minusSeconds(1)));
        assertThat(post(complete,ticket,Map.of("newPassword",NEXT)).getStatus()).isEqualTo(401);
    }
    @Test void aPasswordCheckOvertakenByAResetCannotCreateASession() throws Exception {
        var user=register();
        var verified=logins.login(user.username(),PASSWORD);
        temporary(user);
        assertThatThrownBy(()->sessions.createPersistent(verified,null,null)).isInstanceOf(ResponseStatusException.class).hasMessageContaining("401");
        // A session an older release might still create during a rollout is not accepted either.
        assertThatThrownBy(()->sessions.authenticate(sessions.create(user.id(),null))).hasMessageContaining("401");
        assertThatThrownBy(()->sessions.authenticate(sessions.createPersistent(user.id(),null,null).access())).hasMessageContaining("401");
    }
    @Test void changingThePasswordNeedsTheCurrentOneAndEndsOtherSessions() throws Exception {
        var user=register();var laptop=user(login(user.username(),PASSWORD));
        String legacy=sessions.create(user.id(),null),path="/portal/api/account/password";
        assertThat(post(path,null,Map.of("currentPassword",PASSWORD,"newPassword",NEXT)).getStatus()).isEqualTo(401);
        assertThat(post(path,new User("","","",laptop.cookies(),"wrong"),Map.of("currentPassword",PASSWORD,"newPassword",NEXT)).getStatus()).isEqualTo(403);
        assertThat(post(path,laptop,Map.of("currentPassword","wrong","newPassword",NEXT)).getStatus()).isEqualTo(422);
        assertThat(post(path,laptop,Map.of("currentPassword",PASSWORD,"newPassword",PASSWORD)).getStatus()).isEqualTo(400);
        assertThat(session(user)).isEqualTo(200);
        assertThat(post(path,laptop,Map.of("currentPassword",PASSWORD,"newPassword",NEXT)).getStatus()).isEqualTo(204);
        assertThat(session(laptop)).isEqualTo(200);
        assertThat(session(user)).isEqualTo(401);
        assertThatThrownBy(()->sessions.authenticate(legacy)).hasMessageContaining("401");
        assertThat(login(user.username(),PASSWORD).getStatus()).isEqualTo(401);
        assertThat(login(user.email(),NEXT).getStatus()).isEqualTo(200);
    }
    @Test void resetRequestsAreNeutralCollapsedLimitedAndFulfilled() throws Exception {
        var user=register();
        var answers=new HashSet<String>();
        for(String identifier:List.of(user.username(),user.email().toUpperCase(Locale.ROOT),"nobody-here","nobody@example.test"))
            answers.add(forgot(identifier).getStatus()+forgot(identifier).getContentAsString());
        assertThat(answers).containsExactly("202{\"received\":true}");
        assertThat(requests(user)).singleElement().satisfies(r->assertThat(((Number)r.get("request_count")).intValue()).isEqualTo(3));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM password_reset_requests WHERE account_id NOT IN (SELECT id FROM portal_accounts)",Integer.class)).isZero();
        var listed=call(HttpMethod.GET,"/admin/password-resets",admin,Map.of());
        assertThat(listed.getContentAsString()).contains(user.username(),user.email()).doesNotContain("password_hash");
        temporary(user);
        assertThat(requests(user)).singleElement().satisfies(r->{assertThat(r.get("state")).isEqualTo("fulfilled");assertThat(r.get("resolved_by")).isEqualTo(admin.id());});

        clearLimits();forgot(user.username());
        String id=(String)requests(user).getLast().get("id"),dismiss="/admin/password-resets/"+id+"/dismiss";
        assertThat(post(dismiss,admin,Map.of()).getStatus()).isEqualTo(204);
        assertThat(post(dismiss,admin,Map.of()).getStatus()).isEqualTo(404);
        for(int i=0;i<59;i++) assertThat(forgot("nobody"+i).getStatus()).isEqualTo(202);
        assertThat(forgot("nobody-again").getStatus()).isEqualTo(429);
        assertThat(forgot(user.username()).getStatus()).isEqualTo(429);
        assertThat(login(user.username(),"wrong").getStatus()).as("reset spam does not use up sign-in attempts").isEqualTo(401);
        assertThat(mvc.perform(request(HttpMethod.POST,"/portal/api/password/forgot").servletPath("/portal/api/password/forgot")
                .contentType("application/json").content("{\"username\":\"someone\"}")).andReturn().getResponse().getStatus()).isEqualTo(403);
    }
    @Test void onlyANamedAdministratorCanActAndNeverOnAnotherAdministrator() throws Exception {
        var user=register();var peer=register();
        String path="/admin/accounts/"+user.id();
        assertThat(post(path+"/temporary-password",user,Map.of()).getStatus()).isEqualTo(403);
        assertThat(call(HttpMethod.PUT,path+"/email",user,Map.of("email","x@example.test")).getStatus()).isEqualTo(403);
        assertThat(call(HttpMethod.GET,"/admin/password-resets",user,Map.of()).getStatus()).isEqualTo(403);
        assertThat(post(path+"/temporary-password",new User("","","",admin.cookies(),"wrong"),Map.of()).getStatus()).isEqualTo(403);
        jdbc.update("UPDATE portal_accounts SET role='admin' WHERE id=?",peer.id());
        for(var target:List.of(peer,admin)) {
            assertThat(post("/admin/accounts/"+target.id()+"/temporary-password",admin,Map.of()).getStatus()).isEqualTo(409);
            assertThat(call(HttpMethod.PUT,"/admin/accounts/"+target.id()+"/email",admin,Map.of("email","x@example.test")).getStatus()).isEqualTo(409);
            assertThat(session(target)).isEqualTo(200);
            assertThat(login(target.username(),PASSWORD).getStatus()).isEqualTo(200);
        }
        assertThat(post("/admin/accounts/missing/temporary-password",admin,Map.of()).getStatus()).isEqualTo(404);
        jdbc.update("UPDATE portal_accounts SET disabled_at=CURRENT_TIMESTAMP WHERE id=?",user.id());
        assertThat(post(path+"/temporary-password",admin,Map.of()).getStatus()).isEqualTo(409);
        jdbc.update("UPDATE portal_accounts SET disabled_at=NULL WHERE id=?",user.id());

        demote(); // The bootstrap credential works only without an administrator, and still cannot reset anyone.
        for(String action:List.of("/temporary-password","/email")) {
            String target=path+action;
            assertThat(mvc.perform(request(action.equals("/email")?HttpMethod.PUT:HttpMethod.POST,target).servletPath(target)
                    .header("Authorization","Bearer "+ADMIN).contentType("application/json").content("{}")).andReturn().getResponse().getStatus()).isEqualTo(401);
        }
        assertThat(login(user.username(),PASSWORD).getStatus()).isEqualTo(200);
    }
    @Test void adminEmailCorrectionsAndResetsAreAuditedWithoutSecrets() throws Exception {
        var user=register();String path="/admin/accounts/"+user.id()+"/email";
        assertThat(call(HttpMethod.PUT,path,admin,Map.of("email",admin.email())).getStatus()).isEqualTo(409);
        assertThat(call(HttpMethod.PUT,path,admin,Map.of("email","bad")).getStatus()).isEqualTo(400);
        assertThat(call(HttpMethod.PUT,path,admin,Map.of("email"," Fixed-"+user.email())).getStatus()).isEqualTo(204);
        assertThat(login("fixed-"+user.email(),PASSWORD).getStatus()).isEqualTo(200);
        assertThat(login(user.email(),PASSWORD).getStatus()).isEqualTo(401);
        assertThat(call(HttpMethod.GET,"/admin/accounts",admin,Map.of()).getContentAsString()).contains("fixed-"+user.email()).doesNotContain("password_hash");
        assertThat(call(HttpMethod.PUT,path,admin,Map.of("email","")).getStatus()).isEqualTo(204);
        assertThat(accounts.byId(user.id()).orElseThrow().email()).isNull();
        String secret=temporary(user);forgot(user.username());
        post("/admin/password-resets/"+requests(user).getLast().get("id")+"/dismiss",admin,Map.of());
        var log=jdbc.queryForList("SELECT actor_id,action,details_json FROM admin_action_log WHERE target_id=?",user.id());
        assertThat(log).extracting(r->r.get("action")).containsExactlyInAnyOrder("account.email.set","account.email.set","account.temporary_password.set","password_reset.dismiss");
        assertThat(log).allSatisfy(r->assertThat(r.get("actor_id")).isEqualTo(admin.id()));
        String hash=accounts.byId(user.id()).orElseThrow().temporaryHash();
        assertThat(log.toString()).doesNotContain(secret,hash);
        assertThat(new AccountRecovery.TemporaryPassword(secret,Instant.now()).toString()).doesNotContain(secret);
        assertThat(new PortalController.PasswordChange(PASSWORD,NEXT).toString()+new PortalController.NewPassword(NEXT)+new PortalController.Login("x",PASSWORD)
                +new PortalController.Register("x","x@example.test","x",PASSWORD)+new PortalController.EmailChange("x@example.test",PASSWORD)).doesNotContain(PASSWORD,NEXT);
    }
    @Test void migrationIsAdditiveAndRepeatable() {
        var file=new FileSystemResource("deploy/migrations/V030__account_recovery.sql");
        assertThatCode(()->new ResourceDatabasePopulator(file).execute(jdbc.getDataSource())).doesNotThrowAnyException();
        // The previous release writes only these columns.
        jdbc.update("INSERT INTO portal_accounts(id,username,display_name,password_hash) VALUES(?,?,'Old','hash')",UUID.randomUUID().toString(),"old-"+UUID.randomUUID().toString().substring(0,8));
        jdbc.update("INSERT INTO portal_accounts(id,username,display_name,password_hash) VALUES(?,?,'Old','hash')",UUID.randomUUID().toString(),"old-"+UUID.randomUUID().toString().substring(0,8));
    }
}
