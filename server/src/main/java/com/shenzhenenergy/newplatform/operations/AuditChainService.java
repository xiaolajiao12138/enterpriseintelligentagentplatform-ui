package com.shenzhenenergy.newplatform.operations;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** 对新增审计建立内部摘要链；只证明当前记录与链头一致，不提供外部不可篡改认证。 */
@Service
public final class AuditChainService {
    /** 审计正文、受保护链头与初始摘要标识均为服务端固定命名空间。 */
    private static final String HEAD_ID="global", GENESIS="GENESIS";
    private final OperationsData records;
    private final PersistenceSupport support;
    private final TransactionTemplate isolated;

    /** 复用PG9.2事务级键锁，链号及链头不接受任何用户输入。 */
    public AuditChainService(OperationsData records,PersistenceSupport support,PlatformTransactionManager manager){this.records=records;this.support=support;this.isolated=new TransactionTemplate(manager);this.isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);}

    /**
     * 在独立短事务内保存旁路诊断和已经结束的管理操作。
     */
    public void append(String id,String owner,String resource,Map<String,Object> body) {
        isolated.executeWithoutResult(status -> appendLocked(List.of(new Entry(id, owner, resource, body))));
    }

    void appendInTransaction(List<Entry> entries) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("成功操作审计需要业务事务");
        appendLocked(entries);
    }

    private void appendLocked(List<Entry> entries) {
        support.locked("operations:audit-chain", () -> {
            Map<String, Object> head = records.findAuditHead(HEAD_ID).map(RecordDocument::data).orElse(Map.of());
            if (head.isEmpty() && records.hasChainedAudits()) throw new IllegalStateException("审计链头缺失");
            long sequence = Values.number(head, "sequence", 0);
            String previous = Values.text(head, "hash", GENESIS);
            for (Entry event : entries) {
                Map<String, Object> data = new LinkedHashMap<>(event.body());
                data.remove("chain");
                data.put("id", event.id());
                data.put("userId", event.owner());
                data.put("resourceId", event.resource());
                String hash = digest(++sequence, previous, data);
                data.put("chain", Map.of("sequence", sequence, "previousHash", previous, "hash", hash));
                records.createAudit(event.id(), event.owner(), event.resource(), data);
                previous = hash;
            }
            records.saveAuditHead(HEAD_ID, null, null,
                    Map.of("sequence", sequence, "hash", previous, "recordId", entries.getLast().id()));
            return null;
        });
    }

    record Entry(String id, String owner, String resource, Map<String, Object> body) {
    }

    /** 管理员读取完整内部一致性结果；历史未纳链数量单独列出，不冒充已验证。 */
    public Map<String,Object> verify(Actor actor){
        if(!actor.admin())throw new ApiException(403,"PERMISSION_DENIED","仅管理员可校验审计链");
        return support.locked("operations:audit-chain",()->{
            List<RecordDocument> rows=new ArrayList<>();String after="";
            while(true){List<RecordDocument> page=records.scanAudits(after,200);if(page.isEmpty())break;rows.addAll(page);after=page.get(page.size()-1).id();}
            Map<String,Object> result=verifySnapshot(rows.stream().map(RecordDocument::data).toList(),records.findAuditHead(HEAD_ID).map(RecordDocument::data).orElse(Map.of()));
            List<String> envelopeProblems=new ArrayList<>();
            for(var row:rows)if(row.data().containsKey("chain")&&(!row.id().equals(Values.text(row.data(),"id"))||!Objects.toString(row.ownerId(),"").equals(Values.text(row.data(),"userId"))||!Objects.toString(row.resourceId(),"").equals(Values.text(row.data(),"resourceId"))))envelopeProblems.add("STORAGE_ENVELOPE_MISMATCH:"+row.id());
            if(!envelopeProblems.isEmpty()){List<Object> problems=new ArrayList<>((List<?>)result.get("problems"));problems.addAll(envelopeProblems);result.put("problems",problems);result.put("status","INCONSISTENT");}return result;
        });
    }

    /** 纯函数验证快照中的摘要、连续序号、前链及链头，便于离线故障注入核验。 */
    public static Map<String,Object> verifySnapshot(List<Map<String,Object>> rows,Map<String,Object> head){
        List<String> problems=new ArrayList<>();List<Map<String,Object>> chain=new ArrayList<>();int legacy=0;
        for(var row:rows){if(row.containsKey("chain"))chain.add(row);else legacy++;}
        try{
            chain.sort(Comparator.comparingLong(row->Values.number(Values.object(row,"chain"),"sequence",-1)));
            long expected=1;String previous=GENESIS,lastId="";
            for(var row:chain){Map<String,Object> link=Values.object(row,"chain");long number=Values.number(link,"sequence",-1);String id=Values.text(row,"id");
                if(number!=expected)problems.add("SEQUENCE_GAP_OR_DUPLICATE:"+expected);
                if(!previous.equals(Values.text(link,"previousHash")))problems.add("PREVIOUS_HASH_MISMATCH:"+id);
                if(!digest(number,Values.text(link,"previousHash"),row).equals(Values.text(link,"hash")))problems.add("RECORD_HASH_MISMATCH:"+id);
                previous=Values.text(link,"hash");lastId=id;expected++;
            }
            if(chain.isEmpty()){if(!head.isEmpty())problems.add("HEAD_WITHOUT_RECORDS");}
            else if(head.isEmpty())problems.add("HEAD_MISSING");
            else if(Values.number(head,"sequence",-1)!=chain.size()||!previous.equals(Values.text(head,"hash"))||!lastId.equals(Values.text(head,"recordId")))problems.add("HEAD_MISMATCH_OR_MISSING_RECORD");
        }catch(RuntimeException error){problems.add("MALFORMED_CHAIN_METADATA");}
        Map<String,Object> result=new LinkedHashMap<>();result.put("status",problems.isEmpty()?chain.isEmpty()?"NO_CHAINED_RECORDS":"CONSISTENT":"INCONSISTENT");
        result.put("chainedRecords",chain.size());result.put("legacyUnverifiedRecords",legacy);result.put("problems",problems);
        result.put("head",head);result.put("assurance","INTERNAL_CONSISTENCY_ONLY");return result;
    }

    /** 以固定字段和规范化数据计算SHA-256，JSON对象键序和数字反序列化不影响摘要。 */
    public static String digest(long sequence,String previous,Map<String,Object> row){
        Map<String,Object> body=new TreeMap<>(row);body.remove("chain");
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical(List.of(sequence,previous,body)).getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException error){throw new IllegalStateException(error);}
    }
    private static String canonical(Object value){
        if(value==null)return "null;";
        if(value instanceof Map<?,?> map){TreeMap<String,Object> sorted=new TreeMap<>();map.forEach((key,item)->sorted.put(String.valueOf(key),item));StringBuilder out=new StringBuilder("{");sorted.forEach((key,item)->out.append(canonical(key)).append(canonical(item)));return out.append('}').toString();}
        if(value instanceof Collection<?> list){StringBuilder out=new StringBuilder("[");list.forEach(item->out.append(canonical(item)));return out.append(']').toString();}
        if(value instanceof Number number)return "n"+new BigDecimal(number.toString()).stripTrailingZeros().toPlainString()+";";
        if(value instanceof Boolean flag)return flag?"true;":"false;";
        String text=String.valueOf(value);return "s"+text.length()+":"+text;
    }
}
