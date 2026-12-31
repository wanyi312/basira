package com.basira.data.blob;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.OptionalLong;

/** 原始文件存储（MinIO）。对象路径以组织 ID 开头；前端和其他服务只通过预签名地址访问。 */
public interface BlobStore {

    /** 预签名地址给谁用：签名包含主机名，所以地址必须是使用方能访问到的那个。 */
    enum Audience {
        /** 浏览器（对外地址）。 */
        PUBLIC,
        /** 集群内的服务（内网地址；对外地址在集群内可能访问不到，证书也可能不受信任）。 */
        INTERNAL
    }

    URI presignPut(String key, Duration ttl, Audience audience);

    URI presignGet(String key, Duration ttl, Audience audience);

    /** 对象大小；不存在时为空。 */
    OptionalLong size(String key) throws IOException;

    InputStream open(String key) throws IOException;

    /** 删除对象；不存在时不报错。 */
    void delete(String key) throws IOException;
}
