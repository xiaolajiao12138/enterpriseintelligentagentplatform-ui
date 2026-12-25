package com.shenzhenenergy.newplatform.persistence.storage;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.stereotype.Component;

/** 数据库为正文唯一来源，不可变内容与可轮换凭证分别保存。 */
@Component
public final class ContentData {
    private static final Set<String> CATEGORIES=Set.of("file","skill","script","archive");
    private final ContentMapper mapper;
    private final PersistenceSupport support;
    public ContentData(ContentMapper mapper,PersistenceSupport support){this.mapper=mapper;this.support=support;}

    /** 相同字节重复写入幂等；固定版本不能被其他内容覆盖。 */
    public void create(String category,String key,byte[] content){
        validate(category,key);Objects.requireNonNull(content,"content");
        support.locked("binary-content:"+category+":"+key,()->{
            ContentRow old=mapper.findContent(category,key);
            if(old!=null){verify(old);if(!Arrays.equals(old.content,content))throw new ApiException(409,"CONTENT_CONFLICT","固定版本正文已存在且内容不同");return null;}
            ContentRow row=new ContentRow();row.category=category;row.contentKey=key;row.content=content;row.sizeBytes=content.length;row.sha256=hash(content);mapper.insertContent(row);return null;
        });
    }
    /** 每次读取均核对大小和摘要，不以本机缓存替代数据库。 */
    public Optional<byte[]> find(String category,String key){validate(category,key);ContentRow row=mapper.findContent(category,key);if(row==null)return Optional.empty();verify(row);return Optional.of(row.content);}
    public byte[] require(String category,String key){return find(category,key).orElseThrow(()->new ApiException(404,"CONTENT_NOT_FOUND","数据库正文不存在"));}
    public Optional<String> findCredential(String name){return Optional.ofNullable(mapper.findCredential(name));}
    public List<String> credentialNames(){return mapper.credentialNames();}
    /** 仅供SecretService写密文，锁内只执行数据库操作。 */
    public void saveCredential(String name,String encryptedValue){support.locked("credential:"+name,()->{if(mapper.findCredential(name)==null)mapper.insertCredential(name,encryptedValue);else support.changed(mapper.updateCredential(name,encryptedValue));return null;});}
    private static void validate(String category,String key){if(!CATEGORIES.contains(category)||key==null||key.isBlank()||key.indexOf('\0')>=0||key.getBytes(StandardCharsets.UTF_8).length>2048)throw new ApiException(400,"INVALID_CONTENT_KEY","正文分类或标识无效");}
    private static void verify(ContentRow row){if(row.content==null||row.content.length!=row.sizeBytes||!hash(row.content).equals(row.sha256))throw new ApiException(500,"CONTENT_INTEGRITY_FAILED","数据库正文大小或SHA-256校验失败");}
    private static String hash(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
}
