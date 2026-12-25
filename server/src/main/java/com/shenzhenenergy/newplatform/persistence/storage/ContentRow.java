package com.shenzhenenergy.newplatform.persistence.storage;

/** 正文与其摘要；不作为资源或HTTP响应的DTO。 */
public final class ContentRow {
    public String category;
    public String contentKey;
    public byte[] content;
    public long sizeBytes;
    public String sha256;
}
