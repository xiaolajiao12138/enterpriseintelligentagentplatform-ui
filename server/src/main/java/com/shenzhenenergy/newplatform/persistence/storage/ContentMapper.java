package com.shenzhenenergy.newplatform.persistence.storage;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 正文和凭证均使用参数绑定，不把凭证写入业务投影。 */
@Mapper
public interface ContentMapper {
    ContentRow findContent(@Param("category") String category,@Param("key") String key);
    int insertContent(@Param("row") ContentRow row);
    String findCredential(@Param("name") String name);
    List<String> credentialNames();
    int insertCredential(@Param("name") String name,@Param("value") String value);
    int updateCredential(@Param("name") String name,@Param("value") String value);
}
