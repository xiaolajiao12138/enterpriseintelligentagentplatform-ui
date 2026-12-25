#!/usr/bin/env python3
"""直接载入当前目录/统计生产源码和读取/关系方法，以JShell内存投影核验，无Maven、数据库或Java测试类。"""
from pathlib import Path
import hashlib
import json
import os
import re
import subprocess

ROOT = Path(__file__).resolve().parents[3]
OUTPUT = ROOT / 'evidence/gaps/knowledge/offline'
BASE = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform'
JDK = Path('/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home')


def method(source, signature):
    """提取交付源码的完整方法，不复写一份实现。"""
    start = source.index(signature)
    opening = source.index('{', start)
    depth, end = 1, opening + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[start:end]


def clean(source):
    """移除包、依赖注入注解和import，让原始类在隔离JShell中执行。"""
    source = re.sub(r'^package .*?;\s*', '', source, flags=re.M)
    source = re.sub(r'^import .*?;\s*', '', source, flags=re.M)
    return source.replace('@Service', '').replace('com.shenzhenenergy.newplatform.knowledge.storage.StorageReference', 'StorageReference')


def main():
    """所有脚本、偏好缓存和日志仅写本任务证据目录；成功需要明确PASS计数及无失败片段。"""
    OUTPUT.mkdir(parents=True, exist_ok=True)
    paths = [BASE / name for name in ('core/ApiException.java', 'core/RecordDocument.java', 'core/Values.java', 'identity/Actor.java',
             'knowledge/storage/StorageReference.java', 'knowledge/storage/MaterializedFile.java', 'knowledge/KnowledgeTypes.java',
             'knowledge/PersonalFileCatalog.java', 'knowledge/KnowledgeStatistics.java', 'knowledge/GraphFilters.java')]
    file_source = (BASE / 'knowledge/FileService.java').read_text()
    graph_source = (BASE / 'knowledge/GraphService.java').read_text()
    knowledge_source = (BASE / 'knowledge/KnowledgeService.java').read_text()
    sources = '\n'.join(clean(path.read_text()) for path in paths[:7])
    owner = method((BASE / 'identity/AccessService.java').read_text(), 'public void requireOwner(')
    scaffolding = '''
class RecordStore {
 final Map<String,RecordDocument> rows=new LinkedHashMap<>(); final Set<String> deleted=new HashSet<>(); final ObjectMapper json=new ObjectMapper();
 final List<String> lockEvents=new ArrayList<>(), activeLocks=new ArrayList<>(); Runnable beforeLock;
 Optional<RecordDocument> find(String kind,String id){return Optional.ofNullable(rows.get(kind+":"+id));}
 RecordDocument get(String kind,String id){return find(kind,id).orElseThrow(()->new ApiException(404,"NOT_FOUND","missing"));}
 List<RecordDocument> list(String kind){return rows.values().stream().filter(r->kind.equals(r.kind())).toList();}
 RecordDocument save(String kind,String id,String owner,String resource,Map<String,Object> data){if(deleted.contains(kind+":"+id))throw new ApiException(409,"DELETED_RECORD","deleted");var row=new RecordDocument(kind,id,owner,resource,new LinkedHashMap<>(data),1,"now","now");rows.put(kind+":"+id,row);return row;}
 RecordDocument create(String kind,String id,String owner,String resource,Map<String,Object> data){if(find(kind,id).isPresent())throw new ApiException(409,"CONFLICT","exists");return save(kind,id,owner,resource,data);}
 void delete(String kind,String id){rows.remove(kind+":"+id);deleted.add(kind+":"+id);}
 <T>T locked(String key,java.util.function.Supplier<T> action){if(beforeLock!=null){var pending=beforeLock;beforeLock=null;pending.run();}lockEvents.add(key);activeLocks.add(key);try{return action.get();}finally{activeLocks.remove(activeLocks.size()-1);}}
 Map<String,Object> map(Object value){return json.convertValue(value,new TypeReference<LinkedHashMap<String,Object>>(){});}
 <T>T convert(Object value,Class<T> type){return json.convertValue(value,type);}
}
class AccessService {
 final Set<String> grants=new HashSet<>();
 OWNER_METHOD
 boolean can(Actor actor,String id,String action){return actor.userId().equals("alice")||grants.contains(actor.userId()+":"+id+":"+action);}
 void require(Actor actor,String id,String action){if(!can(actor,id,action))throw new ApiException(403,"PERMISSION_DENIED","denied");}
 void requireUse(ExecutionScope scope,String id){require(scope.actor(),id,"USE");}
}
record ExecutionScope(Actor actor,String runId,String entryResourceId,Map<String,Map<String,Object>> resources){}
class ReadStorage {
 int opens=0; StorageReference last;
 MaterializedFile open(StorageReference reference,long size,String hash){opens++;last=reference;return new MaterializedFile(Path.of("synthetic-object"),false);}
}
class SearchModels {
 int embeds;
 List<List<Double>> embed(ExecutionScope scope,String id,List<String> query){embeds++;return List.of(List.of(0.1,0.2));}
 List<Map<String,Object>> rerank(ExecutionScope scope,String id,String query,List<String> texts,int topK){return List.of();}
}
class SearchVectors {
 int searches; List<Map<String,Object>> hits=List.of();
 List<Map<String,Object>> search(Map<String,Object> config,String collection,List<Double> vector,String docId,long version,int topK){searches++;return hits;}
}
'''.replace('OWNER_METHOD', owner)
    catalog = '\n'.join(clean(path.read_text()) for path in paths[7:])
    file_methods = '\n'.join(method(file_source, signature) for signature in (
        'public List<Map<String, Object>> list(', 'public MaterializedFile openReadable(', 'public MaterializedFile openSource(',
        'public <T> T withAttachmentReferences(', 'private <T> T withOwnerLocks(', 'private KnowledgeTypes.FileEntry readableEntry(',
        'public KnowledgeTypes.FileEntry entry(', 'public Map<String, Object> publicEntry(', 'private StorageReference reference(', 'private void safeId(', 'public void recoverWrites(', 'private void writeState(', 'private String errorCode('))
    read_probe = 'class FileReadProbe { final RecordStore store; final AccessService access; final PersonalFileCatalog catalog; final ReadStorage storage=new ReadStorage(); FileReadProbe(RecordStore s,AccessService a,PersonalFileCatalog c){store=s;access=a;catalog=c;}\n' + file_methods + '\n}'
    graph_methods = '\n'.join(method(graph_source, signature) for signature in (
        'public Map<String, Object> updateRelation(', 'public Map<String, Object> statistics(', 'private RecordDocument graphRecord(',
        'private boolean sourcesVisible(', 'private List<String> checkedSources(', 'private Map<String, Object> withSources(',
        'private Map<String, Object> sourceVersions(', 'private void archive(', 'private static String required(', 'private void requireGraph('))
    graph_probe = 'class GraphProbe { final RecordStore store; final AccessService access; GraphProbe(RecordStore s,AccessService a){store=s;access=a;}\n' + graph_methods + '\n}'
    knowledge_probe = 'class KnowledgeProbe { final RecordStore store; final AccessService access; KnowledgeProbe(RecordStore s,AccessService a){store=s;access=a;}\n' + '\n'.join(method(knowledge_source, sig) for sig in ('public Map<String, Object> statistics(', 'private void requireType(')) + '\n}'
    search_probe = 'class SearchProbe { final RecordStore store; final AccessService access; final SearchModels models=new SearchModels(); final SearchVectors vectors=new SearchVectors(); SearchProbe(RecordStore s,AccessService a){store=s;access=a;}\n' + '\n'.join(method(knowledge_source, sig) for sig in (
        'public Map<String, Object> search(ExecutionScope', 'private Map<String, Object> config(', 'private Map<String, Object> activeIndex(',
        'private List<RecordDocument> chunkRecords(', 'private Map<String, Object> resultItem(', 'private static double number(', 'private static double lexical(')) + '\n}'
    checks = '''
void verify(String label,boolean passed){if(!passed)throw new AssertionError(label);System.out.println("PASS "+label);}
void denied(String label,Runnable action,int expected){boolean hit=false;try{action.run();}catch(ApiException failure){hit=failure.status()==expected;}verify(label,hit);}
{
 var store=new RecordStore();var access=new AccessService();var catalog=new PersonalFileCatalog(store,access);var reads=new FileReadProbe(store,access,catalog);var alice=new Actor("alice","Alice",List.of(),List.of());var bob=new Actor("bob","Bob",List.of(),List.of());
 for(String bad:List.of("../a","/etc/passwd","a/../b","C:\\file","a//b","a/./b","a\\u0001b","a/"))denied("reject-path-"+bad.replaceAll("[^a-zA-Z]","_"),()->PersonalFileCatalog.path(bad),400);
 verify("unicode-recursive-path",PersonalFileCatalog.path("资料/二级/a.txt").equals("资料/二级/a.txt"));
 var ref=StorageReference.local("f1");var file=new KnowledgeTypes.FileEntry("f1","a.txt",9,"text/plain","synthetic","alice","","UPLOAD","now",ref);
 store.create("file","f1","alice","",store.map(file));catalog.uploaded(alice,"f1","a.txt","资料/二级/a.txt");
 verify("folder-tree-created",catalog.folders(alice).size()==2&&catalog.folders(bob).isEmpty());
 denied("cross-user-file-rename",()->catalog.update(bob,"f1","stolen.txt",""),403);denied("cross-user-file-remove",()->catalog.remove(bob,"f1"),403);
 denied("cross-user-download",()->reads.openReadable(bob,"f1"),403);
 catalog.update(alice,"f1","renamed.txt","new/nested");
 verify("rename-move-metadata-only",catalog.metadata(file).get("relativePath").equals("new/nested/renamed.txt")&&reads.entry("f1").storage().equals(ref));
 var parent=catalog.folders(alice).stream().filter(r->r.get("path").equals("new")).findFirst().orElseThrow();catalog.moveFolder(alice,parent.get("id").toString(),"moved");
 verify("recursive-folder-move",catalog.metadata(file).get("directoryPath").equals("moved/nested")&&reads.entry("f1").storage().equals(ref));
 denied("folder-move-own-descendant",()->catalog.moveFolder(alice,parent.get("id").toString(),"moved/sub"),409);
 denied("cross-user-folder-remove",()->catalog.removeFolder(bob,parent.get("id").toString()),403);
 store.create("knowledge-document","doc1","alice","kb",Map.of("id","doc1","fileId","f1","sourceVersion",1));
 var removed=catalog.remove(alice,"f1");verify("knowledge-source-retained-hidden",removed.get("retainedForReferences").equals(true)&&store.find("file","f1").isPresent()&&reads.list(alice).isEmpty());
 try(var handle=reads.openReadable(alice,"f1")){verify("referenced-owner-download-retained",handle.path()!=null);}
 denied("retained-source-without-view-denied",()->reads.openReadable(bob,"f1"),403);access.grants.add("bob:kb:VIEW");
 try(var handle=reads.openReadable(bob,"f1")){verify("retained-source-existing-view-download",handle.path()!=null);}
 var second=new KnowledgeTypes.FileEntry("f2","b.txt",3,"text/plain","synthetic","alice","","UPLOAD","now",StorageReference.local("f2"));store.create("file","f2","alice","",store.map(second));catalog.uploaded(alice,"f2","b.txt","moved/nested/b.txt");catalog.remove(alice,"f2");
 denied("unreferenced-original-tombstone",()->reads.entry("f2"),404);denied("deleted-preview-download-denied",()->reads.openReadable(alice,"f2"),404);denied("deleted-background-source-denied",()->reads.openSource("f2"),404);
 var third=new KnowledgeTypes.FileEntry("f3","c.txt",3,"text/plain","synthetic","alice","","UPLOAD","now",StorageReference.local("f3"));store.create("file","f3","alice","",store.map(third));catalog.uploaded(alice,"f3","c.txt","moved/nested/c.txt");store.create("runtime-run","run1","alice","agent",Map.of("attachmentIds",List.of("f3")));
 verify("run-attachment-reference-retained",catalog.remove(alice,"f3").get("retainedForReferences").equals(true));
 var artifact=new KnowledgeTypes.FileEntry("f4","d.txt",3,"text/plain","synthetic","alice","run1","ARTIFACT","now",StorageReference.local("f4"));store.create("file","f4","alice","",store.map(artifact));catalog.uploaded(alice,"f4","d.txt","moved/d.txt");
 catalog.removeFolder(alice,parent.get("id").toString());verify("folder-remove-preserves-artifact-and-audit",store.find("file","f4").isPresent()&&store.find("runtime-run","run1").isPresent()&&reads.list(alice).isEmpty());
 var settings=Map.<String,Object>of("chunkSize",256,"chunkOverlap",40,"ocrModelId","");var config=Map.<String,Object>of("embeddingModelId","model","qdrantUrl","local","chunkSize",256,"chunkOverlap",40);
 var indexed=new LinkedHashMap<String,Object>(Map.of("id","doc","activeGeneration","generation","collection","collection","chunkCount",2,"embeddingModelId","model","embeddingModelVersion",1,"sourceVersion",1,"indexConfig",Map.of("qdrantUrl","local"),"indexSettings",settings));
 var chunks=List.of(new KnowledgeStatistics.ChunkCounts("doc","generation",2,2),new KnowledgeStatistics.ChunkCounts("failed","pending",1,1));
 var stats=KnowledgeStatistics.summarize(List.of(indexed,Map.of("id","failed","jobId","pending","status","FAILED")),chunks,config,1);
 verify("stats-real-chunks-and-vector-coverage",stats.get("chunkCount").equals(3L)&&stats.get("vectorCount").equals(2L)&&Math.abs(((Number)stats.get("vectorCoverage")).doubleValue()-66.6666667)<0.001&&stats.get("failedDocumentCount").equals(1L));
 verify("matching-index-config",stats.get("indexMismatchCount").equals(0L));verify("model-version-drift-detected",KnowledgeStatistics.summarize(List.of(indexed),chunks,config,2).get("rebuildRequired").equals(true));
 var changed=new LinkedHashMap<>(config);changed.put("chunkSize",512);verify("chunk-policy-drift-detected",KnowledgeStatistics.summarize(List.of(indexed),chunks,changed,1).get("rebuildRequired").equals(true));
 indexed.remove("indexSettings");verify("legacy-missing-snapshot-needs-rebuild",KnowledgeStatistics.summarize(List.of(indexed),chunks,config,1).get("rebuildRequired").equals(true));
 var entities=List.of(Map.<String,Object>of("id","e1","name","Alpha","type","Org"),Map.<String,Object>of("id","e2","name","Beta","type","Project"));
 var relations=List.of(Map.<String,Object>of("id","r1","name","owns","type","OWNER","fromId","e1","toId","e2"));var data=Map.<String,Object>of("entities",entities,"relations",relations);
 verify("relation-name-type-filter",((List<?>)GraphFilters.apply(data,Map.of("relationName","OWN","relationType","OWNER")).get("relations")).size()==1);verify("filtered-entity-no-dangling-relations",((List<?>)GraphFilters.apply(data,Map.of("entityType","Org")).get("relations")).isEmpty());
 store.create("resource","graph","alice","",Map.of("type","GRAPH","bindings",List.of("kb")));store.create("graph-entity","e1","alice","graph",entities.get(0));store.create("graph-entity","e2","alice","graph",entities.get(1));
 var old=new LinkedHashMap<String,Object>(relations.get(0));old.put("sourceIds",List.of("doc1"));old.put("sourceVersions",Map.of("doc1",Map.of("version",1,"fileId","f1")));old.put("extractionId","extract");old.put("version",1);store.create("graph-relation","r1","alice","graph",old);
 var graph=new GraphProbe(store,access);var input=new LinkedHashMap<String,Object>(old);input.put("name","maintained");input.put("type","OPERATES");var edited=graph.updateRelation(alice,"graph","r1",input);
 verify("relation-edit-version-history-source-preserved",edited.get("name").equals("maintained")&&edited.get("extractionId").equals("extract")&&((Number)edited.get("version")).longValue()==2&&store.find("graph-version","r1:1").isPresent()&&edited.get("sourceVersions").equals(old.get("sourceVersions")));
 denied("cross-user-relation-edit",()->graph.updateRelation(bob,"graph","r1",input),403);
 store.create("knowledge-document","doc2","alice","kb",Map.of("id","doc2","fileId","f1","sourceVersion",1));store.create("graph-extraction","extract","alice","graph",Map.of("status","SUCCEEDED","sourceIds",List.of("doc1"),"sourceVersions",Map.of("doc1",Map.of("version",1,"fileId","f1"))));store.create("graph-extraction","fail","alice","graph",Map.of("status","FAILED","sourceIds",List.of("doc1")));
 var graphStats=graph.statistics(alice,"graph");verify("graph-real-source-coverage-failure-count",graphStats.get("sourceCount").equals(2)&&graphStats.get("extractedSourceCount").equals(1)&&graphStats.get("extractionCoverage").equals(50.0)&&graphStats.get("failedExtractionCount").equals(1L));
 store.save("knowledge-document","doc1","alice","kb",Map.of("id","doc1","fileId","f1","sourceVersion",2));verify("updated-source-no-false-extraction-coverage",graph.statistics(alice,"graph").get("extractedSourceCount").equals(0));
 var omitted=Map.<String,Object>of("fromId","e1","toId","e2","type","MAINTAINED","name","renamed");var retained=graph.updateRelation(alice,"graph","r1",omitted);
 verify("relation-omitted-sources-retain-old-snapshot",retained.get("sourceIds").equals(List.of("doc1"))&&retained.get("sourceVersions").equals(old.get("sourceVersions"))&&store.find("graph-version","r1:2").isPresent());
 var explicit=new LinkedHashMap<String,Object>(omitted);explicit.put("sourceIds",List.of("doc2"));var replaced=graph.updateRelation(alice,"graph","r1",explicit);
 verify("relation-explicit-new-source-current-snapshot",replaced.get("sourceIds").equals(List.of("doc2"))&&Values.object(replaced,"sourceVersions").keySet().equals(Set.of("doc2"))&&Values.number(Values.object(Values.object(replaced,"sourceVersions"),"doc2"),"version",0)==1);
 explicit.put("sourceIds",List.of());var cleared=graph.updateRelation(alice,"graph","r1",explicit);verify("relation-explicit-empty-clears-sources",Values.strings(cleared,"sourceIds").isEmpty()&&Values.object(cleared,"sourceVersions").isEmpty());
 explicit.put("sourceIds",List.of("unknown-source"));denied("relation-explicit-missing-source-denied",()->graph.updateRelation(alice,"graph","r1",explicit),403);
 var legacy=new LinkedHashMap<String,Object>(old);legacy.put("id","r-legacy");legacy.put("sourceIds",List.of("doc1","doc2"));store.create("graph-relation","r-legacy","alice","graph",legacy);var legacyEdited=graph.updateRelation(alice,"graph","r-legacy",omitted);
 verify("relation-omitted-preserves-partial-legacy-snapshot",legacyEdited.get("sourceIds").equals(List.of("doc1","doc2"))&&legacyEdited.get("sourceVersions").equals(old.get("sourceVersions")));

 indexed.put("indexSettings",settings);store.create("resource","kb-stat","alice","",Map.of("type","KNOWLEDGE","config",config,"bindingVersions",Map.of("model",1)));store.create("resource","model","alice","",Map.of("publishedVersion",2));store.create("knowledge-document","stats-doc","alice","kb-stat",indexed);store.create("knowledge-chunk","stats-chunk1","alice","kb-stat",chunks.get(0));store.create("knowledge-chunk","stats-chunk2","alice","kb-stat",chunks.get(1));var knowledge=new KnowledgeProbe(store,access);
 verify("statistics-respects-pinned-model-version",knowledge.statistics(alice,"kb-stat").get("indexMismatchCount").equals(0L));denied("statistics-unauthorized-denied",()->knowledge.statistics(bob,"kb-stat"),403);access.grants.add("bob:kb-stat:USE");verify("statistics-use-only-summary",knowledge.statistics(bob,"kb-stat").get("documentCount").equals(1));

 store.create("file-write-job","f1","alice","",Map.of("id","f1","status","FAILED","file",store.map(file),"relativePath","资料/二级/a.txt"));reads.recoverWrites();verify("recovery-does-not-reactivate-hidden-entry",catalog.metadata(file).get("lifecycle").equals("DELETED"));
 var recovered=new KnowledgeTypes.FileEntry("f5","e.txt",3,"text/plain","synthetic","alice","","UPLOAD","now",StorageReference.local("f5"));store.create("file-write-job","f5","alice","",Map.of("id","f5","status","STAGED","file",store.map(recovered),"relativePath","恢复/目录/e.txt"));reads.recoverWrites();verify("recovery-restores-frozen-relative-directory",store.find("file","f5").isPresent()&&catalog.metadata(recovered).get("relativePath").equals("恢复/目录/e.txt")&&store.get("file-write-job","f5").data().get("status").equals("SUCCEEDED"));
}
{
 var store=new RecordStore();var access=new AccessService();var catalog=new PersonalFileCatalog(store,access);var reads=new FileReadProbe(store,access,catalog);var alice=new Actor("alice","Alice",List.of(),List.of());var bob=new Actor("bob","Bob",List.of(),List.of());
 for(String id:List.of("a","history","orphan-history","race","keep")){var file=new KnowledgeTypes.FileEntry(id,id+".txt",3,"text/plain","synthetic","alice","","UPLOAD","now",StorageReference.local(id));store.create("file",id,"alice","",store.map(file));}
 var other=new KnowledgeTypes.FileEntry("b","b.txt",3,"text/plain","synthetic","bob","","UPLOAD","now",StorageReference.local("b"));store.create("file","b","bob","",store.map(other));
 verify("attachment-owner-lock-covers-db-callback",reads.withAttachmentReferences(alice,List.of("a"),()->store.activeLocks.equals(List.of("personal-files:alice"))));
 var callbacks=new int[]{0};denied("attachment-other-owner-no-reference-denied",()->reads.withAttachmentReferences(bob,List.of("a"),()->++callbacks[0]),403);verify("attachment-denied-callback-not-executed",callbacks[0]==0&&store.activeLocks.isEmpty());
 store.create("knowledge-document","shared-a","alice","kb",Map.of("id","shared-a","fileId","a"));store.create("knowledge-document","shared-b","bob","kb",Map.of("id","shared-b","fileId","b"));access.grants.add("bob:kb:USE");
 denied("attachment-use-without-original-view-denied",()->reads.withAttachmentReferences(bob,List.of("a"),()->++callbacks[0]),403);access.grants.add("bob:kb:VIEW");
 verify("attachment-existing-knowledge-view-allowed",reads.withAttachmentReferences(bob,List.of("a"),()->"accepted").equals("accepted"));
 store.lockEvents.clear();verify("attachment-multiple-owners-sorted-and-deduplicated",reads.withAttachmentReferences(alice,List.of("b","a","a"),()->store.activeLocks.equals(List.of("personal-files:alice","personal-files:bob")))&&store.lockEvents.equals(List.of("personal-files:alice","personal-files:bob")));
 store.lockEvents.clear();verify("attachment-empty-direct-callback",reads.withAttachmentReferences(alice,List.of(),()->store.activeLocks.isEmpty()&&store.lockEvents.isEmpty()));verify("attachment-null-direct-callback",reads.withAttachmentReferences(alice,null,()->store.activeLocks.isEmpty()&&store.lockEvents.isEmpty()));
 store.create("knowledge-document","history-current","alice","history-kb",Map.of("id","history-current","fileId","a"));store.create("knowledge-document-version","history-current:1","alice","history-kb",Map.of("id","history-current","fileId","history"));access.grants.add("bob:history-kb:VIEW");
 verify("attachment-existing-history-view-allowed",reads.withAttachmentReferences(bob,List.of("history"),()->true));
 store.create("knowledge-document-version","gone:1","alice","history-kb",Map.of("id","gone","fileId","orphan-history"));denied("attachment-orphan-history-denied",()->reads.withAttachmentReferences(bob,List.of("orphan-history"),()->++callbacks[0]),403);
 store.lockEvents.clear();store.beforeLock=()->store.delete("file","race");denied("attachment-delete-before-lock-recheck-blocks-write",()->reads.withAttachmentReferences(alice,List.of("race"),()->++callbacks[0]),404);
 verify("attachment-race-no-callback-and-lock-released",callbacks[0]==0&&store.activeLocks.isEmpty()&&store.lockEvents.equals(List.of("personal-files:alice")));denied("attachment-existing-tombstone-denied",()->reads.withAttachmentReferences(alice,List.of("race"),()->++callbacks[0]),404);
 reads.withAttachmentReferences(alice,List.of("keep"),()->store.create("runtime-run","kept-run","alice","agent",Map.of("attachmentIds",List.of("keep"))));verify("attachment-reference-written-before-personal-remove-retains-original",catalog.remove(alice,"keep").get("retainedForReferences").equals(true)&&store.find("file","keep").isPresent());
 verify("attachment-authorizes-from-metadata-without-storage-io",reads.storage.opens==0);
 try(var handle=reads.openReadable(bob,"history")){verify("attachment-and-download-share-history-authorization",handle.path()!=null&&reads.storage.opens==1);}
}
{
 var store=new RecordStore();var access=new AccessService();var alice=new Actor("alice","Alice",List.of(),List.of());var search=new SearchProbe(store,access);
 var config=Map.<String,Object>of("embeddingModelId","model","qdrantUrl","synthetic","keywordFallback",true);var scope=new ExecutionScope(alice,"run","kb",Map.of("kb",Map.of("type","KNOWLEDGE","config",config),"model",Map.of("publishedVersion",1)));
 store.create("knowledge-document","unindexed","alice","kb",Map.of("id","unindexed","activeGeneration","ug","status","PARSED"));store.create("knowledge-chunk","uc","alice","kb",Map.of("id","uc","documentId","unindexed","generation","ug","text","needle"));
 var keyword=search.search(scope,"kb","needle",10);verify("search-query-vector-without-collection-is-keyword",keyword.get("mode").equals("KEYWORD")&&search.models.embeds==1&&search.vectors.searches==0&&((List<?>)keyword.get("items")).size()==1&&((List<?>)keyword.get("warnings")).size()==1);
 store.create("knowledge-document","indexed","alice","kb",Map.of("id","indexed","activeGeneration","vg","collection","synthetic","embeddingModelId","model","embeddingModelVersion",1,"sourceVersion",1));store.create("knowledge-chunk","vc","alice","kb",Map.of("id","vc","documentId","indexed","generation","vg","text","needle"));search.vectors.hits=List.of(Map.of("id","vc","score",0.9));
 var mixed=search.search(scope,"kb","needle",10);verify("search-both-executed-branches-is-mixed",mixed.get("mode").equals("MIXED")&&search.vectors.searches==1&&((List<?>)mixed.get("items")).size()==2);
 store.delete("knowledge-document","unindexed");var vector=search.search(scope,"kb","needle",10);verify("search-vector-branch-only-is-vector",vector.get("mode").equals("VECTOR")&&search.vectors.searches==2&&((List<?>)vector.get("warnings")).isEmpty());
 search.vectors.hits=List.of();var empty=search.search(scope,"kb","needle",10);verify("search-zero-vector-hits-stays-vector",empty.get("mode").equals("VECTOR")&&search.vectors.searches==3&&((List<?>)empty.get("items")).isEmpty());
 var lexicalScope=new ExecutionScope(alice,"run","kb",Map.of("kb",Map.of("type","KNOWLEDGE","config",Map.of("keywordFallback",true))));var lexical=search.search(lexicalScope,"kb","needle",10);verify("search-no-vector-dependency-is-keyword",lexical.get("mode").equals("KEYWORD")&&search.vectors.searches==3&&((List<?>)lexical.get("items")).size()==1);
 store.delete("knowledge-document","indexed");verify("search-empty-space-keeps-compatible-keyword-mode",search.search(scope,"kb","needle",10).get("mode").equals("KEYWORD"));
}
{
 System.out.println("KNOWLEDGE_OFFLINE_PASSED");
}
/exit
'''
    # Python字符串中的反斜杠作为Java字符串的转义文本保留，控制字符由Java编译后产生。
    checks = checks.replace('"C:\\file"', '"C:\\\\file"').replace('"a\\u0001b"', '"a"+(char)1+"b"')
    snippet = 'import java.util.*;\nimport java.nio.file.*;\nimport java.time.*;\nimport java.io.*;\nimport com.fasterxml.jackson.databind.*;\nimport com.fasterxml.jackson.core.type.*;\n' + sources + '\n' + scaffolding + '\n' + catalog + '\n' + read_probe + '\n' + graph_probe + '\n' + knowledge_probe + '\n' + search_probe + '\n' + checks
    script = OUTPUT / 'current.jsh'; script.write_text(snippet)
    jars = [ROOT / '.cache/m2' / p for p in ('com/fasterxml/jackson/core/jackson-databind/2.21.1/jackson-databind-2.21.1.jar', 'com/fasterxml/jackson/core/jackson-core/2.21.1/jackson-core-2.21.1.jar', 'com/fasterxml/jackson/core/jackson-annotations/2.21/jackson-annotations-2.21.jar')]
    command = [str(JDK / 'bin/jshell'), '--feedback', 'concise', '--class-path', os.pathsep.join(map(str,jars)), '-J-Djava.util.prefs.userRoot=' + str(OUTPUT / 'preferences'), '-J-Djava.io.tmpdir=' + str(OUTPUT), str(script)]
    env = dict(os.environ); env['TMPDIR'] = str(OUTPUT)
    result = subprocess.run(command, cwd=ROOT, env=env, capture_output=True, text=True, timeout=60)
    output = result.stdout + result.stderr
    (OUTPUT / 'output.log').write_text(output)
    passed = [line for line in output.splitlines() if line.startswith('PASS ')]
    success = result.returncode == 0 and 'KNOWLEDGE_OFFLINE_PASSED' in output and len(passed) == 69 and not any(marker in output for marker in ('Error:', 'Exception', '错误:', 'AssertionError'))
    paths += [BASE / 'knowledge/FileService.java', BASE / 'knowledge/GraphService.java', BASE / 'knowledge/KnowledgeService.java', BASE / 'identity/AccessService.java']
    report = {'command': command, 'cwd': str(ROOT), 'exitCode': result.returncode, 'passed': len(passed), 'success': success, 'sourceSha256': {str(p.relative_to(ROOT)): hashlib.sha256(p.read_bytes()).hexdigest() for p in paths}, 'boundary': 'Current production methods with in-memory RecordStore and permission fixture. No live DB, HTTP, S3, Maven or full server compilation.'}
    (OUTPUT.parent / 'offline.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print(output)
    if not success: raise SystemExit(1)

if __name__ == '__main__': main()
