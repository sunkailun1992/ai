package com.kellen.storageconfig;

import com.kellen.test.containers.SharedRustFs;
import com.kellen.test.containers.TestSecrets;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 存储控制台的 S3 兼容类型连真实的 RustFS（CI 上 Testcontainers 起的共用容器）：探针用到的五个动作各走一遍，区域照 NAS 上的配置留空。
 * 本机没有 Docker 时整类跳过，CI 的汇总检查不许跳过。
 */
@Testcontainers(disabledWithoutDocker = true)
class StorageS3CompatibleIT {

    @Test
    void probeRoundTripOnRustFs() throws Exception {
        var rustfs = SharedRustFs.shared();
        String bucket = TestSecrets.name("ai-storage-");
        try (S3Client admin = S3Client.builder()
                .endpointOverride(URI.create(rustfs.endpoint()))
                .region(Region.of(rustfs.region()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(rustfs.accessKey(), rustfs.secretKey())))
                .forcePathStyle(true)
                .httpClientBuilder(Apache5HttpClient.builder())
                .build()) {
            admin.createBucket(b -> b.bucket(bucket));
        }

        var row = new StorageConfigurationEntity();
        row.platform = "rustfs-it";
        row.provider = "S3_COMPATIBLE";
        row.endpoint = rustfs.endpoint();
        row.bucket = bucket;
        row.region = null;
        String key = "_fleet-storage-probe/rustfs-it/" + TestSecrets.name("request-") + ".bin";
        byte[] payload = ("synthetic-probe-" + TestSecrets.name("payload-")).getBytes(StandardCharsets.UTF_8);

        try (var handle = new StorageNativeFactory().open(row, new StorageCredentials(rustfs.accessKey(), rustfs.secretKey()))) {
            handle.write(key, payload);
            assertThat(handle.exists(key)).isTrue();
            assertThat(sha256(handle.read(key))).isEqualTo(sha256(payload));
            assertThat(handle.anonymousDenied(key)).isTrue();
            handle.delete(key);
            assertThat(handle.exists(key)).isFalse();
        }
    }

    private static byte[] sha256(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }
}
