package com.shenzhenenergy.newplatform.persistence.shared;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** 领域持久化的事务和序列化公共操作；不提供任何按kind读写业务数据的方法。 */
@Component
public final class PersistenceSupport {
    private final ObjectMapper json;
    private final TransactionMapper mapper;
    private final TransactionTemplate transactions;
    /** 注入专用事务Mapper、JSON映射和短事务模板。 */
    public PersistenceSupport(ObjectMapper json,TransactionMapper mapper,TransactionTemplate transactions){this.json=json;this.mapper=mapper;this.transactions=transactions;}
    /** 在同业务键串行的短事务内执行数据库操作；调用者不得包含远端调用。 */
    public <T>T locked(String key,Supplier<T> work){return transactions.execute(status->{mapper.lock(lockKey(key));return work.get();});}
    /** 为显式类型对象生成接口投影。 */
    public Map<String,Object> map(Object value){return value==null?new LinkedHashMap<>():json.convertValue(value,new TypeReference<LinkedHashMap<String,Object>>(){});}
    /** 恢复明确的领域类型，不根据用户输入选择类。 */
    public <T>T convert(Object value,Class<T> type){return json.convertValue(value,type);}
    /** 序列化允许的Schema、内容或框架状态专用字段。 */
    public String json(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new ApiException(400,"SERIALIZATION_FAILED","领域字段无法序列化");}}
    /** 读取专用JSON对象列；空列映射为空对象。 */
    public Map<String,Object> object(String value){try{return value==null||value.isBlank()?new LinkedHashMap<>():json.readValue(value,new TypeReference<LinkedHashMap<String,Object>>(){});}catch(Exception e){throw new ApiException(500,"STORAGE_CORRUPTED","领域JSON对象字段损坏");}}
    /** 读取原生框架列表或明确定义的动态数据。 */
    public List<Object> list(String value){try{return value==null||value.isBlank()?new ArrayList<>():json.readValue(value,new TypeReference<ArrayList<Object>>(){});}catch(Exception e){throw new ApiException(500,"STORAGE_CORRUPTED","领域JSON列表字段损坏");}}
    /** 将动态输入或输出列恢复为其原JSON值。 */
    public Object value(String value){try{return value==null?null:json.readValue(value,Object.class);}catch(Exception e){throw new ApiException(500,"STORAGE_CORRUPTED","领域JSON值字段损坏");}}
    /** 创建新的领域行元数据，业务ID由所属领域决定。 */
    public void initialize(DomainRow row){Instant now=Instant.now();row.version=1;row.statusCd="VALID";row.createdAt=Timestamp.from(now);row.updatedAt=Timestamp.from(now);}
    /** 离线导入保持源行的墓碑、乐观锁版本和时间。 */
    public void initialize(DomainRow row,LegacyRecord source){row.id=source.id();row.version=source.version();row.statusCd=source.statusCd();row.createdAt=Timestamp.from(source.createdAt());row.updatedAt=Timestamp.from(source.updatedAt());}
    /** 修改领域记录保持创建时间并单调递增乐观锁版本。 */
    public void updated(DomainRow row,DomainRow old){row.version=old.version+1;row.statusCd=old.statusCd;row.createdAt=old.createdAt;row.updatedAt=Timestamp.from(Instant.now());}
    /** 从类型化列与关系装配现有服务投影，绝不把data整对象写入数据库。 */
    public RecordDocument document(String kind,DomainRow row,String ownerId,String resourceId,Map<String,Object> data){return new RecordDocument(kind,row.id,ownerId,resourceId,data,row.version,row.createdAt.toInstant().toString(),row.updatedAt.toInstant().toString());}
    /** 将外部ISO时间转换为数据库时间；缺省时间继续为空。 */
    public Timestamp timestamp(String value){return value==null||value.isBlank()?null:Timestamp.from(Instant.parse(value));}
    /** 将数据库时间恢复为接口ISO时间字符串。 */
    public String instant(Timestamp value){return value==null?"":value.toInstant().toString();}
    /** 核对CAS更新影响行数，禁止覆盖已变化的记录。 */
    public void changed(int rows){if(rows!=1)throw new ApiException(409,"VERSION_CONFLICT","记录已被其他操作更新");}
    /** 校验当前数据库模式。 */
    public String currentSchema(){return mapper.currentSchema();}
    private long lockKey(String key){try{return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8))).getLong();}catch(Exception e){throw new IllegalStateException("无法生成事务锁",e);}}
}
