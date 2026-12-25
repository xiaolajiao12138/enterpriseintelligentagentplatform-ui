package com.shenzhenenergy.newplatform.core;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-256-GCM凭证加密，主密钥由私有配置文件提供，不与密文同库。 */
public final class CredentialCipher {
    private final String configuredKey;
    public CredentialCipher(String configuredKey){this.configuredKey=configuredKey;}
    public String encrypt(String name,String value){
        SecretKeySpec key=key();
        try{byte[] nonce=new byte[12];new SecureRandom().nextBytes(nonce);Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key,new GCMParameterSpec(128,nonce));cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));byte[] encrypted=cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)),result=new byte[nonce.length+encrypted.length];System.arraycopy(nonce,0,result,0,nonce.length);System.arraycopy(encrypted,0,result,nonce.length,encrypted.length);return "v1:"+Base64.getEncoder().encodeToString(result);}
        catch(Exception e){throw new ApiException(500,"SECRET_ENCRYPTION_FAILED","凭证加密失败");}
    }
    public String decrypt(String name,String value){
        SecretKeySpec key=key();
        try{if(value==null||!value.startsWith("v1:"))throw new IllegalArgumentException();byte[] payload=Base64.getDecoder().decode(value.substring(3));if(payload.length<28)throw new IllegalArgumentException();Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,payload,0,12));cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));return new String(cipher.doFinal(payload,12,payload.length-12),StandardCharsets.UTF_8);}
        catch(Exception e){throw new ApiException(500,"SECRET_DECRYPTION_FAILED","凭证解密失败，请核对配置文件中的主密钥");}
    }
    private SecretKeySpec key(){
        if(configuredKey==null||configuredKey.isBlank())throw new ApiException(503,"SECRET_ENCRYPTION_NOT_CONFIGURED","请在config/credentials.local.yml中配置platform.credentials.encryption-key（Base64编码的32字节主密钥）");
        try{byte[] bytes=Base64.getDecoder().decode(configuredKey);if(bytes.length!=32)throw new IllegalArgumentException();return new SecretKeySpec(bytes,"AES");}
        catch(IllegalArgumentException e){throw new ApiException(503,"SECRET_ENCRYPTION_NOT_CONFIGURED","凭证主密钥格式无效，须为Base64编码的32字节密钥");}
    }
}
