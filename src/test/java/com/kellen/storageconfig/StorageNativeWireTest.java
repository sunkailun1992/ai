package com.kellen.storageconfig;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.assertj.core.api.Assertions.*;

/** 三种官方 SDK/XFS 句柄仅连接自己的回环 HTTP，实际验证读写、匿名拒绝与删除。 */
class StorageNativeWireTest {
    private static final String KEY="_fleet-storage-probe/fixture-config/fixture-request.bin";
    private static final byte[] PAYLOAD="synthetic-probe".getBytes(StandardCharsets.UTF_8);

    @ParameterizedTest @ValueSource(strings={"S3_COMPATIBLE","ALIYUN_OSS","TENCENT_COS"})
    void sdkProbeExecutesOneWriteAndPreciseCleanup(String provider) throws Exception {
        try(var stub=new Stub();var handle=stub.open(provider,"us-east-1")){
            // 任何 SDK 地址失配必须在首次网络 I/O 前失败，不能意外访问真实云。
            var signed=handle.adapter().signedViewUri(KEY,60);
            assertThat(signed.getHost()).isEqualTo("127.0.0.1");assertThat(signed.getPort()).isEqualTo(stub.port());
            var last=probe(handle);
            assertThat(last.status()).as(provider+" probe "+last.steps()).isEqualTo("SUCCEEDED");
            assertThat(last.cleanupStatus()).isEqualTo("SUCCEEDED");
            assertThat(stub.count("PUT")).isEqualTo(1);
            assertThat(stub.count("DELETE")).isEqualTo(1);
            assertThat(stub.objects).isEmpty();
        }
    }

    /** RustFS 这类自建服务按路径式访问；区域留空时按 us-east-1 签名，不先去问桶在哪个区域。 */
    @Test void s3CompatibleUsesPathStyleAndSignsWithUsEast1WhenRegionIsEmpty() throws Exception {
        try(var stub=new Stub();var handle=stub.open("S3_COMPATIBLE",null)){
            var signed=handle.adapter().signedViewUri(KEY,60);
            assertThat(signed.getRawPath()).isEqualTo("/fixture-bucket/"+KEY);
            assertThat(signed.getRawQuery()).contains("X-Amz-Algorithm=AWS4-HMAC-SHA256").contains("%2Fus-east-1%2Fs3%2Faws4_request");
            var last=probe(handle);
            assertThat(last.status()).as("probe "+last.steps()).isEqualTo("SUCCEEDED");
            assertThat(stub.requests).isNotEmpty().allSatisfy(r->assertThat(r.path()).startsWith("/fixture-bucket/"));
            var bySdk=stub.requests.stream().filter(r->r.authorization()!=null).toList();
            assertThat(bySdk).extracting(Stub.Request::method).contains("PUT","HEAD","DELETE");
            assertThat(bySdk).allSatisfy(r->assertThat(r.authorization())
                    .startsWith("AWS4-HMAC-SHA256 Credential=synthetic-access/").contains("/us-east-1/s3/aws4_request"));
        }
    }

    /** 不重试：结果不明交给探针状态机（STORAGE_OUTCOME_UNKNOWN），不能让 SDK 在后面悄悄再发。 */
    @Test void s3CompatibleSendsEachRequestOnceWhenTheServerFails() throws Exception {
        try(var stub=new Stub();var handle=stub.open("S3_COMPATIBLE",null)){
            stub.respondWith=500;
            assertThatThrownBy(()->handle.write(KEY,PAYLOAD)).isInstanceOf(StorageFailure.class)
                    .extracting(e->((StorageFailure)e).code()).isEqualTo("STORAGE_OUTCOME_UNKNOWN");
            assertThatThrownBy(()->handle.exists(KEY)).isInstanceOf(StorageFailure.class)
                    .extracting(e->((StorageFailure)e).code()).isEqualTo("STORAGE_OUTCOME_UNKNOWN");
            // 上传失败后 X File Storage 会顺手删一次半截对象；这一次也只发一遍。
            assertThat(stub.count("PUT")).isEqualTo(1);
            assertThat(stub.count("DELETE")).isEqualTo(1);
            assertThat(stub.count("HEAD")).isEqualTo(1);
            assertThat(stub.requests).hasSize(3);
        }
    }

    /** 不跟随重定向：配置的地址就是唯一允许访问的地址。 */
    @Test void s3CompatibleDoesNotFollowRedirects() throws Exception {
        try(var stub=new Stub();var handle=stub.open("S3_COMPATIBLE",null)){
            stub.respondWith=301;
            assertThatThrownBy(()->handle.write(KEY,PAYLOAD)).isInstanceOf(StorageFailure.class);
            assertThatThrownBy(()->handle.exists(KEY)).isInstanceOf(StorageFailure.class);
            assertThat(stub.requests).hasSize(3).extracting(Stub.Request::path).noneMatch(p->p.startsWith("/moved/"));
        }
    }

