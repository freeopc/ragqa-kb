# ragqa-kb

一个面向中文技术文档的 **RAG 知识库问答服务**：支持多知识库管理、混合检索、重排、GraphRAG 知识图谱、文档在线预览与图片 OCR，前后端分离部署。

[English](README.en.md) | **简体中文**

![license](https://img.shields.io/badge/license-Apache--2.0-blue)
![java](https://img.shields.io/badge/Java-17-orange)
![spring boot](https://img.shields.io/badge/Spring%20Boot-3.4.1-brightgreen)
![spring ai](https://img.shields.io/badge/Spring%20AI-1.0.0-brightgreen)
![vue](https://img.shields.io/badge/Vue-3.5-42b883)

---

## 功能特性

### 知识库与文档
- 多知识库管理：每个知识库独立的向量块、上传记录与检索范围
- 多格式解析入库：
  - PDF 按页解析（保留 `page_number` 元数据，预览可跳转到命中页）
  - Word / Text / HTML / EPUB / MOBI / AZW（Tika）
  - Excel / 旧版二进制 PPT / CHM（专用解析与预览）
- 文档在线预览：PDF、Office、CHM、Excel（`xls-json`）
- 上传去重（按知识库 + 文件哈希）、粘贴文本入库、服务器本地目录批量导入
- 原文件存储可切换：本地目录（LOCAL）或 MinIO 对象存储（MINIO）

### 检索增强（RAG）
- **混合检索**：向量召回 + 关键词召回（Lucene 进程内索引，CJK 二元组分词 + BM25），RRF 融合
- **重排（Rerank）**：本地 `bge-reranker`（llama-server）或阿里云百炼 `gte-rerank-v2`，支持相对落差 + 绝对分下限双重过滤
- **相邻块扩展**：命中块前后各补一块，保证上下文连续
- **查询理解**：自动判断意图与问题改写，寒暄/追问走纯对话链路
- **对话记忆**：窗口化保留最近 N 条消息，持久化到数据库，重启不丢上下文
- **流式响应**：SSE 逐字下发，首字即显示，回答结束后回传引用来源

### GraphRAG 知识图谱
- 文档入库后异步抽取实体与关系写入 Neo4j（可配置模型、并发与批量窗口）
- 问答时按问题匹配实体，注入图谱三元组与关联原文片段
- 提供子图检索接口，前端可视化展示

### 图片长廊
- 从 PDF / Office 文档中抽取内嵌图片并建索引
- 可选 OCR（`qwen-vl-ocr`）识别截图文字，支持按图片内容搜索

### 管理与安全
- 内置管理员体系：`admin_user` 表存「随机盐 + SHA-256」散列，登录签发 Bearer 令牌（内存态，可配置有效期）
- 管理类接口通过拦截器 + `@RequireAdmin` 注解保护
- 目录导入与知识库删除等高危能力默认可控开关

### 国际化（i18n）
- 界面支持**简体中文**与**英文**，顶栏下拉即可切换，无需刷新页面
- 所选语言同时驱动三处：Element Plus 组件语言包、后端提示文案（`Accept-Language`；SSE 接口无法自定义请求头，改用 `lang` 查询参数）、以及大模型的作答语言

---

## 技术栈

| 层次 | 组件 |
|---|---|
| 运行时 | JDK 17 |
| 框架 | Spring Boot 3.4.1、Spring AI 1.0.0 |
| 元信息持久化 | Spring Data JPA + Hibernate |
| 向量库 | MariaDB 13（VECTOR / MHNSW，默认）、SQLite + sqlite-vec、PostgreSQL + pgvector（回退） |
| 关键词检索 | Apache Lucene 9.11（内存索引，CJK 二元组 + BM25） |
| 图数据库 | Neo4j 5（可选，可关闭） |
| 模型服务 | Ollama（本地 chat / embedding）、阿里云百炼 DashScope、DeepSeek API |
| 对象存储 | MinIO（可选） |
| 文档处理 | Spring AI Tika / PDF Reader、Apache POI、jsoup |
| 前端 | Vue 3 + Element Plus + Vite 6 |

---

## 目录结构

```
ragqa-kb/
├─ pom.xml                     # Maven 构建（Spring Boot 3.4.1 / Java 17）
├─ src/main/java/benguo/ragkb/
│  ├─ KbApplication.java       # 启动类
│  ├─ config/                  # 配置属性、鉴权拦截器、CORS、全局异常
│  ├─ controller/              # REST / SSE 接口
│  ├─ service/                 # RAG 主链路、混合检索、重排、向量库实现、文档解析
│  ├─ graph/                   # GraphRAG：抽取、存储、子图检索
│  ├─ entity/ repository/      # JPA 实体与仓储
├─ src/main/resources/
│  ├─ application.yml          # 全部 profile 与配置（敏感项均为环境变量）
│  ├─ schema.sql               # PostgreSQL 建表脚本（pgvector 回退模式使用）
│  └─ native/                  # sqlite-vec 原生扩展（vec0.dll / vec0.so）
└─ frontend/                   # Vue 3 + Vite 前端（base = /kb/）
```

---

## 快速开始

### 环境要求

- JDK 17+
- Maven 3.9+
- Node.js 18+（前端）
- 至少一套可用的检索后端：MariaDB 13（推荐，需 VECTOR 类型支持）或本地 SQLite（零外部依赖）
- 可选：Neo4j 5（知识图谱）、MinIO（对象存储）、Ollama / 阿里云百炼 / DeepSeek（模型服务）

### 1. 配置环境变量

所有口令、地址均通过环境变量注入，仓库内不含任何真实凭据。参考 [`.env.example`](.env.example)：

```bash
# MariaDB（默认 profile）
export MARIADB_HOST=localhost
export MARIADB_PASSWORD=your_password

# 或改用本地 SQLite（无需外部数据库，启动参数追加 sqlite profile）
# 无需设置 MARIADB_*

# 云端模型
export DASHSCOPE_API_KEY=sk-xxx      # dashscope profile：chat / embedding / rerank
export DEEPSEEK_API_KEY=sk-xxx       # deepseek 或 deepseek-chat profile（可选）

# 知识图谱与对象存储（可选）
export NEO4J_PASSWORD=your_password
export MINIO_ACCESS_KEY=xxx
export MINIO_SECRET_KEY=xxx
```

也可以在项目根目录创建 `config/application-local.yml` 存放本地真实连接信息（该目录下的 `application-local.yml` 已被 `.gitignore` 忽略，且不在 `src` 内、不会被打进 jar），默认激活的 `local` profile 会自动加载它。

### 2. 启动后端

```bash
mvn clean package -DskipTests
java -jar target/ragqa-kb-1.0.0.jar
```

默认地址 `http://localhost:8081/kb`（`server.servlet.context-path=/kb`），默认激活 profile 为 `mariadb,minio,dashscope,local`（`local` 用于加载 `application-local.yml` 本地私有覆盖，仓库中不存在该文件时自动跳过）。

首次启动会自动建表，并在 `admin_user` 为空时创建管理员账号（默认 `admin` / `admin123`，请立即修改）。

### 3. 启动前端

```bash
cd frontend
npm install
npm run dev
```

访问 `http://localhost:5174/kb/`。Vite 已把 `/kb/api` 代理到 `http://localhost:8081`。

### 4. 本地全离线（SQLite + Ollama）示例

```bash
java -jar target/ragqa-kb-1.0.0.jar \
  --spring.profiles.active=sqlite,local \
  --spring.ai.model.chat=ollama \
  --spring.ai.model.embedding=ollama
```

---

## 配置 profile 一览

| profile | 作用 |
|---|---|
| `mariadb` | MariaDB 13 作为元信息库 + 向量库（VECTOR + MHNSW 索引） |
| `sqlite` | SQLite 作为元信息库，sqlite-vec 作为向量库，完全去掉外部数据库 |
| `minio` | 上传原文件存 MinIO 对象存储 |
| `dashscope` | 对话 / 向量化 / 重排全部走阿里云百炼 |
| `deepseek` | 生成模型切到 DeepSeek，embedding 仍走本地 |
| `deepseek-chat` | 百炼向量化 + 重排，仅生成模型换成 DeepSeek（已有向量库无需重建） |
| `local`（自定义） | 加载 `config/application-local.yml` 本地私有覆盖，该文件不提交仓库 |

> 切换 embedding 供应商会导致向量语义空间变化，必须清空向量库并重新导入文档。

### 主要环境变量

| 变量 | 说明 | 默认值 |
|---|---|---|
| `MARIADB_HOST` / `MARIADB_PORT` / `MARIADB_DATABASE` | MariaDB 连接地址 | `localhost` / `3306` / `ragqa` |
| `MARIADB_USER` / `MARIADB_PASSWORD` | MariaDB 账号 | `root` / 空 |
| `PGHOST` / `PGPORT` / `PGUSER` / `PGPASSWORD` | PostgreSQL + pgvector 回退 | `localhost` / `15432` / `rag_user` / 空 |
| `OLLAMA_HOST` | Ollama 服务地址 | `localhost` |
| `RERANKER_HOST` / `RERANKER_PORT` / `RERANKER_MODEL` | 本地 llama-server 重排 | `localhost` / `8787` / `bge-reranker-v2-m3-Q4_K_M.gguf` |
| `MINIO_ENDPOINT` / `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` / `MINIO_BUCKET` | MinIO 配置 | `localhost:9000` / 空 / 空 / `ragqa` |
| `NEO4J_ENABLED` / `NEO4J_HOST` / `NEO4J_PORT` / `NEO4J_USER` / `NEO4J_PASSWORD` | Neo4j 配置 | `true` / `localhost` / `7687` / `neo4j` / 空 |
| `DASHSCOPE_API_KEY` | 阿里云百炼 API Key | 空 |
| `DEEPSEEK_API_KEY` | DeepSeek API Key | 空 |
| `ADMIN_USERNAME` / `ADMIN_PASSWORD` | 首次启动创建的管理员 | `admin` / `admin123` |
| `DIR_IMPORT_ENABLED` / `DIR_IMPORT_BASE_DIR` | 服务器目录导入开关与白名单 | `false` / `/data/knowledge` |

---

## API 一览

所有接口前缀为 `/kb/api/rag`。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/chat` | 问答（阻塞返回完整答案） |
| GET | `/chat/stream` | 问答（SSE 流式，末尾回传引用来源） |
| GET | `/stats` | 向量库统计与样例 |
| POST | `/upload` | 上传文档并入库 |
| POST | `/ingest` | 粘贴文本入库 |
| GET | `/uploads` `/questions` | 上传记录 / 问答记录 |
| POST | `/questions/{id}/to-knowledge` | 把优质问答沉淀进知识库 |
| GET | `/file/{storageRef}/preview` `/raw` | 文档预览与原始文件 |
| GET | `/file/{storageRef}/xls-json` `/chm-toc` | Excel / CHM 专用预览数据 |
| GET | `/kbs` `/kbs/settings` | 知识库列表与开关状态 |
| GET | `/conversations` `/{id}/messages` | 会话列表与历史消息 |
| GET | `/graph/status` `/graph/search` | 图谱状态与子图检索 |
| POST | `/graph/rebuild` | 重建知识图谱 |
| GET | `/images/sources` | 图片长廊来源与数量 |
| POST | `/images/maintenance/ocr` | 触发图片 OCR |
| POST | `/auth/login` `/auth/logout` `/auth/change-password` | 管理员鉴权 |
| GET | `/auth/me` | 会话校验 |

---

## 部署说明

- 后端固定部署在 `/kb` 路径下（`server.servlet.context-path`），前端 `vite.config.js` 的 `base` 同为 `/kb/`。
- 生产环境用 Nginx 反代 `/kb/` 到后端 8081，并把前端 `npm run build` 产物放到 `/kb/` 静态目录；SSE 需关闭代理缓冲（`proxy_buffering off`）。
- 构建产物为 Java 17 字节码（`maven.compiler.release=17`），可在任意 JDK 17+ 运行时启动。

---

## 安全提示

- 仓库内不含任何真实口令：全部走环境变量，`application.yml` 中的默认值均为空或示例值。
- 若曾将真实凭据提交到 Git 历史，请立刻轮换（数据库口令、MinIO 密钥、Neo4j 口令、云端 API Key）。
- 首次部署后请立即修改默认管理员密码（`POST /api/rag/auth/change-password`）。
- `rag.kb.delete-enabled`、`rag.dir-import.enabled` 属高风险能力，生产环境建议保持关闭。

---

## 参与贡献

欢迎提交 Issue 与 Pull Request。提交前请确保：

```bash
mvn clean package          # 后端编译 + 测试
cd frontend && npm run build   # 前端构建
```

---

## 许可证

本项目基于 [Apache License 2.0](LICENSE) 开源。
