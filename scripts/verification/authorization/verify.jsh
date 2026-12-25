import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.lang.reflect.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.assets.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.access.*;
import org.springframework.web.reactive.function.client.WebClient;
interface Check { void run() throws Exception; }
var passed=new AtomicInteger();var failed=new AtomicInteger();
void verify(String name,Check action){try{action.run();passed.incrementAndGet();System.out.println("PASS "+name);}catch(Throwable e){failed.incrementAndGet();System.out.println("FAIL "+name+" "+e.getClass().getSimpleName()+": "+e.getMessage());}}
void require(boolean value,String message){if(!value)throw new AssertionError(message);}
var documents=new HashMap<String,RecordDocument>();
RecordDocument resource(String id,String owner,List<String> bindings){return new RecordDocument("resource",id,owner,id,Map.of("id",id,"name",id,"type","AGENT","status","PUBLISHED","publishedVersion",1L,"bindings",bindings),1,"2026-01-01T00:00:00Z","2026-01-01T00:00:00Z");}
documents.put("agent",resource("agent","owner",List.of("model")));documents.put("model",resource("model","provider",List.of()));
var assets=new AssetData(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null){@Override public Optional<RecordDocument> findResource(String id){return Optional.ofNullable(documents.get(id));}@Override public RecordDocument getResource(String id){return documents.get(id);}@Override public RecordDocument getResourceVersion(String id){return documents.get(id.split(":")[0]);}};
var identities=new IdentityService(null,null,"mock","","",WebClient.builder(),"","",null,null){@Override public Actor current(Actor a){return a;}};
var mapper=(AccessMapper)java.lang.reflect.Proxy.newProxyInstance(AccessMapper.class.getClassLoader(),new Class[]{AccessMapper.class},(proxy,method,args)->{if(method.getReturnType()==List.class)return List.of();if(method.getReturnType()==boolean.class)return true;return null;});
var access=new AccessService(new AccessData(mapper,null),assets,null,identities);
var owner=new Actor("owner","创建者",List.of("dept-a"),List.of());
verify("owner-maintains-without-fixed-role",()->{for(String action:List.of("USE","VIEW","EDIT","PUBLISH","ASSIGN"))require(access.can(owner,"agent",action),"owner missing "+action);});
verify("owner-batch-actions-match",()->require(access.actionsForResources(owner,List.of(documents.get("agent"))).get("agent").containsAll(List.of("EDIT","PUBLISH","ASSIGN")),"batch lost owner actions"));
verify("private-publish-does-not-share-entry",()->require(!access.can(new Actor("other","其他人",List.of("dept-a"),List.of()),"agent","USE"),"private entry leaked"));
System.out.println("AUTHORIZATION_RESULT passed="+passed+" failed="+failed);
/exit
