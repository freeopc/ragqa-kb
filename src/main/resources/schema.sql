-- 上传文件元信息表：记录文件名、大小、类型、来源 IP、上传用户与时间等
CREATE TABLE IF NOT EXISTS rag_upload_file (
    id           BIGSERIAL PRIMARY KEY,
    file_name    VARCHAR(512)  NOT NULL,
    file_size    BIGINT        NOT NULL DEFAULT 0,
    content_type VARCHAR(255),
    storage_ref  VARCHAR(255),
    upload_ip    VARCHAR(64),
    username     VARCHAR(100),
    file_hash    VARCHAR(64),
    kb_id        BIGINT,
    created_at   TIMESTAMP     NOT NULL DEFAULT now()
);

-- 兼容已存在的旧表：补齐 file_hash / kb_id 列
ALTER TABLE rag_upload_file ADD COLUMN IF NOT EXISTS file_hash VARCHAR(64);
ALTER TABLE rag_upload_file ADD COLUMN IF NOT EXISTS kb_id BIGINT;

-- 多知识库：同一文件可分别导入不同知识库，查重范围由「全局」改为「按知识库」
DROP INDEX IF EXISTS uk_rag_upload_file_hash;
CREATE UNIQUE INDEX IF NOT EXISTS uk_rag_upload_file_hash_kb ON rag_upload_file (file_hash, kb_id);
CREATE INDEX IF NOT EXISTS idx_rag_upload_file_kb ON rag_upload_file (kb_id);

-- 知识库表：多知识库的元信息（存量数据在应用启动时自动归入「默认知识库」）
CREATE TABLE IF NOT EXISTS knowledge_base (
    id          BIGSERIAL PRIMARY KEY,
    name        VARCHAR(128) NOT NULL,
    description VARCHAR(512),
    created_at  TIMESTAMP    NOT NULL DEFAULT now(),
    updated_at  TIMESTAMP    NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_knowledge_base_name ON knowledge_base (name);

-- 管理用户表：保护日志诊断建库、诊断知识条目修改、知识库管理等管理功能。
-- 密码以「随机盐:SHA-256」散列存储，不落明文；启动时无任何账号则自动创建默认管理员（rag.admin.*）。
CREATE TABLE IF NOT EXISTS admin_user (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL,
    password_hash VARCHAR(128) NOT NULL,
    display_name  VARCHAR(64),
    created_at    TIMESTAMP    NOT NULL DEFAULT now(),
    updated_at    TIMESTAMP    NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_admin_user_username ON admin_user (username);

-- 用户问答记录表：记录问题、回答、来源 IP、用户与时间
CREATE TABLE IF NOT EXISTS question_record (
    id          BIGSERIAL PRIMARY KEY,
    question    VARCHAR(8000) NOT NULL,
    answer      VARCHAR(8000),
    ip          VARCHAR(64),
    username    VARCHAR(100),
    created_at  TIMESTAMP     NOT NULL DEFAULT now()
);

-- 兼容已存在的旧表：补齐会话关联列与入库标记列（SQLite 模式由 JPA ddl-auto 建表，不走这里）
ALTER TABLE question_record ADD COLUMN IF NOT EXISTS conversation_id VARCHAR(64);
ALTER TABLE question_record ADD COLUMN IF NOT EXISTS knowledge_added BOOLEAN;
CREATE INDEX IF NOT EXISTS idx_question_record_conversation ON question_record (conversation_id);

-- 会话表：左侧「最近对话列表」的持久化数据
CREATE TABLE IF NOT EXISTS conversation (
    id            BIGSERIAL PRIMARY KEY,
    conversation_id VARCHAR(64) NOT NULL,
    title         VARCHAR(255),
    username      VARCHAR(128),
    ip            VARCHAR(64),
    created_at    TIMESTAMP,
    updated_at    TIMESTAMP,
    -- 标题是否仍在后台生成中；后加列，旧行可能为 NULL，实体侧用包装类型 Boolean 容 NULL
    title_pending BOOLEAN
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_conversation_conversation_id ON conversation (conversation_id);
CREATE INDEX IF NOT EXISTS idx_conversation_user_updated ON conversation (username, updated_at DESC);

-- 会话消息表：对话记忆的持久化（应用重启后上下文仍可恢复）
CREATE TABLE IF NOT EXISTS chat_message (
    id              BIGSERIAL PRIMARY KEY,
    conversation_id VARCHAR(64) NOT NULL,
    type            VARCHAR(16) NOT NULL,
    content         TEXT        NOT NULL,
    created_at      TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_chat_message_conversation ON chat_message (conversation_id, id);