    private static StorageContracts.Operation probe(StorageRuntimeRegistry.Handle handle){
        List<StorageContracts.Operation> events=new ArrayList<>();
        new StorageProbeRunner().run(handle,KEY,"fixture-request",1,Instant.now(),events::add);
        return events.get(events.size()-1);
    }

    /**
     * 回环上的合成对象存储：按路径存对象（aws-chunked 上传先解码），带签名才给读，记下每个请求。
     * {@code respondWith} 不为 0 时，除 {@code /moved/} 下的路径外一律回这个状态码；301 的 Location 指向 {@code /moved/}。
     */
    private static final class Stub implements AutoCloseable {
        record Request(String method,String path,String authorization){}
        final Map<String,byte[]> objects=new ConcurrentHashMap<>();
        final List<Request> requests=new CopyOnWriteArrayList<>();
        volatile int respondWith;
        private final HttpServer server;
        Stub() throws IOException {
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",this::serve);server.start();
        }
        int port(){return server.getAddress().getPort();}
        long count(String method){return requests.stream().filter(r->r.method().equals(method)).count();}
        StorageRuntimeRegistry.Handle open(String provider,String region){
            var row=new StorageConfigurationEntity();row.platform="wire-fixture";row.provider=provider;row.endpoint="http://127.0.0.1:"+port();
            row.bucket=provider.equals("TENCENT_COS")?"fixture-1250000000":"fixture-bucket";row.region=region;
            return new StorageNativeFactory().open(row,new StorageCredentials("synthetic-access","synthetic-secret"));
        }
        private void serve(HttpExchange e) throws IOException {
            String method=e.getRequestMethod(),path=e.getRequestURI().getPath(),authorization=e.getRequestHeaders().getFirst("Authorization");
            requests.add(new Request(method,path,authorization));
            boolean signed=authorization!=null || e.getRequestURI().getRawQuery()!=null;
            byte[] received=e.getRequestBody().readAllBytes(),body=new byte[0];int status=200;
            if(respondWith!=0 && !path.startsWith("/moved/")){
                status=respondWith;
                if(status==301)e.getResponseHeaders().set("Location","http://127.0.0.1:"+port()+"/moved"+path);
            }
            else if(method.equals("PUT")){objects.put(path,awsChunked(e)?decodeAwsChunked(received):received);}
            else if(method.equals("DELETE")){objects.remove(path);status=204;}
            else if(!signed && method.equals("GET")){status=403;}
            else if(!objects.containsKey(path)){status=404;}
            else {body=objects.get(path);}
            try {e.getResponseHeaders().set("ETag","\""+java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5").digest(objects.getOrDefault(path,new byte[0])))+"\"");}
            catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
            e.getResponseHeaders().set("Last-Modified","Tue, 10 Nov 2026 00:00:00 GMT");
            e.getResponseHeaders().set("Content-Type","application/octet-stream");
            if(method.equals("HEAD")){e.getResponseHeaders().set("Content-Length",Integer.toString(body.length));e.sendResponseHeaders(status,-1);}
            else if(status>=300){byte[] error=("<Error><Code>"+errorCode(status)+"</Code><Message>Synthetic</Message><RequestId>fixture</RequestId><HostId>fixture</HostId></Error>").getBytes(StandardCharsets.UTF_8);e.getResponseHeaders().set("Content-Type","application/xml");e.sendResponseHeaders(status,error.length);e.getResponseBody().write(error);}
            else if(body.length==0){e.sendResponseHeaders(status,-1);}
            else {e.sendResponseHeaders(status,body.length);e.getResponseBody().write(body);}
            e.close();
        }
        private static String errorCode(int status){
            return switch(status){case 301->"PermanentRedirect";case 403->"AccessDenied";case 404->"NoSuchKey";default->"InternalError";};
        }
        /** AWS SDK 在明文 HTTP 上逐块签名上传：x-amz-content-sha256 以 STREAMING- 开头，正文是 aws-chunked。 */
        private static boolean awsChunked(HttpExchange e){
            String content=e.getRequestHeaders().getFirst("x-amz-content-sha256");
            return content!=null && content.startsWith("STREAMING-");
        }
        /** 每块是“十六进制长度[;chunk-signature=…]\r\n数据\r\n”；长度为 0 的块之后是尾部校验头，不要。 */
        private static byte[] decodeAwsChunked(byte[] encoded){
            var out=new ByteArrayOutputStream();int at=0;
            while(true){
                int eol=at;while(encoded[eol]!='\r' || encoded[eol+1]!='\n')eol++;
                int size=Integer.parseInt(new String(encoded,at,eol-at,StandardCharsets.US_ASCII).split(";",2)[0].trim(),16);
                if(size==0)return out.toByteArray();
                out.write(encoded,eol+2,size);at=eol+2+size+2;
            }
        }
        @Override public void close(){server.stop(0);}
    }
}
