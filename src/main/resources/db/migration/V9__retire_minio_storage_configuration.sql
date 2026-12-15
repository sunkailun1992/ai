-- MinIO 退役（2.1.5）：NAS 上的 MinIO 服务端已换成 RustFS，控制台也删了 MinIO 类型；这里把库里剩下的 MinIO 配置软删除。
-- 一次性例外：AGENTS.md 要求历史空平台映射稳定、被映射的配置不许删。这里只在映射指向的 MinIO 服务端已不存在、
-- 且没有任何平台为空的文件时，把映射改成当前默认平台；规则本身不变。只改数据，不改表结构；失败整体回滚。
DO $$
DECLARE
    s ai_storage_setting%ROWTYPE;
BEGIN
    SELECT * INTO s FROM ai_storage_setting WHERE id = 'PLATFORM';
    IF FOUND AND s.default_platform IS NOT NULL
       AND EXISTS (SELECT 1 FROM ai_storage_configuration
                   WHERE platform = s.legacy_null_platform AND provider = 'MINIO' AND NOT is_deleted)
       AND NOT EXISTS (SELECT 1 FROM ai_file_object WHERE storage_platform IS NULL) THEN
        UPDATE ai_storage_setting
           SET legacy_null_platform = s.default_platform, version = version + 1, update_time = CURRENT_TIMESTAMP
         WHERE id = 'PLATFORM';
        SELECT * INTO s FROM ai_storage_setting WHERE id = 'PLATFORM';
    END IF;

    -- 条件照 StorageConfigurationService.delete()：不是默认平台或历史映射、没有文件引用、没有进行中的探针。
    UPDATE ai_storage_configuration c
       SET is_deleted = true, version = version + 1, update_time = CURRENT_TIMESTAMP
     WHERE c.scope = 'PLATFORM' AND NOT c.is_deleted AND c.provider = 'MINIO'
       AND c.platform IS DISTINCT FROM s.default_platform
       AND c.platform IS DISTINCT FROM s.legacy_null_platform
       AND NOT EXISTS (SELECT 1 FROM ai_file_object f
                       WHERE f.storage_platform = c.platform
                          OR (f.storage_platform IS NULL AND c.platform = s.legacy_null_platform))
       AND NOT EXISTS (SELECT 1 FROM ai_storage_operation o
                       WHERE o.scope = 'PLATFORM' AND o.configuration_id = c.id AND o.action = 'PROBE'
                         AND (o.status IN ('PENDING', 'RUNNING') OR o.cleanup_status IN ('PENDING', 'FAILED', 'UNKNOWN')));

    IF EXISTS (SELECT 1 FROM ai_storage_configuration WHERE provider = 'MINIO' AND NOT is_deleted) THEN
        RAISE EXCEPTION 'MINIO_CONFIG_REMAINS';
    END IF;
END $$;
