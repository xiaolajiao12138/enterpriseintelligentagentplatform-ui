package com.shenzhenenergy.newplatform.knowledge.storage;

/** 持久文件后端协议；所有路径读取必须通过有生命周期的句柄。 */
public interface FileStorage {
    /** 按服务端冻结的引用写入完整正文，失败必须抛出真实错误。 */
    void write(StorageReference reference, byte[] content, String mimeType, String sha256);

    /** 读取并核对真实字节大小及SHA256；返回的临时副本由调用方关闭。 */
    MaterializedFile open(StorageReference reference, long size, String sha256);
}
