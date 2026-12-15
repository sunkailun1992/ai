package com.kellen.database;

import com.kellen.test.containers.PostgresqlSchemaFixture;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V9：NAS 上的 MinIO 服务端已换成 RustFS，库里剩下的 MinIO 配置按控制台删除的同样条件软删除；历史空平台映射指向它、
 * 又没有平台为空的文件时，映射改成当前默认平台。删不掉就报 {@code MINIO_CONFIG_REMAINS}，整个迁移回滚。
 */
@Testcontainers(disabledWithoutDocker = true)
class StorageMinioRetirementMigrationIT extends PostgresqlSchemaFixture {

    /** 让 MinIO 配置不能删的四种情形，各自只造一个原因。 */
    enum Blocker { REFERENCED_BY_FILE, DEFAULT_PLATFORM, LEGACY_WITH_NULL_PLATFORM_FILES, ACTIVE_PROBE }

    @Test
    void unreferencedMinioConfigIsRetiredAndLegacyMappingMovesToDefault() throws Exception {
        migrate("8");
        seedConfigurations();
        mapPlatforms("oss-main", "minio-private");
        long settingVersion = number("SELECT version FROM ai_storage_setting WHERE id = 'PLATFORM'");

        migrate(null);

        assertThat(strings("SELECT default_platform || '|' || legacy_null_platform FROM ai_storage_setting WHERE id = 'PLATFORM'"))
                .containsExactly("oss-main|oss-main");
        assertThat(number("SELECT version FROM ai_storage_setting WHERE id = 'PLATFORM'")).isEqualTo(settingVersion + 1);
        assertThat(configuration("cfg-minio")).isEqualTo("true|2");
        assertThat(number("SELECT count(*) FROM ai_storage_configuration WHERE provider = 'MINIO' AND NOT is_deleted")).isZero();
        assertThat(configuration("cfg-oss")).isEqualTo("false|1");
        assertThat(appliedVersions()).endsWith("8", "9");
    }

    @ParameterizedTest
    @EnumSource(Blocker.class)
    void minioConfigThatCannotBeRetiredStopsMigration(Blocker blocker) throws Exception {
        migrate("8");
        seedConfigurations();
        switch (blocker) {
            case REFERENCED_BY_FILE -> {
                mapPlatforms("oss-main", "oss-main");
                insertFile("'minio-private'");
            }
            case DEFAULT_PLATFORM -> mapPlatforms("minio-private", "oss-main");
            case LEGACY_WITH_NULL_PLATFORM_FILES -> {
                mapPlatforms("oss-main", "minio-private");
                insertFile("NULL");
            }
            case ACTIVE_PROBE -> {
                mapPlatforms("oss-main", "oss-main");
                execute("INSERT INTO ai_storage_operation(id, scope, actor_id, request_id, action, configuration_id, fingerprint,"
                        + " operation_json, status, started_at) VALUES ('op-probe', 'PLATFORM', 'fixture-actor', 'fixture-request',"
                        + " 'PROBE', 'cfg-minio', 'fixture-fingerprint', '{}', 'PENDING', CURRENT_TIMESTAMP)");
            }
        }
        String minioBefore = configuration("cfg-minio");
        String settingBefore = setting();

        assertThatThrownBy(() -> migrate(null)).isInstanceOf(FlywayException.class).hasMessageContaining("MINIO_CONFIG_REMAINS");

        assertThat(appliedVersions()).endsWith("8").doesNotContain("9");
        assertThat(configuration("cfg-minio")).isEqualTo(minioBefore).isEqualTo("false|1");
        assertThat(setting()).isEqualTo(settingBefore);
    }

    /** 一条阿里云 OSS 配置与一条 MinIO 配置；非空列填占位值，凭据密文是假的。 */
    private void seedConfigurations() throws Exception {
        for (String[] row : new String[][]{
                {"cfg-oss", "oss-main", "ALIYUN_OSS", "https://oss.invalid"},
                {"cfg-minio", "minio-private", "MINIO", "http://minio.invalid:9000"}}) {
            execute("INSERT INTO ai_storage_configuration(id, scope, platform, name, provider, endpoint, bucket, upload_enabled,"
                    + " key_id, nonce, ciphertext, credential_revision, config_revision, credential_updated_at) VALUES ('"
                    + row[0] + "', 'PLATFORM', '" + row[1] + "', 'fixture', '" + row[2] + "', '" + row[3]
                    + "', 'fixture-bucket', true, 'fixture-key', 'fixture-nonce', 'fixture-ciphertext', 1, 1, CURRENT_TIMESTAMP)");
        }
    }

    /** V1 已建好设置行，这里只改两个平台字段。 */
    private void mapPlatforms(String defaultPlatform, String legacyNullPlatform) throws Exception {
        execute("UPDATE ai_storage_setting SET default_platform = '" + defaultPlatform + "', legacy_null_platform = '"
                + legacyNullPlatform + "' WHERE id = 'PLATFORM'");
    }

    private void insertFile(String storagePlatformSql) throws Exception {
        execute("INSERT INTO ai_file_object(owner_user_id, object_key, storage_platform, original_name, mime_type, file_type,"
                + " file_size_bytes, display_token_hash) VALUES (1, 'fixture/object.bin', " + storagePlatformSql
                + ", 'fixture.bin', 'application/octet-stream', 'FILE', 1, 'fixture-display-token-hash')");
    }

    private String configuration(String id) throws Exception {
        return strings("SELECT is_deleted::text || '|' || version FROM ai_storage_configuration WHERE id = '" + id + "'").get(0);
    }

    private String setting() throws Exception {
        return strings("SELECT version || '|' || coalesce(default_platform, '') || '|' || coalesce(legacy_null_platform, '')"
                + " FROM ai_storage_setting WHERE id = 'PLATFORM'").get(0);
    }
}
