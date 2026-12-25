package com.shenzhenenergy.newplatform.identity.externalauth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.persistence.externalauth.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.role.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.springframework.http.*;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import org.springframework.web.reactive.function.client.*;
import reactor.core.publisher.Mono;

/** 合成HTTP、真实领域服务、可回滚内存Mapper；不访问业务数据库和真实业务系统。 */
public class ExternalAuthProbe {
    static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    static int checks;
    static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
    static void rejects(String code,Runnable operation){try{operation.run();throw new AssertionError("没有拒绝 "+code);}catch(ApiException error){check(code.equals(error.code()),"错误码 "+error.code()+" != "+code);}}
    static Map<String,Object> fields(Object... values){Map<String,Object> result=new LinkedHashMap<>();for(int i=0;i<values.length;i+=2)result.put((String)values[i],values[i+1]);return result;}
    static String json(Object value){try{return JSON.writeValueAsString(value);}catch(Exception error){throw new AssertionError(error);}}
    static Map<String,Object> response(){return fields("schemaVersion","1","valid",true,"subject",fields("id","user-1","loginName","synthetic-user","displayName","合成用户","enabled",true),"organizationPaths",List.of(fields("primary",true,"currentOrgId","child","path",List.of(fields("id","root","name","上游集团","parentId","0","enabled",true),fields("id","child","name","合成部门","parentId","root","enabled",true)))),"verifiedAt",Instant.now().minusSeconds(1).toString(),"expiresAt",Instant.now().plusSeconds(90).toString());}
    public static void main(String[] args)throws Exception {
        adminMigrationRoutes();protocol();lifecycle();rollback();mapping();configuration();upstream();investment();investmentCookie();investmentDiagnostics();http();maintenanceLogin();maintenanceUserSelection();sql();
        System.out.println("EXTERNAL_AUTH_PASSED checks="+checks+" database=IN_MEMORY upstream=SYNTHETIC_AND_LOOPBACK business_services=NOT_STARTED");
    }
    static void protocol(){
        check(ExternalAuthResult.parse(response()).organizationPaths().size()==1,"标准组织链");
        Map<String,Object> expired=response();expired.put("expiresAt",Instant.now().minusSeconds(2).toString());rejects("AUTH_TICKET_INVALID",()->ExternalAuthResult.parse(expired));
        Map<String,Object> invalid=response();invalid.put("valid","true");rejects("AUTH_RESPONSE_INVALID",()->ExternalAuthResult.parse(invalid));
        Map<String,Object> disabled=response();disabled.put("subject",fields("id","user-1","loginName","x","displayName","x","enabled",false));rejects("AUTH_USER_DISABLED",()->ExternalAuthResult.parse(disabled));
        for(Object paths:List.of(List.of(),List.of(fields("primary",true,"currentOrgId","b","path",List.of(fields("id","a","name","a","parentId","0","enabled",true),fields("id","b","name","b","parentId","missing","enabled",true)))),List.of(fields("primary",true,"currentOrgId","a","path",List.of(fields("id","a","name","a","parentId","0","enabled",true),fields("id","a","name","a","parentId","a","enabled",true)))))){
            Map<String,Object> value=response();value.put("organizationPaths",paths);rejects(((List<?>)paths).isEmpty()?"AUTH_ORGANIZATION_REQUIRED":"AUTH_ORGANIZATION_INVALID",()->ExternalAuthResult.parse(value));
        }
        for(String target:List.of("//attacker.invalid","https://attacker.invalid","/%2f%2fattack","/auth/ticket/a","/api/auth/login","/../secret"))rejects("VALIDATION_FAILED",()->AuthConfigurationService.target(target));
        AuthConfigurationService.admin(new Actor("admin","合成管理员",List.of(),List.of(),List.of(),true,Map.of(),"",""));
        rejects("PERMISSION_DENIED",()->AuthConfigurationService.admin(new Actor("member","合成成员",List.of(),List.of(),List.of(),false,Map.of(),"","")));
    }
    static void lifecycle(){
        Fixture f=new Fixture();f.configure("business","entry");String originalRoot=f.users.getOrganization("local-root").data().get("name").toString();
        var context=f.service.resolve("entry",null);var login=f.service.login(context,"synthetic-once","r1","t1",System.nanoTime());
        check(login.token()!=null&&login.target().equals("/workbench"),"签发独立平台会话");
        check(f.calls==1&&!f.remoteInsideTransaction,"外部鉴权在事务外且只调用一次");
        check(f.memory.table("User").size()==1,"用户中心查无仍创建本地用户");
        UserRow user=(UserRow)f.memory.table("User").values().iterator().next();
        check(user.profileSyncedAt==null&&"AUTH_CONNECTOR".equals(user.profileSource),"不伪造用户中心同步时间");
        check("business".equals(user.lastLoginConnectorCode)&&"entry".equals(user.lastLoginEntryCode),"用户最近来源字段");
        check(originalRoot.equals(f.users.getOrganization("local-root").data().get("name")),"既有根不改名");
        check(f.identities.authenticate(login.token()).userId().equals(user.id),"平台会话可装配有效身份");
        check(f.identities.freshActor(user.id).userId().equals(user.id),"后台执行不依赖用户中心用户存在");
        check(f.memory.table("UserOrg").size()==1,"只绑定当前组织");
        check(!f.memory.snapshot().contains(login.token())&&!f.memory.snapshot().contains("synthetic-once"),"存储无票据和会话明文");
        var reused=f.service.reuse(context,login.token(),"r2","t2",System.nanoTime());
        check(reused.token()==null&&f.calls==1&&f.memory.table("LoginSession").size()==1,"已有平台会话不兑换票据或新建会话");
        rejects("AUTH_TICKET_REPLAYED",()->f.service.login(context,"synthetic-once","r3","t3",System.nanoTime()));
        rejects("AUTH_TARGET_INVALID",()->f.service.resolve("entry","/personal"));
        AuthConnectorRow stored=f.data.connector("business");Map<String,Object> edit=f.data.connectorView(stored);edit.put("enabled",false);f.config.saveConnector(f.admin,"business",edit);
        rejects("AUTH_CONNECTOR_DISABLED",()->f.service.resolve("entry",null));rejects("SESSION_EXPIRED",()->f.identities.authenticate(login.token()));
        check(f.memory.table("AuthConfigEvent").size()==3,"配置操作人和前后状态审计");
        Fixture another=new Fixture();another.configure("second","second-entry");another.service.login(another.service.resolve("second-entry",null),"another-ticket","r","t",System.nanoTime());
        check(!another.memory.table("User").keySet().iterator().next().equals(user.id),"外部同名账号按连接器隔离");
    }
    static void rollback(){
        Fixture f=new Fixture();f.configure("rollback","rollback-entry");
        String snapshot=f.memory.snapshot();f.memory.fail="insertAuthLoginEvent";
        try{f.service.login(f.service.resolve("rollback-entry",null),"rollback-ticket","r","t",System.nanoTime());throw new AssertionError("未回滚");}catch(IllegalStateException expected){}
        check(snapshot.equals(f.memory.snapshot()),"审计写失败回滚用户组织映射票据摘要和会话");
        f.memory.fail=null;f.service.login(f.service.resolve("rollback-entry",null),"learn-root","r","t",System.nanoTime());snapshot=f.memory.snapshot();f.response=response();f.response.put("organizationPaths",List.of(fields("primary",true,"currentOrgId","foreign","path",List.of(fields("id","foreign","name","外部根","parentId","0","enabled",true)))));
        rejects("AUTH_ORGANIZATION_BINDING_INVALID",()->f.service.login(f.service.resolve("rollback-entry",null),"bad-root","r","t",System.nanoTime()));
        check(snapshot.equals(f.memory.snapshot()),"根组织不匹配没有部分写入");
    }
    static void mapping(){
        Map<String,Object> standard=response();Map<String,Object> raw=fields("data",fields("ok",true,"person",standard.get("subject"),"orgs",standard.get("organizationPaths"),"at",standard.get("verifiedAt"),"expiry",standard.get("expiresAt")));
        BusinessAuthAdapter legacy=new BusinessAuthAdapter(){
            public String businessCode(){return "legacy";}
            public ExternalAuthResult verify(AuthConnectorRow connector,AuthAttempt attempt,String ticket){
                Map<?,?> data=(Map<?,?>)raw.get("data");
                return ExternalAuthResult.parse(fields("schemaVersion","1","valid",data.get("ok"),"subject",data.get("person"),"organizationPaths",data.get("orgs"),"verifiedAt",data.get("at"),"expiresAt",data.get("expiry")));
            }
        };
        var registry=new BusinessAuthAdapterRegistry(List.of(legacy));
        check(registry.require("legacy").verify(null,null,"synthetic").subject().id().equals("user-1"),"非标准JSON由业务代码转换后统一校验");
        rejects("AUTH_ADAPTER_UNAVAILABLE",()->registry.require("unregistered"));
        try{new BusinessAuthAdapterRegistry(List.of(legacy,legacy));throw new AssertionError("重复适配器未拒绝");}catch(IllegalStateException expected){check(true,"重复业务适配器启动失败");}
    }
    static void configuration(){
        Fixture f=new Fixture();f.configure("config","config-entry");
        var original=f.data.connectorView(f.data.connector("config"));
        var edit=new LinkedHashMap<>(original);edit.put("name","已修改系统");f.config.saveConnector(f.admin,"config",edit);
        rejects("VERSION_CONFLICT",()->f.config.saveConnector(f.admin,"config",original));
        edit=new LinkedHashMap<>(f.data.connectorView(f.data.connector("config")));edit.put("requestFields",List.of("ticket"));var bad=edit;
        rejects("VALIDATION_FAILED",()->f.config.saveConnector(f.admin,"config",bad));
        var root=new LinkedHashMap<>(f.data.connectorView(f.data.connector("config")));root.remove("version");root.remove("organizationBindingMode");root.put("name","独立业务系统");f.register("new-system");f.config.saveConnector(f.admin,"new-system",root);
        AuthConnectorRow created=f.data.connector("new-system");check("NEW_ROOT".equals(created.organizationBindingMode),"服务端默认新建系统顶级组织");var org=f.users.findOrganization(created.rootOrgId).orElseThrow().data();
        check("独立业务系统".equals(org.get("name"))&&"AUTH_CONNECTOR".equals(org.get("directorySource")),"新建系统根使用系统名称和独立目录来源");
        var entry=f.data.entryView(f.data.entry("config-entry"));entry.put("connectorId","new-system");entry.remove("version");f.config.saveEntry(f.admin,"new-entry",entry);
        Map<String,Object> response=response();var first=((List<?>)response.get("organizationPaths")).getFirst();
        response.put("organizationPaths",List.of(first,fields("primary",false,"currentOrgId","child-2","path",List.of(fields("id","root","name","上游集团","parentId","0","enabled",true),fields("id","child-2","name","第二部门","parentId","root","enabled",true)))));
        f.response=response;f.service.login(f.service.resolve("new-entry",null),"multiple-orgs","r","t",System.nanoTime());
        UserRow user=(UserRow)f.memory.table("User").values().iterator().next();check(f.identities.actor(user.id).orgIds().size()==2,"完整多组织路径映射为两条成员关系");
        check(f.data.organization("new-system","root").platformOrgId.equals(created.rootOrgId),"外部根映射到独立系统根");
        var binding=f.data.connectorView(f.data.connector("new-system"));binding.put("boundExternalOrgId","another-root");rejects("VALIDATION_FAILED",()->f.config.saveConnector(f.admin,"new-system",binding));
        var duplicate=new LinkedHashMap<>(root);duplicate.remove("version");String before=f.memory.snapshot();
        rejects("VERSION_CONFLICT",()->f.config.saveConnector(f.admin,"new-system",duplicate));check(before.equals(f.memory.snapshot()),"重复业务配置拒绝且无额外组织");
        rejects("VALIDATION_FAILED",()->f.config.saveConnector(f.admin,"unknown",root));
        f.register("pending");var pending=new LinkedHashMap<>(root);pending.put("enabled",false);f.config.saveConnector(f.admin,"pending",pending);
        pending=new LinkedHashMap<>(f.data.connectorView(f.data.connector("pending")));pending.put("enabled",true);var enabling=pending;
        rejects("AUTH_ADAPTER_UNAVAILABLE",()->f.config.saveConnector(f.admin,"pending",enabling));
        check(f.data.businessSystems().stream().filter(v->v.get("id").equals("new-system")).allMatch(v->Boolean.TRUE.equals(v.get("configured"))),"业务目录标记已配置，前台不可重复选择");
        f.users.createOrganization("local-child",null,null,fields("name","既有下级组织","parentId","local-root","enabled",true,"directoryPresent",true,"syncedAt",Instant.now().toString()));
        var child=f.data.connectorView(f.data.connector("config"));child.put("rootOrgId","local-child");rejects("AUTH_ORGANIZATION_BINDING_INVALID",()->f.config.saveConnector(f.admin,"config",child));
        f.users.saveUser(user.id,user.id,null,Map.of("enabled",false));rejects("AUTH_PLATFORM_USER_DISABLED",()->f.service.login(f.service.resolve("new-entry",null),"disabled-user","r","t",System.nanoTime()));
        check(!((UserRow)f.memory.table("User").get(user.id)).enabled,"认证不能恢复本地停用用户");
    }
    static void upstream(){
        Fixture f=new Fixture();f.configure("upstream","upstream-entry");AuthConnectorRow config=f.data.connector("upstream");
        var attempt=new BusinessAuthAdapter.AuthAttempt("upstream-entry","synthetic-request");
        for(var status:List.of(HttpStatus.UNAUTHORIZED,HttpStatus.INTERNAL_SERVER_ERROR,HttpStatus.FOUND)) {
            var client=new ExternalAuthClient(WebClient.builder().exchangeFunction(request->Mono.just(ClientResponse.create(status).body("private-upstream-body").build())));
            rejects("AUTH_UPSTREAM_UNAVAILABLE",()->client.exchange(config,client.request(config,attempt,HttpMethod.POST).bodyValue(Map.of("ticket","synthetic"))));
        }
        var unavailable=new ExternalAuthClient(WebClient.builder().exchangeFunction(request->Mono.error(new IllegalStateException("private-upstream-error"))));
        rejects("AUTH_UPSTREAM_UNAVAILABLE",()->unavailable.exchange(config,unavailable.request(config,attempt,HttpMethod.POST)));
        var noAuth=new ExternalAuthClient(WebClient.builder().exchangeFunction(request->{
            check(request.headers().getFirst("Authorization")==null&&request.headers().getFirst("signature")==null,"不要求服务鉴权的业务可调用，无默认Bearer或GIMS签名");
            return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type","application/json").body(json(response())).build());
        }));
        ExternalAuthResult.parse(noAuth.exchange(config,noAuth.request(config,attempt,HttpMethod.POST)));
        for(String body:List.of("", "[]", "not-json")) {
            var client=new ExternalAuthClient(WebClient.builder().exchangeFunction(request->Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type","application/json").body(body).build())));
            rejects(body.equals("[]")?"AUTH_RESPONSE_INVALID":"AUTH_UPSTREAM_UNAVAILABLE",()->client.exchange(config,client.request(config,attempt,HttpMethod.POST)));
        }
    }
    static void investment()throws Exception {
        String syntheticAk="synthetic-access",syntheticSk="synthetic-secret";
        int[] calls={0};
        var server=reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0).handle((req,res)->req.receive().aggregate().asString().flatMap(body->{
            calls[0]++;
            try{
                String timestamp=req.requestHeaders().get("timestamp");
                String expected=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest((syntheticAk+syntheticSk+timestamp).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                check(req.method().name().equals("POST")&&req.uri().equals("/verify"),"投资适配器POST到配置的校验路径");
                check(syntheticAk.equals(req.requestHeaders().get("ak"))&&expected.equals(req.requestHeaders().get("signature"))&&req.requestHeaders().get("Authorization")==null,"复用GIMS现有签名，不添加假定Bearer鉴权");
                Map<?,?> sent=JSON.readValue(body,Map.class);
                check(sent.keySet().equals(Set.of("schemaVersion","ticket","audience","entryCode","requestId","requestedAt"))&&"synthetic-ticket".equals(sent.get("ticket")),"投资校验正文六字段真实HTTP序列化");
                return res.header("Content-Type","application/json").sendString(Mono.just(json(response()))).then();
            }catch(Exception e){return Mono.error(e);}
        })).bindNow();
        try{
            String url="http://127.0.0.1:"+server.port();
            var gims=new com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient(WebClient.builder(),url,syntheticAk,syntheticSk,JSON);
            var adapter=new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder()),gims);
            AuthConnectorRow connector=new AuthConnectorRow();connector.verifyUrl=url+"/verify";connector.timeoutSeconds=3;
            var attempt=new BusinessAuthAdapter.AuthAttempt("investment","synthetic-request");
            check(adapter.verify(connector,attempt,"synthetic-ticket").subject().id().equals("user-1"),"投资适配器解析统一用户及组织链");
            connector.verifyUrl="http://localhost:"+server.port()+"/verify";
            rejects("AUTH_VERIFY_URL_INVALID",()->adapter.verify(connector,attempt,"synthetic-ticket"));check(calls[0]==1,"跨源配置不会发送GIMS签名或票据");
            var absent=new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder()),new com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient(WebClient.builder(),url,syntheticAk,"",JSON));
            connector.verifyUrl=url+"/verify";rejects("AUTH_CREDENTIAL_UNAVAILABLE",()->absent.verify(connector,attempt,"synthetic-ticket"));
        }finally{server.disposeNow();}
    }
    /** 按真实 GET 方式验证投资 Cookie，覆盖跳转登录及页内兑换。 */
    static void investmentCookie() {
        String syntheticAk = "fixture-cookie-ak";
        String syntheticSk = "fixture-cookie-sk";
        String firstInvestmentCookie = "INVESTMENT_SESSION=synthetic-cookie";
        var expectedCookie = new java.util.concurrent.atomic.AtomicReference<>(firstInvestmentCookie);
        var payload = new java.util.concurrent.atomic.AtomicReference<>(investmentCookieUser("synthetic-login"));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var server = reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            calls.incrementAndGet();
            check("GET".equals(request.method().name()) && "/rest/getTokenCode".equals(request.uri()),
                    "投资会话使用GET访问配置的验证地址");
            check(expectedCookie.get().equals(request.requestHeaders().get("Cookie")),
                    "投资查人请求携带投资Cookie并过滤平台会话");
            String timestamp = request.requestHeaders().get("timestamp");
            String expectedSignature = org.springframework.util.DigestUtils.md5DigestAsHex(
                    (syntheticAk + syntheticSk + timestamp).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (!syntheticAk.equals(request.requestHeaders().get("ak")) || timestamp == null
                    || !expectedSignature.equals(request.requestHeaders().get("signature"))) {
                return response.status(401).header("Content-Type", "application/json")
                        .sendString(Mono.just("\"fixture-signature-required\""));
            }
            check(request.requestHeaders().get("Authorization") == null, "投资 GET 使用 Cookie 和现有服务签名");
            return response.header("Content-Type", "application/json").sendString(Mono.just(json(payload.get())));
        }).bindNow();
        try {
            String url = "http://127.0.0.1:" + server.port();
            var gims = new com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient(
                    WebClient.builder(), url, syntheticAk, syntheticSk, JSON);
            var adapter = new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder()), gims);
            var fixture = new Fixture(adapter);
            fixture.configure("investment", "investment");
            var connector = fixture.data.connectorView(fixture.data.connector("investment"));
            connector.put("verifyUrl", url + "/rest/getTokenCode");
            fixture.config.saveConnector(fixture.admin, "investment", connector);
            var entry = fixture.data.entryView(fixture.data.entry("investment"));
            entry.put("credentialLocation", "HEADER");
            entry.put("credentialName", "Cookie");
            fixture.config.saveEntry(fixture.admin, "investment", entry);
            withHttp(fixture, web -> {
                String entryPath = "/auth/ticket/investment";
                String header = firstInvestmentCookie;
                var first = web.get().uri(entryPath).header("Cookie", header)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                String firstCookie = first.getHeaders().getFirst("Set-Cookie");
                check(first.getStatusCode().value() == 303 && "/workbench".equals(first.getHeaders().getFirst("Location"))
                        && firstCookie != null && firstCookie.startsWith("NP_SESSION="), "投资入口签发平台Cookie并跳到工作台");
                String session = firstCookie.split(";", 2)[0];
                var logout = web.post().uri("/api/auth/logout").header("Cookie", session)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(logout.getStatusCode().value() == 200 && logout.getBody().contains("loggedOut"), "平台注销接口处理当前会话");
                var second = web.get().uri(entryPath).header("Cookie", header + "; " + session)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                String secondCookie = second.getHeaders().getFirst("Set-Cookie");
                check(second.getStatusCode().value() == 303 && secondCookie != null && !firstCookie.equals(secondCookie),
                        "注销后使用同一投资Cookie重新签发平台会话");
                check(fixture.data.identity("investment", "synthetic-login") != null
                        && fixture.memory.table("User").size() == 1, "空ID使用唯一登录名且重复登录不创建新账号");
                check(fixture.data.organization("investment", "investment-child") != null
                        && fixture.data.organization("investment", "investment-root").platformOrgId.equals("local-root"),
                        "从叶到根的投资组织链映射到本地根与子组织");
                check(calls.get() == 2 && fixture.memory.tickets.isEmpty(), "每次建立新会话都远端检查且不写入单次票据表");

                // 同一浏览器已有 A 的 Cookie 时，当前投资账号已切换为 B。
                String exchangePath = entryPath + "/exchange";
                String oldSession = secondCookie.split(";", 2)[0];
                String currentInvestmentCookie = "INVESTMENT_SESSION=synthetic-cookie-b";
                expectedCookie.set(currentInvestmentCookie);
                payload.set(investmentCookieUser("synthetic-login-b"));
                String bothCookies = currentInvestmentCookie + "; " + oldSession;
                var reuse = web.get().uri(entryPath).header(HttpHeaders.COOKIE, bothCookies)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(reuse.getStatusCode().value() == 303 && calls.get() == 2
                        && reuse.getHeaders().getFirst(HttpHeaders.SET_COOKIE) == null, "旧跳转入口继续复用 A 的平台会话");

                String directoryId = "synthetic-directory-b";
                fixture.users.createUser(directoryId, directoryId, null,
                        fields("userName", "synthetic-login-b", "name", "用户中心人员", "enabled", true,
                                "profileSyncedAt", Instant.now().toString(), "orgIds", List.of("local-root")));
                fixture.memory.defaultMember = memberRole(fixture);
                var requestedBindings = fields("bindings", List.of(fields("investmentLoginName", "synthetic-login"),
                        fields("investmentLoginName", "synthetic-login-b"), fields("investmentLoginName", "synthetic-missing")));
                String bindingPath = "/api/admin/auth/investment/identities/bind";
                var binding = web.post().uri(bindingPath).header("X-Synthetic-Role", "admin")
                        .bodyValue(requestedBindings).exchangeToMono(response -> response.toEntity(InvestmentIdentityBindingService.Result.class)).block();
                check(binding.getStatusCode().value() == 200 && binding.getHeaders().getFirst(HttpHeaders.SET_COOKIE) == null
                                && binding.getBody().boundCount() == 1 && binding.getBody().alreadyBoundCount() == 1 && binding.getBody().skippedCount() == 1,
                        "管理员批量预绑定正常员工并返回未找到，沿用原有归属且不发会话");
                check(calls.get() == 2 && fixture.memory.table("RoleAssignment").isEmpty()
                                && fixture.data.identity("investment", "synthetic-login-b").pendingFirstLogin,
                        "预绑定不查真实 Cookie，不写登录或角色");
                var repeated = web.post().uri(bindingPath).header("X-Synthetic-Role", "admin")
                        .bodyValue(requestedBindings).retrieve().bodyToMono(InvestmentIdentityBindingService.Result.class).block();
                check(repeated.boundCount() == 0 && repeated.alreadyBoundCount() == 2, "重复提交保留同一投资映射");

                var exchanged = web.post().uri(exchangePath).header(HttpHeaders.COOKIE, bothCookies)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                String exchangedCookie = exchanged.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
                check(exchanged.getStatusCode().value() == 204,
                        "页内兑换应返回204，实际为 " + exchanged.getStatusCode().value());
                check(exchanged.getBody() == null && exchanged.getHeaders().getLocation() == null
                        && "no-store".equals(exchanged.getHeaders().getCacheControl()), "兑换为空响应且无需跳转");
                check(exchangedCookie != null && exchangedCookie.startsWith("NP_SESSION="), "兑换通过响应头下发平台会话");
                var attributes = Arrays.stream(exchangedCookie.split(";")).skip(1)
                        .map(attribute -> attribute.strip().toLowerCase(Locale.ROOT)).toList();
                check(attributes.containsAll(List.of("path=/", "max-age=28800", "secure", "httponly", "samesite=lax")),
                        "兑换Cookie沿用平台时效和安全属性，实际属性 " + attributes);
                var me = web.get().uri("/api/auth/me").header(HttpHeaders.COOKIE, exchangedCookie.split(";", 2)[0])
                        .retrieve().bodyToMono(Actor.class).block();
                var currentIdentity = fixture.data.identity("investment", "synthetic-login-b");
                check(calls.get() == 3 && currentIdentity != null && currentIdentity.platformUserId.equals(me.userId())
                        && directoryId.equals(me.userId()) && !currentIdentity.pendingFirstLogin
                        && !fixture.data.identity("investment", "synthetic-login").platformUserId.equals(me.userId()),
                        "重新查人并通过真实鉴权过滤器识别 B");
                check(fixture.memory.table("RoleAssignment").values().stream().map(RoleAssignmentRow.class::cast)
                        .anyMatch(assignment -> directoryId.equals(assignment.subjectUserId) && "platform-member".equals(assignment.roleId)),
                        "预绑定用户第一次真实登录时初始化成员角色");
                String requestId = exchanged.getHeaders().getFirst("X-Request-Id");
                check(fixture.memory.table("AuthLoginEvent").values().stream().map(AuthLoginEventRow.class::cast)
                        .anyMatch(event -> requestId.equals(event.requestId) && "SUCCESS".equals(event.outcome)
                                && me.userId().equals(event.userId)), "兑换成功审计关联真实请求和 B");

                var getExchange = web.get().uri(exchangePath).header(HttpHeaders.COOKIE, bothCookies)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(getExchange.getStatusCode().value() == 405 && calls.get() == 3, "页内兑换仅接受POST");
                var keyExchange = web.post().uri(exchangePath).header(HttpHeaders.COOKIE, bothCookies)
                        .header("X-Synthetic-Role", "key").exchangeToMono(response -> response.toEntity(String.class)).block();
                check(keyExchange.getStatusCode().value() == 403 && calls.get() == 3
                        && keyExchange.getHeaders().getFirst(HttpHeaders.SET_COOKIE) == null, "合成的API Key主体不能换真人会话");

                var onlyPlatform = web.post().uri(exchangePath).header(HttpHeaders.COOKIE, oldSession)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(onlyPlatform.getStatusCode().value() == 401 && onlyPlatform.getBody().contains("AUTH_TICKET_INVALID")
                        && onlyPlatform.getHeaders().getFirst(HttpHeaders.SET_COOKIE) == null && calls.get() == 3,
                        "仅有平台Cookie时不签发新会话或调用上游");
                payload.set(fields("code", 401, "msg", "synthetic-expired"));
                var expired = web.post().uri(exchangePath).header(HttpHeaders.COOKIE, bothCookies)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(expired.getStatusCode().value() == 401 && expired.getBody().contains("AUTH_TICKET_INVALID")
                        && expired.getHeaders().getFirst(HttpHeaders.SET_COOKIE) == null && calls.get() == 4,
                        "投资会话失效时不沿用已有平台会话");

                var wrongEntry = fixture.data.entryView(fixture.data.entry("investment"));
                wrongEntry.put("credentialName", "X-Fixture-Wrong-Credential");
                fixture.config.saveEntry(fixture.admin, "investment", wrongEntry);
                var wrongHeader = web.post().uri(exchangePath).header(HttpHeaders.COOKIE, bothCookies)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(wrongHeader.getStatusCode().value() == 409 && calls.get() == 4
                        && wrongHeader.getHeaders().getFirst(HttpHeaders.SET_COOKIE) == null, "非Cookie入口配置拒绝兑换");
                var restoredEntry = fixture.data.entryView(fixture.data.entry("investment"));
                restoredEntry.put("credentialName", "Cookie");
                fixture.config.saveEntry(fixture.admin, "investment", restoredEntry);

                var wrongConnector = fixture.data.connectorView(fixture.data.connector("investment"));
                wrongConnector.put("verifyUrl", url + "/verify-ticket");
                fixture.config.saveConnector(fixture.admin, "investment", wrongConnector);
                var wrongProtocol = web.post().uri(exchangePath).header(HttpHeaders.COOKIE, bothCookies)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(wrongProtocol.getStatusCode().value() == 409 && calls.get() == 4
                        && wrongProtocol.getHeaders().getFirst(HttpHeaders.SET_COOKIE) == null, "非查人协议配置在外呼前拒绝");
                var restoredConnector = fixture.data.connectorView(fixture.data.connector("investment"));
                restoredConnector.put("verifyUrl", url + "/rest/getTokenCode");
                fixture.config.saveConnector(fixture.admin, "investment", restoredConnector);
                var expiredNavigation = web.get().uri(entryPath).header(HttpHeaders.COOKIE, currentInvestmentCookie)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(expiredNavigation.getStatusCode().value() == 401 && expiredNavigation.getBody().contains("AUTH_TICKET_INVALID")
                        && expiredNavigation.getHeaders().getFirst(HttpHeaders.SET_COOKIE) == null,
                        "跳转登录继续拒绝已失效的投资会话");
            });
            AuthConnectorRow otherHost = fixture.data.connector("investment");
            otherHost.verifyUrl = "http://localhost:" + server.port() + "/rest/getTokenCode";
            var attempt = new BusinessAuthAdapter.AuthAttempt("investment", "synthetic-cookie-scope");
            int authenticatedCalls = calls.get();
            rejects("AUTH_VERIFY_URL_INVALID", () -> adapter.verify(otherHost, attempt, "INVESTMENT_SESSION=synthetic-cookie"));
            var unsigned = new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder()),
                    new com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient(WebClient.builder(), url, syntheticAk, "", JSON));
            rejects("AUTH_CREDENTIAL_UNAVAILABLE", () -> unsigned.verify(fixture.data.connector("investment"), attempt,
                    "INVESTMENT_SESSION=synthetic-cookie"));
            check(calls.get() == authenticatedCalls, "跨源与缺配置在发送投资 Cookie 前失败");
        } finally {
            server.disposeNow();
        }
    }
    /** 构造指定投资账号的查人响应，两名员工归属同一组织。 */
    static Map<String, Object> investmentCookieUser(String loginName) {
        return fields("code", 200, "data", fields(
                "subject", fields("id", null, "loginName", loginName, "displayName", "合成投资账号"),
                "organizationPaths", List.of(fields("path", List.of(
                        fields("id", "investment-child", "name", "合成部门", "parentId", "investment-root"),
                        fields("id", "investment-root", "name", "合成集团", "parentId", "0"))))));
    }
    /** 验证投资请求头和上游返参日志，并确保回显凭据与主体信息不会落入日志。 */
    static void investmentDiagnostics() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ExternalAuthClient.class);
        var capture = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try {
            String credential = "fixture-cookie-credential";
            String cookie = "GIMS_SESSION=" + credential + "; OTHER=abc";
            String redirectSecret = "fixture-location-secret";
            String privateUser = "fixture-private-account";
            String privateMessage = "fixture-message " + credential;
            String syntheticAk = "fixture-diagnostic-ak";
            String syntheticSk = "fixture-diagnostic-sk";
            var recordedSignature = new java.util.concurrent.atomic.AtomicReference<String>();
            var recordedTimestamp = new java.util.concurrent.atomic.AtomicReference<String>();
            var gims = new com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient(
                    WebClient.builder(), "https://synthetic.invalid", syntheticAk, syntheticSk, JSON);
            var connector = new AuthConnectorRow();
            connector.id = "investment";
            connector.code = "investment";
            connector.verifyUrl = "https://synthetic.invalid/gims/rest/getTokenCode";
            connector.timeoutSeconds = 3;
            var attempt = new BusinessAuthAdapter.AuthAttempt("investment", "synthetic-diagnostic");
            var redirected = new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder().exchangeFunction(request -> {
                check(cookie.equals(request.headers().getFirst("Cookie")), "诊断记录对应实际发送的Cookie值");
                recordedSignature.set(request.headers().getFirst("signature"));
                recordedTimestamp.set(request.headers().getFirst("timestamp"));
                return Mono.just(ClientResponse.create(HttpStatus.FOUND)
                        .header("Content-Type", "application/json")
                        .header("Set-Cookie", "GIMS_SESSION=" + credential)
                        .header("Location", "https://synthetic.invalid/login?token=" + redirectSecret)
                        .body(json(fields("code", 401, "msg", privateMessage,
                                "data", fields("subject", fields("loginName", privateUser)))))
                        .build());
            })), gims);
            rejects("AUTH_UPSTREAM_UNAVAILABLE", () -> redirected.verify(connector, attempt, cookie + "; NP_SESSION=discarded-cookie"));
            var unavailable = new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder()
                    .exchangeFunction(request -> Mono.error(new java.net.ConnectException(privateMessage)))), gims);
            rejects("AUTH_UPSTREAM_UNAVAILABLE", () -> unavailable.verify(connector, attempt, cookie));
            var loginPage = new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder()
                    .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header("Content-Type", "text/html").body("<html>" + privateMessage + "</html>").build()))), gims);
            rejects("AUTH_UPSTREAM_UNAVAILABLE", () -> loginPage.verify(connector, attempt, cookie));
            var limited = ExchangeStrategies.builder().codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(256 * 1024)).build();
            var oversized = new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder()
                    .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.BAD_GATEWAY, limited)
                            .header("Content-Type", "text/plain").body(privateMessage + "x".repeat(256 * 1024)).build()))), gims);
            rejects("AUTH_UPSTREAM_UNAVAILABLE", () -> oversized.verify(connector, attempt, cookie));
            connector.timeoutSeconds = 1;
            var timedOut = new InvestmentAuthAdapter(new ExternalAuthClient(WebClient.builder()
                    .exchangeFunction(request -> Mono.never())), gims);
            rejects("AUTH_UPSTREAM_UNAVAILABLE", () -> timedOut.verify(connector, attempt, cookie));
            String messages = capture.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .collect(java.util.stream.Collectors.joining("\n"));
            String fingerprint = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(cookie.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            check(messages.contains("synthetic-diagnostic") && messages.contains("X-Protocol-Version")
                    && messages.contains("GIMS_SESSION") && messages.contains("OTHER")
                    && messages.contains("cookieSha256=" + fingerprint), "记录请求头、全部Cookie名称和整条头的摘要");
            check(messages.contains("httpStatus=302") && messages.contains("hasLocation=true")
                    && messages.contains("code=401"), "记录上游重定向状态和非2xx响应业务码");
            check(messages.contains("errorType=ConnectException"), "连接失败保留真实异常类型");
            check(messages.contains("httpStatus=200 contentType=text/html") && messages.contains("errorType=UnsupportedMediaTypeException"),
                    "解码失败保留实际媒体类型和异常类型");
            check(messages.contains("httpStatus=502") && messages.contains("errorType=DataBufferLimitException"),
                    "超限响应保留HTTP状态且不输出正文");
            check(messages.contains("errorType=TimeoutException"), "无上游响应时区分超时");
            check(recordedTimestamp.get() != null && recordedSignature.get() != null
                    && messages.contains("timestamp=" + recordedTimestamp.get())
                    && messages.contains("ak=[REDACTED]") && messages.contains("signature=[REDACTED]")
                    && !messages.contains(syntheticAk) && !messages.contains(syntheticSk)
                    && !messages.contains(recordedSignature.get()), "服务校验头出现在日志且凭证与签名脱敏");
            check(!messages.contains(credential) && !messages.contains(redirectSecret) && !messages.contains(privateUser)
                    && !messages.contains(privateMessage) && !messages.contains("discarded-cookie"), "诊断日志不泄露Cookie、跳转票据或用户数据");
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }
    @org.springframework.context.annotation.Configuration
    @org.springframework.web.reactive.config.EnableWebFlux
    static class HttpConfig {}
    /** 使用回环 WebFlux 验证真实认证入口、注销和管理 Controller。 */
    static void withHttp(Fixture f, java.util.function.Consumer<WebClient> probe) {
        var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        context.getEnvironment().setActiveProfiles(f.profiles);
        context.register(HttpConfig.class);
        context.registerBean(AuthTicketController.class,()->new AuthTicketController(f.service,JSON));
        var audit = new ManagementAudit(null);
        context.registerBean(AuthAdministrationController.class, () -> new AuthAdministrationController(
                f.data, f.config, f.identities, new InvestmentIdentityBindingService(f.data, audit)));
        context.registerBean(IdentityController.class, () -> new IdentityController(f.identities,f.users,null,null,f.hub,audit));
        context.registerBean(IdentityService.class, () -> f.identities);
        context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "synthetic-maintenance", f.maintenanceProperties));
        context.register(MaintenanceLoginController.class);
        context.registerBean(ApiErrorHandler.class,ApiErrorHandler::new);
        var browserAuthentication = new AuthenticationFilter(f.identities, JSON, null, null);
        context.registerBean(org.springframework.web.server.WebFilter.class,()->(exchange,chain)->{
            String role=exchange.getRequest().getHeaders().getFirst("X-Synthetic-Role");
            // 真人 Cookie 走真实过滤器，管理接口权限回归使用合成角色。
            if (role == null) return browserAuthentication.filter(exchange, chain);
            String requestId = UUID.randomUUID().toString();
            exchange.getAttributes().put("requestId", requestId);
            exchange.getAttributes().put("traceId", UUID.randomUUID().toString());
            exchange.getResponse().getHeaders().set("X-Request-Id", requestId);
            Actor actor = role.equals("admin") ? f.admin : new Actor(role.equals("key") ? "api-key:synthetic" : "member",
                    "合成身份", List.of(), List.of());
            exchange.getAttributes().put("newplatform.actor", actor.withRequest(requestId));
            return chain.filter(exchange);
        });
        context.refresh();
        var handler=org.springframework.web.server.adapter.WebHttpHandlerBuilder.applicationContext(context).build();
        var server=reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0).handle(new org.springframework.http.server.reactive.ReactorHttpHandlerAdapter(handler)).bindNow();
        WebClient web=WebClient.builder().baseUrl("http://127.0.0.1:"+server.port()).build();
        try {probe.accept(web);} finally {server.disposeNow();context.close();}
    }
    static void http() {
        Fixture f=new Fixture();f.configure("http","http-entry");
        withHttp(f, web -> {
            var missing=web.get().uri("/auth/ticket/http-entry").exchangeToMono(r->r.toEntity(String.class)).block();
            check(missing.getStatusCode().value()==401&&missing.getHeaders().getFirst("Set-Cookie")==null,"缺票据HTTP拒绝且无Cookie");
            var login=web.get().uri("/auth/ticket/http-entry?ticket=synthetic-http-once").exchangeToMono(r->r.toEntity(String.class)).block();
            String cookie=login.getHeaders().getFirst("Set-Cookie");
            check(login.getStatusCode().value()==303&&"/workbench".equals(login.getHeaders().getFirst("Location")),"浏览器只跳站内且URL清理票据");
            check(cookie!=null&&cookie.toLowerCase(Locale.ROOT).contains("secure")&&cookie.toLowerCase(Locale.ROOT).contains("httponly")&&cookie.toLowerCase(Locale.ROOT).contains("samesite=lax"),"平台Cookie安全属性："+(cookie==null?"missing":cookie.substring(cookie.indexOf(';'))));
            check("no-store".equals(login.getHeaders().getFirst("Cache-Control"))&&"no-referrer".equals(login.getHeaders().getFirst("Referrer-Policy")),"认证响应不缓存不传播来源");
            int calls=f.calls;
            var reuse=web.get().uri("/auth/ticket/http-entry?ticket=ignored").header("Cookie",cookie.split(";",2)[0]).exchangeToMono(r->r.toEntity(String.class)).block();
            check(reuse.getStatusCode().value()==303&&f.calls==calls&&reuse.getHeaders().getFirst("Set-Cookie")==null,"已有会话HTTP只响应一次、不兑换新票据");
            for(String role:List.of("member","key")) {
                var denied=web.get().uri("/api/admin/auth/metadata").header("X-Synthetic-Role",role).exchangeToMono(r->r.toEntity(String.class)).block();
                check(denied.getStatusCode().value()==403,"管理接口拒绝 "+role);
            }
            var allowed=web.get().uri("/api/admin/auth/metadata").header("X-Synthetic-Role","admin").exchangeToMono(r->r.toEntity(String.class)).block();check(allowed.getStatusCode().is2xxSuccessful(),"真人管理员能读取配置选项");
            f.users.createOrganization("local-child",null,null,fields("name","下级组织","parentId","local-root","enabled",true,"directoryPresent",true,"syncedAt",Instant.now().toString()));
            for(String role:List.of("admin","member","key")){
                var roots=web.get().uri("/api/admin/auth/root-organizations").header("X-Synthetic-Role",role).exchangeToMono(r->r.toEntity(String.class)).block();
                if(role.equals("admin"))check(roots.getStatusCode().value()==200&&roots.getBody().contains("local-root")&&!roots.getBody().contains("local-child"),"顶级组织接口仅返回根节点");
                else check(roots.getStatusCode().value()==403,"顶级组织接口拒绝 "+role);
            }
            var children=web.get().uri("/api/admin/auth/root-organizations?q=下级组织").header("X-Synthetic-Role","admin").retrieve().bodyToMono(String.class).block();
            check(children.contains("\"total\":0")&&!children.contains("local-child"),"搜索下级组织也不返回下级");
            var key=web.get().uri("/auth/ticket/http-entry?ticket=not-consumed").header("X-Synthetic-Role","key").exchangeToMono(r->r.toEntity(String.class)).block();check(key.getStatusCode().value()==403,"API Key不能兑换真人身份");
            for(String location:List.of("QUERY","HEADER","COOKIE","FORM","JSON")) {
                Map<String,Object> entry=f.data.entryView(f.data.entry("http-entry"));entry.put("credentialLocation",location);entry.put("credentialName","business_credential");f.config.saveEntry(f.admin,"http-entry",entry);
                String value="synthetic-http-"+location;
                WebClient.RequestHeadersSpec<?> request=switch(location){
                    case "QUERY"->web.get().uri("/auth/ticket/http-entry?business_credential="+value);
                    case "HEADER"->web.get().uri("/auth/ticket/http-entry").header("business_credential",value);
                    case "COOKIE"->web.get().uri("/auth/ticket/http-entry").cookie("business_credential",value);
                    case "FORM"->web.post().uri("/auth/ticket/http-entry").contentType(MediaType.APPLICATION_FORM_URLENCODED).bodyValue("business_credential="+value);
                    default->web.post().uri("/auth/ticket/http-entry").contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("business_credential",value));
                };
                var result=request.exchangeToMono(r->r.toEntity(String.class)).block();check(result.getStatusCode().value()==303,"票据来源HTTP "+location+" "+result.getBody());
            }
            var getJson=web.get().uri("/auth/ticket/http-entry?business_credential=wrong-location").exchangeToMono(r->r.toEntity(String.class)).block();check(getJson.getStatusCode().value()==405,"JSON入口拒绝GET和其他位置回退");
        });
    }
    static void adminMigrationRoutes() {
        var fixture = new Fixture();
        fixture.fullDirectoryResponse = true;
        withHttp(fixture, web -> {
            for (String path : List.of("/api/identity/users/sync", "/api/admin/auth/investment/identities/bind")) {
                var missing = web.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(Map.of("bindings", List.of())).exchangeToMono(r -> r.toEntity(String.class)).block();
                check(missing.getStatusCode().value() == 401, "迁移管理入口拒绝匿名 " + path);
                for (String role : List.of("member", "key")) {
                    var denied = web.post().uri(path).header("X-Synthetic-Role", role).contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(Map.of("bindings", List.of())).exchangeToMono(r -> r.toEntity(String.class)).block();
                    check(denied.getStatusCode().value() == 403,
                            "迁移管理入口拒绝 " + role + " " + path + " 实际HTTP " + denied.getStatusCode());
                }
            }
            var empty = web.post().uri("/api/admin/auth/investment/identities/bind").header("X-Synthetic-Role", "admin")
                    .bodyValue(Map.of("bindings", List.of())).exchangeToMono(r -> r.toEntity(String.class)).block();
            check(empty.getStatusCode().value() == 400 && empty.getBody().contains("VALIDATION_FAILED"), "管理员提交空绑定被拒绝");
            var sync = web.post().uri("/api/identity/users/sync").header("X-Synthetic-Role", "admin")
                    .exchangeToMono(r -> r.toEntity(Map.class)).block();
            check(sync.getStatusCode().value() == 200 && sync.getBody().get("count").equals(0)
                    && sync.getHeaders().getFirst("X-Request-Id").equals(sync.getBody().get("batchId")),
                    "管理员可用一条请求调用全量同步并取得批次详情");
        });
    }
    static RoleRow memberRole(Fixture f) {
        var role = new RoleRow();
        f.p.initialize(role);
        role.id = "platform-member";
        role.name = "合成成员";
        role.enabled = true;
        return role;
    }
    static void maintenanceLogin() {
        Fixture f = new Fixture();
        String path = "/api/auth/maintenance-login";
        String password = HexFormat.of().formatHex(new java.security.SecureRandom().generateSeed(32));
        withHttp(f, web -> {
            var unconfigured = web.post().uri(path).header("X-Forwarded-Proto", "https")
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("password", password))
                    .exchangeToMono(response -> response.toEntity(String.class)).block();
            check(unconfigured.getStatusCode().value() == 404 && unconfigured.getHeaders().getFirst("Set-Cookie") == null,
                    "应急登录未配置时返回404且不签发会话，实际状态 " + unconfigured.getStatusCode());
            var simulated = web.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("userId", "star", "password", password))
                    .exchangeToMono(response -> response.toEntity(String.class)).block();
            check(simulated.getStatusCode().value() == 503 && simulated.getBody().contains("LOGIN_DISABLED")
                    && simulated.getHeaders().getFirst("Set-Cookie") == null, "停用模式下旧接口拒绝登录");
        });

        f.maintenanceProperties = Map.of("platform.maintenance-login.password-sha256", f.identities.digest(password));
        String now = Instant.now().toString();
        f.users.createUser("star", "star", null, fields("name", "合成管理员", "userName", "star",
                "profileSource", "LOCAL", "enabled", true, "profileSyncedAt", now, "membershipSyncedAt", now));
        var star = (UserRow) f.memory.table("User").get("star");
        star.platformAdmin = true;
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MaintenanceLoginController.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            withHttp(f, web -> {
                var plain = web.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(Map.of("password", password))
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(plain.getStatusCode().value() == 403 && plain.getBody().contains("HTTPS_REQUIRED"),
                        "应急口令必须使用HTTPS提交");
                var denied = web.post().uri(path).header("X-Forwarded-Proto", "https")
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("password", "0".repeat(64)))
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(denied.getStatusCode().value() == 401 && denied.getHeaders().getFirst("Set-Cookie") == null
                        && f.memory.table("LoginSession").isEmpty(), "错误口令不签发会话");
                var key = web.post().uri(path).header("X-Forwarded-Proto", "https").header("X-Synthetic-Role", "key")
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("password", password))
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(key.getStatusCode().value() == 403 && key.getHeaders().getFirst("Set-Cookie") == null,
                        "API Key不能建立管理员会话");
                var login = web.post().uri(path).header("X-Forwarded-Proto", "https")
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("password", password, "userId", "other"))
                        .exchangeToMono(response -> response.toEntity(Actor.class)).block();
                check(login.getStatusCode().value() == 200 && login.getBody().admin() && login.getBody().userId().equals("star"),
                        "正确口令只登录固定的star账号");
                String cookie = login.getHeaders().getFirst("Set-Cookie");
                String cookieAttributes = cookie == null ? "" : cookie.substring(cookie.indexOf(';') + 1).toLowerCase(Locale.ROOT);
                check(cookieAttributes.contains("secure") && cookieAttributes.contains("httponly")
                        && cookieAttributes.contains("samesite=lax") && cookieAttributes.contains("max-age=3600")
                        && "no-store".equals(login.getHeaders().getCacheControl()), "会话Cookie和认证响应安全属性");
                var current = web.get().uri("/api/auth/me").header("Cookie", cookie.split(";", 2)[0])
                        .retrieve().bodyToMono(Actor.class).block();
                check(current.admin() && current.userId().equals("star"), "应急会话通过原身份过滤器鉴权");
                star.platformAdmin = false;
                var revoked = web.post().uri(path).header("X-Forwarded-Proto", "https")
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("password", password))
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(revoked.getStatusCode().value() == 403 && revoked.getBody().contains("star 当前没有平台管理员权限")
                        && revoked.getHeaders().getFirst("Set-Cookie") == null
                        && f.memory.table("LoginSession").size() == 1, "管理员角色撤销后不签发新会话");
                star.enabled = false;
                var disabled = web.post().uri(path).header("X-Forwarded-Proto", "https")
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("password", password))
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(disabled.getStatusCode().value() == 403 && disabled.getHeaders().getFirst("Set-Cookie") == null
                        && f.memory.table("LoginSession").size() == 1, "账号停用后不签发新会话");
            });
            f.profiles = new String[]{"local"};
            star.enabled = true;
            star.platformAdmin = true;
            withHttp(f, web -> {
                var externalHost = web.post().uri(path).header(HttpHeaders.HOST, "verification.invalid")
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("password", password))
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(externalHost.getStatusCode().value() == 403 && externalHost.getHeaders().getFirst("Set-Cookie") == null,
                        "local环境拒绝非回环Host的HTTP登录");
                var local = web.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(Map.of("password", password))
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(local.getStatusCode().value() == 200 && local.getBody().contains("\"userId\":\"star\""),
                        "local环境允许回环HTTP登录，实际状态 " + local.getStatusCode());
                String cookie = local.getHeaders().getFirst("Set-Cookie");
                String attributes = cookie == null ? "" : cookie.substring(cookie.indexOf(';') + 1).toLowerCase(Locale.ROOT);
                check(attributes.contains("httponly") && attributes.contains("samesite=lax") && !attributes.contains("secure"),
                        "本地HTTP签发浏览器可回传的会话Cookie");
                var current = web.get().uri("/api/auth/me").header("Cookie", cookie.split(";", 2)[0])
                        .retrieve().bodyToMono(Actor.class).block();
                check(current.admin() && "star".equals(current.userId()), "本地HTTP会话通过真实身份过滤器");
            });
            f.profiles = new String[]{"local", "prod"};
            withHttp(f, web -> {
                var result = web.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(Map.of("password", password))
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(result.getStatusCode().value() == 403 && result.getBody().contains("HTTPS_REQUIRED")
                        && result.getHeaders().getFirst("Set-Cookie") == null, "同时启用prod时仍需HTTPS");
            });
            var messages = logs.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
            check(messages.stream().anyMatch(line -> line.contains("outcome=SUCCESS requestId=") && line.contains("traceId="))
                    && messages.stream().anyMatch(line -> line.contains("outcome=FAILED requestId=") && line.contains("errorCode=INVALID_CREDENTIALS"))
                    && messages.stream().noneMatch(line -> line.contains(password) || line.contains(f.identities.digest(password))),
                    "应急登录成功和失败均可关联请求且不记录口令或摘要");
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }
    static void maintenanceUserSelection() {
        Fixture f = new Fixture();
        f.profiles = new String[]{"local"};
        String path = "/api/auth/maintenance-login";
        String accountId = "fixture-user-liyu";
        String starPassword = HexFormat.of().formatHex(new java.security.SecureRandom().generateSeed(32));
        String otherPassword = HexFormat.of().formatHex(new java.security.SecureRandom().generateSeed(32));
        f.maintenanceProperties = Map.of(
                "platform.maintenance-login.password-sha256", f.identities.digest(starPassword),
                "platform.maintenance-login.accounts[v_liyu].user-id", accountId,
                "platform.maintenance-login.accounts[v_liyu].password-sha256", f.identities.digest(otherPassword));
        String now = Instant.now().toString();
        f.users.createUser("star", "star", null, fields("name", "合成管理员", "userName", "star",
                "profileSource", "LOCAL", "enabled", true, "profileSyncedAt", now, "membershipSyncedAt", now));
        ((UserRow) f.memory.table("User").get("star")).platformAdmin = true;
        f.users.createUser(accountId, accountId, null, fields("name", "合成成员", "userName", "v_liyu",
                "profileSource", "USERHUB", "enabled", true, "profileSyncedAt", now, "membershipSyncedAt", now));
        withHttp(f, web -> {
            for (var body : List.of(Map.of("userName", "v_liyu", "password", starPassword),
                    Map.of("userName", "star", "password", otherPassword),
                    Map.of("userName", "unlisted", "password", otherPassword),
                    Map.of("userName", "", "password", starPassword))) {
                var denied = web.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                        .exchangeToMono(response -> response.toEntity(String.class)).block();
                check(denied.getStatusCode().value() == 401 && denied.getHeaders().getFirst("Set-Cookie") == null,
                        "应急口令只能登录其绑定账号");
            }
            check(f.memory.table("LoginSession").isEmpty(), "无效账号请求不落库");
            var matching = web.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("userName", "v_liyu", "password", otherPassword, "userId", "star"))
                    .exchangeToMono(response -> response.toEntity(String.class)).block();
            check(matching.getStatusCode().value() == 200 && matching.getBody().contains(accountId),
                    "v_liyu 应急登录使用服务端绑定的现有人，实际状态 " + matching.getStatusCode());
            String cookie = matching.getHeaders().getFirst("Set-Cookie");
            var current = web.get().uri("/api/auth/me").header("Cookie", cookie.split(";", 2)[0])
                    .retrieve().bodyToMono(Actor.class).block();
            check(accountId.equals(current.userId()) && !current.admin(), "应急登录沿用该成员已有权限");
            ((UserRow) f.memory.table("User").get(accountId)).enabled = false;
            var disabled = web.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("userName", "v_liyu", "password", otherPassword))
                    .exchangeToMono(response -> response.toEntity(String.class)).block();
            check(disabled.getStatusCode().value() == 403 && disabled.getHeaders().getFirst("Set-Cookie") == null,
                    "v_liyu 停用后拒绝应急登录");
        });
    }
    static void sql()throws Exception {
        Configuration config=new Configuration();
        for(String file:List.of("identity/IdentityMapper.xml","externalauth/ExternalAuthMapper.xml","access/AccessMapper.xml","role/RoleMapper.xml")) {
            Path path=Path.of("server/src/main/resources/mapper",file);try(var input=Files.newInputStream(path)){new XMLMapperBuilder(input,config,path.toString(),config.getSqlFragments()).parse();}
        }
        String prefix="com.shenzhenenergy.newplatform.persistence.externalauth.ExternalAuthMapper.";
        for(String method:List.of("connectors","countConnectors","entries","countEntries","loginEvents","countLoginEvents","configEvents","countConfigEvents")) {
            var sql=config.getMappedStatement(prefix+method).getBoundSql(fields("q","合成","connectorId","business","outcome","SUCCESS","page",new PageRequest(1,20))).getSql();check(sql.contains("SELECT"),"真实Mapper动态SQL "+method);
        }
        for(String method:List.of("rootOrganizations","countRootOrganizations"))for(Object q:Arrays.asList(null,"下级组织")){
            String sql=config.getMappedStatement(prefix+method).getBoundSql(fields("q",q,"page",new PageRequest(1,13))).getSql();
            check(sql.contains("parent_id IS NULL")&&sql.contains("directory_present")&&sql.contains("synced_at IS NOT NULL")&&sql.contains("status_cd='VALID'"),"顶级组织分页和搜索固定根级及有效条件 "+method);
        }
        for(String method:List.of("grantedActionsForResources","matchingBundleActions","accessibleResourceIds")) {
            String generated=config.getMappedStatement("com.shenzhenenergy.newplatform.persistence.access.AccessMapper."+method).getBoundSql(fields("userId","external-user","orgIds",List.of("external-org"),"resourceIds",List.of("resource"),"bundleIds",List.of("bundle"))).getSql();
            check(generated.contains("actor_user.profile_source='AUTH_CONNECTOR'")&&generated.contains("actor_user.enabled"),"外部用户资源权限保留来源与停用边界 "+method);
        }
        String missing=config.getMappedStatement("com.shenzhenenergy.newplatform.persistence.identity.IdentityMapper.markMissingOrganizations").getBoundSql(Map.of("batchId","synthetic")).getSql();
        check(missing.contains("directory_source='USERHUB'"),"用户中心缺席标记不覆盖外部组织");
        check(config.getMappedStatement("com.shenzhenenergy.newplatform.persistence.identity.IdentityMapper.findUser").getBoundSql(Map.of("id","synthetic")).getSql().contains("profile_source"),"认证人员包含资料来源列");
    }
    static class Fixture {
        String[] profiles = {"prod"};
        Map<String, Object> maintenanceProperties = Map.of();
        final Memory memory=new Memory();
        final PersistenceSupport p=new PersistenceSupport(JSON,memory.mapper(TransactionMapper.class),new TransactionTemplate(new Transactions(memory)));
        final IdentityData users=new IdentityData(memory.mapper(IdentityMapper.class),p);
        final ExternalAuthData data=new ExternalAuthData(memory.mapper(ExternalAuthMapper.class),p);
        final RoleData roles=new RoleData(memory.mapper(RoleMapper.class),p);
        int calls;boolean remoteInsideTransaction;Map<String,Object> response=response();
        final WebClient.Builder builder=WebClient.builder().exchangeFunction(request->{calls++;remoteInsideTransaction|=memory.inTransaction;return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type","application/json").body(json(response)).build());});
        boolean fullDirectoryResponse;
        final UserHubService hub = new UserHubService(users, new UserHubClient(WebClient.builder().exchangeFunction(request -> {
            if (fullDirectoryResponse && "/userhub/rest/selectPageQuery".equals(request.url().getPath())) {
                return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type", "application/json")
                        .body(json(fields("success", true, "code", 200, "data", List.of(), "total", 0))).build());
            }
            return Mono.error(new AssertionError("外部用户不得访问用户中心"));
        }).build(), null, "https://userhub.invalid", "", "none"), null);
        final IdentityService identities=new IdentityService(users,roles,hub,null,"disabled","");
        final ExternalAuthClient client=new ExternalAuthClient(builder);
        final BusinessAuthAdapterRegistry adapters;
        final AuthConfigurationService config;
        final AuthTicketService service;
        Fixture(BusinessAuthAdapter... additionalAdapters) {
            var syntheticAdapters = java.util.stream.Stream.of("business","second","rollback","config","new-system","upstream","http")
                    .<BusinessAuthAdapter>map(code -> new BusinessAuthAdapter() {
                        public String businessCode(){return code;}
                        public ExternalAuthResult verify(AuthConnectorRow connector,AuthAttempt attempt,String ticket){
                            var request=client.request(connector,attempt,HttpMethod.POST).contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("ticket",ticket));
                            return ExternalAuthResult.parse(client.exchange(connector,request));
                        }
                    });
            adapters = new BusinessAuthAdapterRegistry(java.util.stream.Stream.concat(syntheticAdapters, java.util.Arrays.stream(additionalAdapters)).toList());
            config = new AuthConfigurationService(data, users, adapters);
            service = new AuthTicketService(data, users, identities, roles, config, adapters);
        }
        final Actor admin=new Actor("admin","合成管理员",List.of(),List.of(),List.of(),true,Map.of(),"","");
        void register(String code){BusinessSystemRow row=new BusinessSystemRow();row.id=code;row.name="合成业务系统";p.initialize(row);memory.table("BusinessSystem").put(code,row);}
        void configure(String connector,String entry){
            register(connector);
            users.createOrganization("local-root",null,null,fields("name","既有顶级组织","type","COMPANY","parentId","","enabled",true,"directoryPresent",true,"syncedAt",Instant.now().toString()));
            config.saveConnector(admin,connector,fields("name","合成业务系统","enabled",true,"verifyUrl","https://synthetic.invalid/verify","timeoutSeconds",10,"organizationBindingMode","EXISTING_ORG","rootOrgId","local-root"));
            config.saveEntry(admin,entry,fields("connectorId",connector,"enabled",true,"credentialLocation","QUERY","credentialName","ticket","defaultTarget","/workbench","targetAllowlist",List.of("/workbench","/agents/*")));
        }
    }
    static class Memory {
        Map<String,Map<String,DomainRow>> tables=new LinkedHashMap<>();Set<String> tickets=new HashSet<>();String fail;boolean inTransaction;
        RoleRow defaultMember;
        Map<String,DomainRow> table(String name){return tables.computeIfAbsent(name,key->new LinkedHashMap<>());}
        @SuppressWarnings("unchecked") <T>T mapper(Class<T> type){return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class[]{type},(proxy,method,args)->{
            String op=method.getName();if(op.equals(fail))throw new IllegalStateException("合成写入失败");
            Object arg=args==null||args.length==0?null:args[0];
            if(op.equals("lock"))return null;
            if(type==RoleMapper.class&&op.equals("find"))return "platform-member".equals(arg) ? defaultMember : null;
            if(type==RoleMapper.class&&op.equals("hasAssignmentHistory"))return table("RoleAssignment").values().stream()
                    .map(RoleAssignmentRow.class::cast).anyMatch(row -> row.roleId.equals(arg) && row.subjectUserId.equals(args[1]));
            if(type==RoleMapper.class&&op.equals("assigned"))return false;
            if(type==RoleMapper.class&&op.equals("assign")){var row=(RoleAssignmentRow)arg;table("RoleAssignment").put(row.id,row);return 1;}
            if(op.equals("investmentBindingCandidates")) {
                var bindings = (List<InvestmentIdentityBinding>) args[1];
                return bindings.stream().map(binding -> {
                    String login = binding.investmentLoginName();
                    var existing = table("ExternalIdentity").values().stream().map(ExternalIdentityRow.class::cast)
                            .filter(row -> row.externalSubjectId.equals(login)).findFirst();
                    if (existing.isPresent())
                        return new InvestmentIdentityBinding.Candidate(login, existing.get().platformUserId, "ALREADY_BOUND");
                    return table("User").values().stream().map(UserRow.class::cast).filter(row -> login.equals(row.userName))
                            .findFirst().map(row -> new InvestmentIdentityBinding.Candidate(login, row.id, "CREATABLE"))
                            .orElseGet(() -> new InvestmentIdentityBinding.Candidate(login, null, "USER_NOT_FOUND"));
                }).toList();
            }
            if(op.equals("insertPreboundIdentities")) {
                var rows = (List<ExternalIdentityRow>) arg;
                rows.forEach(row -> {
                    row.pendingFirstLogin = true;
                    table("ExternalIdentity").put(row.id, row);
                });
                return rows.size();
            }
            if(op.equals("findUser")){UserRow row=(UserRow)table("User").get(arg);if(row==null)return null;row.orgIdsJson=json(table("UserOrg").values().stream().map(UserOrgRow.class::cast).filter(r->r.userId.equals(row.id)&&"VALID".equals(r.statusCd)).map(r->r.orgId).toList());row.rolesJson="[]";row.capabilitiesJson="[]";row.roleNamesJson="[]";row.externalAuthAvailable=table("ExternalIdentity").values().stream().map(ExternalIdentityRow.class::cast).anyMatch(i->i.platformUserId.equals(row.id)&&i.enabled&&((AuthConnectorRow)table("AuthConnector").get(i.connectorId)).enabled);return JSON.convertValue(row,UserRow.class);}
            if(op.equals("findLoginSession")){LoginSessionRow row=(LoginSessionRow)table("LoginSession").get(arg);if(row==null||!"VALID".equals(row.statusCd))return null;row.authSourceEnabled=row.authConnectorId==null||((AuthConnectorRow)table("AuthConnector").get(row.authConnectorId)).enabled&&((AuthEntryRow)table("AuthEntry").get(row.authEntryId)).enabled;return JSON.convertValue(row,LoginSessionRow.class);}
            if(op.equals("deleteLoginSession")) {
                DomainRow row = table("LoginSession").get(arg);
                if (row == null) return 0;
                row.statusCd = "DELETED";
                return 1;
            }
            if(op.equals("businessSystems"))return table("BusinessSystem").values().stream().map(BusinessSystemRow.class::cast).map(row->{var copy=JSON.convertValue(row,BusinessSystemRow.class);copy.configured=table("AuthConnector").containsKey(row.id);return copy;}).toList();
            if(op.equals("rootOrganizations")||op.equals("countRootOrganizations")){
                var roots=table("Organization").values().stream().map(OrganizationRow.class::cast).filter(row->row.parentId==null&&row.enabled&&row.directoryPresent&&row.syncedAt!=null&&"VALID".equals(row.statusCd)).filter(row->arg==null||(row.name+" "+row.id).contains(arg.toString())).sorted(Comparator.comparing(row->row.name)).toList();
                if(op.equals("countRootOrganizations"))return (long)roots.size();
                PageRequest page=(PageRequest)args[1];return roots.stream().skip(page.offset()).limit(page.pageSize()).toList();
            }
            if(op.equals("rootOrganization"))return table("ExternalOrg").values().stream().map(ExternalOrgRow.class::cast).filter(row->row.connectorId.equals(arg)&&row.platformOrgId.equals(args[1])).findFirst().orElse(null);
            if(op.startsWith("find")){DomainRow row=table(op.substring(4)).get(arg);return row==null?null:JSON.convertValue(row,row.getClass());}
            if(op.equals("insertUserOrg")){UserOrgRow row=(UserOrgRow)arg;table("UserOrg").put(row.userId+":"+row.orgId,row);return 1;}
            if(op.startsWith("insert")||op.startsWith("update")){DomainRow row=(DomainRow)arg;String name=op.startsWith("insert")?op.substring(6):op.substring(6);table(name).put(row.id,JSON.convertValue(row,row.getClass()));return 1;}
            if(op.equals("clearUserOrgs")){for(DomainRow r:table("UserOrg").values())if(((UserOrgRow)r).userId.equals(arg))r.statusCd="DELETED";return 1;}
            if(op.equals("restoreUserOrg")){UserOrgRow row=(UserOrgRow)arg;String key=row.userId+":"+row.orgId;if(!table("UserOrg").containsKey(key))return 0;table("UserOrg").put(key,row);return 1;}
            if(op.equals("identity"))return table("ExternalIdentity").values().stream().map(ExternalIdentityRow.class::cast).filter(r->r.connectorId.equals(arg)&&r.externalSubjectId.equals(args[1])).findFirst().map(r->JSON.convertValue(r,ExternalIdentityRow.class)).orElse(null);
            if(op.equals("organization"))return table("ExternalOrg").values().stream().map(ExternalOrgRow.class::cast).filter(r->r.connectorId.equals(arg)&&r.externalOrgId.equals(args[1])).findFirst().orElse(null);
            if(op.equals("organizationMappings"))return table("ExternalOrg").values().stream().map(ExternalOrgRow.class::cast).filter(r->r.connectorId.equals(arg)).count();
            if(op.equals("rootBindings"))return table("AuthConnector").values().stream().map(AuthConnectorRow.class::cast).filter(r->r.enabled&&r.rootOrgId.equals(arg)&&!r.id.equals(args[1])).count();
            if(op.equals("claimTicket"))return tickets.add(arg+":"+args[1])?1:0;
            throw new AssertionError("未实现的探针SQL "+op);
        });}
        String snapshot(){return json(fields("tables",tables,"tickets",tickets));}
        record Snapshot(Map<String,Map<String,DomainRow>> tables,Set<String> tickets){}
        Snapshot copy(){Map<String,Map<String,DomainRow>> copy=new LinkedHashMap<>();tables.forEach((name,rows)->{Map<String,DomainRow> next=new LinkedHashMap<>();rows.forEach((id,row)->next.put(id,JSON.convertValue(row,row.getClass())));copy.put(name,next);});return new Snapshot(copy,new HashSet<>(tickets));}
    }
    static class Transactions extends AbstractPlatformTransactionManager {
        final Memory memory;Tx current;
        Transactions(Memory memory){this.memory=memory;}
        static class Tx implements SmartTransactionObject {boolean active,rollbackOnly;Memory.Snapshot snapshot;public boolean isRollbackOnly(){return rollbackOnly;}public void flush(){}}
        protected Object doGetTransaction(){return current==null?new Tx():current;}
        protected boolean isExistingTransaction(Object tx){return ((Tx)tx).active;}
        protected void doBegin(Object tx,TransactionDefinition definition){current=(Tx)tx;current.active=true;current.snapshot=memory.copy();memory.inTransaction=true;}
        protected void doCommit(DefaultTransactionStatus status){}
        protected void doRollback(DefaultTransactionStatus status){Memory.Snapshot snapshot=((Tx)status.getTransaction()).snapshot;memory.tables=snapshot.tables;memory.tickets=snapshot.tickets;}
        protected void doSetRollbackOnly(DefaultTransactionStatus status){((Tx)status.getTransaction()).rollbackOnly=true;}
        protected void doCleanupAfterCompletion(Object tx){current=null;memory.inTransaction=false;}
    }
}
