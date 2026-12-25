#!/usr/bin/env python3
"""提取当前create/enqueue与RecordStore.locked，使用真实Spring事务和内存Mapper故障注入；无Java测试类。"""
from pathlib import Path
import hashlib
import json
import os
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
SOURCE = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge/MemoryService.java'
STORE = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/core/RecordStore.java'
OUTPUT = ROOT / 'runtime/fixtures/knowledge'
EVIDENCE = ROOT / 'evidence/acceptance/knowledge'
JDK = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home')


def method(text, signature):
    """按完整方法边界提取生产代码，不手写一份create替身。"""
    start = text.index(signature)
    opened = text.index('{', start)
    depth, end = 1, opened + 1
    while depth:
        depth += (text[end] == '{') - (text[end] == '}')
        end += 1
    return text[start:end]


def main():
    """仅在专属临时目录执行JShell，检查成功标记与失败标记后才报告通过。"""
    source, record_store = SOURCE.read_text(), STORE.read_text()
    create = method(source, 'public Map<String, Object> create(')
    enqueue = method(source, 'private void enqueue(').replace('private void', 'void', 1)
    locked = method(record_store, 'public <T>T locked(')
    OUTPUT.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix='memory-atomic-', dir=OUTPUT))
    jars = [ROOT / '.cache/m2' / path for path in (
        'org/springframework/spring-tx/7.0.6/spring-tx-7.0.6.jar',
        'org/springframework/spring-core/7.0.6/spring-core-7.0.6.jar',
        'org/springframework/spring-beans/7.0.6/spring-beans-7.0.6.jar',
        'commons-logging/commons-logging/1.3.6/commons-logging-1.3.6.jar')]
    assert all(path.is_file() for path in jars), '需要父已构建的固定Spring依赖缓存'
    snippet = '''import java.util.*;
import java.util.function.*;
import java.time.*;
import java.nio.charset.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
record Actor(String userId) {}
record Row(Map<String,Object> data) {}
class KnowledgeTypes { record Memory(String id,String ownerId,String content,List<String> tags,String contentHash,String status,String createdAt,String updatedAt) {} }
class FileService { static String hash(byte[] bytes) {return java.util.HexFormat.of().formatHex(bytes);} }
class Values { static String id(){return UUID.randomUUID().toString();} @SuppressWarnings("unchecked") static List<String> strings(Map<String,Object> input,String key){return (List<String>)input.getOrDefault(key,List.of());} }
class Tx implements SmartTransactionObject { boolean active; boolean rollbackOnly; public boolean isRollbackOnly(){return rollbackOnly;} }
class MemoryMapper { Map<String,Row> rows=new LinkedHashMap<>(); boolean failJob; boolean failMemory; void lock(long key) {} }
class Manager extends AbstractPlatformTransactionManager {
    final MemoryMapper mapper; final Tx tx=new Tx(); Map<String,Row> before;
    Manager(MemoryMapper mapper){this.mapper=mapper;}
    protected Object doGetTransaction(){return tx;}
    protected boolean isExistingTransaction(Object current){return ((Tx)current).active;}
    protected void doBegin(Object current,TransactionDefinition definition){tx.active=true;tx.rollbackOnly=false;before=new LinkedHashMap<>(mapper.rows);}
    protected void doCommit(DefaultTransactionStatus status){}
    protected void doRollback(DefaultTransactionStatus status){mapper.rows.clear();mapper.rows.putAll(before);}
    protected void doSetRollbackOnly(DefaultTransactionStatus status){tx.rollbackOnly=true;}
    protected void doCleanupAfterCompletion(Object current){tx.active=false;tx.rollbackOnly=false;}
}
class ProbeStore {
    final MemoryMapper mapper=new MemoryMapper(); final TransactionTemplate transactions=new TransactionTemplate(new Manager(mapper));
    long hash(String value){return value.hashCode();}
    LOCKED_METHOD
    Row create(String kind,String id,String owner,String resource,Map<String,Object> data){return locked(kind+":"+id,()->{if(kind.equals("memory-vector-job")&&mapper.failJob||kind.equals("memory")&&mapper.failMemory)throw new IllegalStateException("INJECTED_MAPPER_FAILURE");Row row=new Row(new LinkedHashMap<>(data));mapper.rows.put(kind+":"+id,row);return row;});}
    Row get(String kind,String id){return mapper.rows.get(kind+":"+id);}
    Map<String,Object> map(KnowledgeTypes.Memory item){return new LinkedHashMap<>(Map.of("id",item.id(),"ownerId",item.ownerId(),"content",item.content(),"contentHash",item.contentHash(),"createdAt",item.createdAt(),"updatedAt",item.updatedAt(),"status",item.status(),"tags",item.tags()));}
}
ProbeStore store=new ProbeStore();
boolean configured=true;
boolean indexConfigured(){return configured;}
String requiredContent(Map<String,Object> input){return String.valueOf(input.get("content"));}
Map<String,Object> publicData(Row row){return row.data();}
ENQUEUE_METHOD
CREATE_METHOD
void verify(String name,boolean passed){if(!passed)throw new AssertionError(name);System.out.println("PASS "+name);}
{
    var saved=create(new Actor("alice"),Map.of("content","synthetic"));
    verify("configured-create-commits-memory-and-job",store.mapper.rows.size()==2&&saved.get("indexStatus").equals("QUEUED"));
    store.mapper.rows.clear();store.mapper.failJob=true;boolean failed=false;
    try{create(new Actor("alice"),Map.of("content","synthetic"));}catch(IllegalStateException expected){failed=true;}
    verify("job-insert-failure-rolls-back-memory",failed&&store.mapper.rows.isEmpty());
    store.mapper.failJob=false;store.mapper.failMemory=true;failed=false;
    try{create(new Actor("alice"),Map.of("content","synthetic"));}catch(IllegalStateException expected){failed=true;}
    verify("memory-insert-failure-leaves-no-job",failed&&store.mapper.rows.isEmpty());
    store.mapper.failMemory=false;configured=false;
    saved=create(new Actor("alice"),Map.of("content","synthetic"));
    verify("unconfigured-create-commits-text-only",store.mapper.rows.size()==1&&saved.get("indexStatus").equals("NOT_CONFIGURED"));
    System.out.println("MEMORY_CREATE_ATOMIC_PASSED checks=4");
}
/exit
'''.replace('LOCKED_METHOD', locked).replace('ENQUEUE_METHOD', enqueue).replace('CREATE_METHOD', create)
    script = work / 'memory-atomic.jsh'; script.write_text(snippet)
    command = [str(JDK / 'bin/jshell'), '--feedback', 'concise',
               '--class-path', os.pathsep.join(map(str, jars)),
               '-J-Djava.util.prefs.userRoot=' + str(work / 'preferences'), str(script)]
    result = subprocess.run(command, cwd=ROOT, text=True, capture_output=True, timeout=60)
    output = result.stdout + result.stderr
    (EVIDENCE / 'memory-create-atomic.log').write_text(output)
    print(output, end='')
    passed = result.returncode == 0 and output.count('PASS ') == 4 and 'MEMORY_CREATE_ATOMIC_PASSED checks=4' in output
    passed = passed and '|  Error:' not in output and 'Exception ' not in output
    report = {'exitCode': result.returncode, 'passed': passed, 'checks': output.count('PASS '), 'command': command,
              'sourceSha256': hashlib.sha256(SOURCE.read_bytes()).hexdigest(),
              'scope': '当前create/enqueue和RecordStore.locked原方法，真实Spring7 TransactionTemplate与内存Mapper故障注入；不等同实际PG事务验收'}
    (EVIDENCE / 'memory-create-atomic.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    assert passed, 'JShell原子创建故障注入未取得完整成功证据'
    print('MEMORY_CREATE_ATOMIC_WRAPPER_PASSED')


if __name__ == '__main__':
    main()
