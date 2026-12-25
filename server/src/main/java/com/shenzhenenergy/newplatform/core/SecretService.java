package com.shenzhenenergy.newplatform.core;

import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;

/** 只接受数据库凭证引用，业务配置不携带密钥原文。 */
@Service
public class SecretService {
    private final ContentData data;
    private final CredentialCipher cipher;
    public SecretService(ContentData data,@Value("${platform.credentials.encryption-key:}") String key){this.data=data;this.cipher=new CredentialCipher(key);}
    /** 解析引用；从不把凭证值写入日志、资源DTO或模型提示。 */
    public String resolve(String reference) {
        if(reference==null||reference.isBlank())return "";
        if(!reference.startsWith("DB:"))throw new ApiException(400,"INVALID_CREDENTIAL_REF","凭证引用必须使用DB:名称");
        String key=reference.substring(3);
        if(!key.matches("[A-Za-z0-9_.-]{1,120}"))throw new ApiException(400,"INVALID_CREDENTIAL_REF","凭证引用无效");
        String value=data.findCredential(key).orElseThrow(()->new ApiException(424,"DEPENDENCY_NOT_CONFIGURED","凭证引用未配置："+key));
        return cipher.decrypt(key,value);
    }
    /** 只列出凭证键，不回显值。 */
    public List<String> names(){return data.credentialNames();}
    /** 管理员保存独立密文，事务内轮换，不写入业务资源JSON。 */
    public void save(String key,String value){if(key==null||!key.matches("[A-Za-z0-9_.-]{1,120}")||value==null||value.isBlank())throw new ApiException(400,"VALIDATION_FAILED","凭证名称和值不能为空");data.saveCredential(key,cipher.encrypt(key,value));}
}
