#!/usr/bin/env python3
"""以当前生产源码运行隔离JShell与Vue语法核验，不连接数据库、不启动服务、不新增Java测试类。"""
from pathlib import Path
import hashlib
import json
import os
import re
import subprocess

ROOT = Path(__file__).resolve().parents[3]
OUT = ROOT / 'evidence/gaps/governance-pure'
JDK = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home')
SOURCE = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform'
FILES = ['core/ApiException.java', 'core/Values.java', 'core/RecordDocument.java', 'identity/Actor.java', 'identity/ExecutionScope.java', 'operations/AuditChainService.java', 'runtime/UsageService.java', 'operations/OperationsQueryService.java', 'operations/OperationsQueryController.java']


def snippet(name):
    """仅移除包导入和Spring组件注解，业务方法使用当前原文而非复制实现。"""
    body = (SOURCE / name).read_text()
    body = re.sub(r'^import [^\n]+;\n|^package [^\n]+;\n|^@Service\n', '', body, flags=re.M)
    # JShell将独立多注解行误判为语句，合并声明行而不改变生产控制器注解。
    return re.sub(r'(@RestController[^\n]*)\n(public )', r'\1 \2', body)


def main():
    """持久化源码摘要、实际命令、退出码和成功标记，拒绝JShell假成功。"""
    OUT.mkdir(parents=True, exist_ok=True)
    # 两个JShell JVM的偏好缓存均留在本次验证证据目录。
    preferences = OUT / 'preferences'
    preferences.mkdir(exist_ok=True)
    jars = [next((ROOT / '.cache/m2').glob(pattern)) for pattern in ['org/springframework/spring-tx/*/spring-tx-*.jar', 'org/springframework/spring-core/*/spring-core-*.jar', 'org/springframework/spring-beans/*/spring-beans-*.jar', 'org/springframework/spring-context/*/spring-context-*.jar', 'org/springframework/spring-aop/*/spring-aop-*.jar', 'org/springframework/spring-web/*/spring-web-*.jar', 'org/springframework/spring-webflux/*/spring-webflux-*.jar', 'io/projectreactor/reactor-core/*/reactor-core-*.jar', 'org/reactivestreams/reactive-streams/*/reactive-streams-*.jar', 'commons-logging/commons-logging/*/commons-logging-*.jar', 'org/slf4j/slf4j-api/*/slf4j-api-*.jar']]
    prelude = '''import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.concurrent.atomic.*;
import java.time.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.slf4j.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.*;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
class Manager implements PlatformTransactionManager { public TransactionStatus getTransaction(TransactionDefinition d){return new SimpleTransactionStatus();} public void commit(TransactionStatus s){} public void rollback(TransactionStatus s){} }
class RecordStore {
    final Map<String,RecordDocument> rows=new LinkedHashMap<>(); boolean failAudit;
    synchronized <T>T locked(String key,Supplier<T> work){var before=new LinkedHashMap<>(rows);try{return work.get();}catch(RuntimeException error){rows.clear();rows.putAll(before);throw error;}}
    synchronized Optional<RecordDocument> find(String kind,String id){return Optional.ofNullable(rows.get(kind+":"+id));}
    synchronized RecordDocument get(String kind,String id){return find(kind,id).orElseThrow(()->new ApiException(404,"NOT_FOUND","synthetic missing"));}
    synchronized List<RecordDocument> list(String kind){return rows.values().stream().filter(row->row.kind().equals(kind)).toList();}
    synchronized RecordDocument create(String kind,String id,String owner,String resource,Map<String,Object> data){if(failAudit&&kind.equals("runtime-audit"))throw new IllegalStateException("synthetic failure");if(find(kind,id).isPresent())throw new IllegalStateException("duplicate synthetic");return save(kind,id,owner,resource,data);}
    synchronized RecordDocument save(String kind,String id,String owner,String resource,Map<String,Object> data){var previous=find(kind,id);var row=new RecordDocument(kind,id,owner,resource,new LinkedHashMap<>(data),previous.map(RecordDocument::version).orElse(0L)+1,Instant.now().toString(),Instant.now().toString());rows.put(kind+":"+id,row);return row;}
}
class IdentityService { final RecordStore records; IdentityService(RecordStore records){this.records=records;} Actor actor(String id){var data=records.get("user",id).data();return new Actor(id,id,Values.strings(data,"orgIds"),Values.strings(data,"roles"));} Actor require(ServerWebExchange exchange){throw new UnsupportedOperationException("isolated controller proxy only");} }
class AgentExecution { static Map<String,Object> object(Object value){return value instanceof Map<?,?> map?(Map<String,Object>)map:Map.of();} }
class PgAgentStateStore { static String key(String... values){return String.join(":",values);} }
'''
    script = prelude + '\n'.join(snippet(name) for name in FILES) + '\n' + (ROOT / 'scripts/verification/gaps/governance-pure.jsh').read_text()
    path = OUT / 'current-source.jsh'
    path.write_text(script)
    command = [str(JDK / 'bin/jshell'), '-J-Djava.io.tmpdir=' + str(OUT), '-R-Djava.io.tmpdir=' + str(OUT), '-J-Djava.util.prefs.userRoot=' + str(preferences), '-R-Djava.util.prefs.userRoot=' + str(preferences), '-J-Djava.util.prefs.systemRoot=' + str(preferences), '-R-Djava.util.prefs.systemRoot=' + str(preferences), '--class-path', os.pathsep.join(map(str,jars)), '--feedback', 'concise', str(path)]
    env = dict(os.environ, TMPDIR=str(OUT), JAVA_HOME=str(JDK))
    result = subprocess.run(command, cwd=ROOT, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=90)
    (OUT / 'jshell.log').write_text(result.stdout)
    passed = len(re.findall(r'^PASS ', result.stdout, re.M))
    ok = result.returncode == 0 and 'GOVERNANCE_PURE_PASSED' in result.stdout and passed >= 20 and not re.search(r'(^FAIL |Error:|错误:|Exception |cannot find symbol|unresolved)', result.stdout, re.M)
    evidence = {'command':command,'cwd':str(ROOT),'exitCode':result.returncode,'passed':passed,'verified':ok,'limitations':['内存RecordStore与事务接口替身，不证明真实PG9.2锁/REQUIRES_NEW效果；需启动后集成验收','未运行统一Maven/Vite构建与数据库写入'],'sources':{name:hashlib.sha256((SOURCE/name).read_bytes()).hexdigest() for name in FILES}}
    (OUT / 'result.json').write_text(json.dumps(evidence,ensure_ascii=False,indent=2))
    print(result.stdout)
    print('GOVERNANCE_WRAPPER_PASSED' if ok else 'GOVERNANCE_WRAPPER_FAILED')
    raise SystemExit(0 if ok else 1)


if __name__ == '__main__':
    main()
