# ragqa-kb

A **RAG knowledge base Q&A service** built for Chinese technical documentation: multi-knowledge-base management, hybrid retrieval, reranking, GraphRAG knowledge graph, in-browser document preview and image OCR, with the frontend and backend deployed separately.

**English** | [简体中文](README.md)

![license](https://img.shields.io/badge/license-Apache--2.0-blue)
![java](https://img.shields.io/badge/Java-17-orange)
![spring boot](https://img.shields.io/badge/Spring%20Boot-3.4.1-brightgreen)
![spring ai](https://img.shields.io/badge/Spring%20AI-1.0.0-brightgreen)
![vue](https://img.shields.io/badge/Vue-3.5-42b883)

---

## Features

### Knowledge bases and documents
- **Multiple knowledge bases**: every knowledge base keeps its own vector chunks, upload records and retrieval scope
- **Multi-format ingestion**:
  - PDF parsed page by page (the `page_number` metadata is kept so the preview can jump to the matching page)
  - Word / Text / HTML / EPUB / MOBI / AZW (via Tika)
  - Excel / legacy binary PPT / CHM (dedicated parsers and previewers)
- **In-browser preview** for PDF, Office, CHM and Excel (`xls-json`)
- **Upload deduplication** (per knowledge base + file hash), pasted-text ingestion, and bulk import from a server-side directory
- **Pluggable original-file storage**: local directory (`LOCAL`) or MinIO object storage (`MINIO`)

### Retrieval augmentation
- **Hybrid retrieval**: vector recall + keyword recall (in-process Lucene index, CJK bigram tokenization with BM25), fused with RRF
- **Reranking**: local `bge-reranker` (llama-server) or Alibaba Cloud Bailian `gte-rerank-v2`, with dual filtering (relative drop-off plus an absolute score floor)
- **Neighbour expansion**: one extra chunk is added on each side of every hit to keep the context continuous
- **Query understanding**: intent detection and question rewriting; greetings and follow-ups go through a plain-chat path that skips retrieval
- **Conversation memory**: a windowed history of the last N messages, persisted to the database so context survives restarts
- **Streaming responses**: SSE token-by-token delivery shows the first character immediately, and the cited sources are sent once the answer is complete

### GraphRAG knowledge graph
- Entities and relations are extracted asynchronously after ingestion and written to Neo4j (model, concurrency and batch window are configurable)
- At question time, matching entities are looked up and the graph triples plus the related original passages are injected into the context
- A subgraph search endpoint backs the frontend visualisation

### Image gallery
- Embedded images are extracted from PDF / Office documents and indexed
- Optional OCR (`qwen-vl-ocr`) recognises text in screenshots, enabling search by image content

### Administration and security
- Built-in admin system: the `admin_user` table stores a random salt + SHA-256 hash, and login issues a Bearer token (in-memory, configurable TTL)
- Admin endpoints are protected by an interceptor plus the `@RequireAdmin` annotation
- High-risk capabilities such as directory import and knowledge base deletion are gated behind switches that default to off

### Internationalization
- UI available in **Simplified Chinese** and **English**, switchable from the top bar with no page reload
- The selected language drives the Element Plus locale, the backend message bundle (via `Accept-Language`, or the `lang` query parameter on SSE endpoints, which cannot set request headers) and the language the LLM answers in

---

## Tech stack

| Layer | Component |
|---|---|
| Runtime | JDK 17 |
| Framework | Spring Boot 3.4.1, Spring AI 1.0.0 |
| Metadata persistence | Spring Data JPA + Hibernate |
| Vector store | MariaDB 13 (VECTOR / MHNSW, default), SQLite + sqlite-vec, PostgreSQL + pgvector (fallback) |
| Keyword search | Apache Lucene 9.11 (in-memory index, CJK bigrams + BM25) |
| Graph database | Neo4j 5 (optional, can be disabled) |
| Model services | Ollama (local chat / embedding), Alibaba Cloud Bailian DashScope, DeepSeek API |
| Object storage | MinIO (optional) |
| Document processing | Spring AI Tika / PDF Reader, Apache POI, jsoup |
| Frontend | Vue 3 + Element Plus + Vite 6 |

---

## Project layout

```
ragqa-kb/
├─ pom.xml                     # Maven build (Spring Boot 3.4.1 / Java 17)
├─ src/main/java/benguo/ragkb/
│  ├─ KbApplication.java       # Entry point
│  ├─ config/                  # Config properties, auth interceptor, CORS, global exception handling
│  ├─ controller/              # REST / SSE endpoints
│  ├─ service/                 # RAG pipeline, hybrid retrieval, reranking, vector stores, document parsing
│  ├─ graph/                   # GraphRAG: extraction, storage, subgraph search
│  ├─ entity/ repository/      # JPA entities and repositories
├─ src/main/resources/
│  ├─ application.yml          # All profiles and settings (secrets come from environment variables)
│  ├─ messages*.properties     # User-facing backend messages (zh-CN default, en)
│  ├─ schema.sql               # PostgreSQL DDL (used by the pgvector fallback mode)
│  └─ native/                  # sqlite-vec native extension (vec0.dll / vec0.so)
└─ frontend/                   # Vue 3 + Vite frontend (base = /kb/)
```

---

## Quick start

### Requirements

- JDK 17+
- Maven 3.9+
- Node.js 18+ (frontend)
- At least one usable retrieval backend: MariaDB 13 (recommended, requires VECTOR support) or local SQLite (no external dependency)
- Optional: Neo4j 5 (knowledge graph), MinIO (object storage), Ollama / Alibaba Cloud Bailian / DeepSeek (model services)

### 1. Set environment variables

Every password and endpoint is injected through environment variables; the repository contains no real credentials. See [`.env.example`](.env.example):

```bash
# MariaDB (default profile)
export MARIADB_HOST=localhost
export MARIADB_PASSWORD=your_password

# Or switch to local SQLite (no external database; append the sqlite profile at startup)
# No MARIADB_* variables needed

# Cloud models
export DASHSCOPE_API_KEY=sk-xxx      # dashscope profile: chat / embedding / rerank
export DEEPSEEK_API_KEY=sk-xxx       # deepseek or deepseek-chat profile (optional)

# Knowledge graph and object storage (optional)
export NEO4J_PASSWORD=your_password
export MINIO_ACCESS_KEY=xxx
export MINIO_SECRET_KEY=xxx
```

You can also create `config/application-local.yml` in the project root to hold local connection details. Files in that directory are ignored by `.gitignore`, live outside `src` so they never end up in the jar, and are loaded automatically by the `local` profile, which is active by default.

### 2. Start the backend

```bash
mvn clean package -DskipTests
java -jar target/ragqa-kb-1.0.0.jar
```

The service listens on `http://localhost:8081/kb` (`server.servlet.context-path=/kb`). The default active profiles are `mariadb,minio,dashscope,local`; `local` only loads `application-local.yml` for private overrides and is skipped when the file is absent.

On first start the schema is created automatically, and an admin account is created when `admin_user` is empty (default `admin` / `admin123` — change it immediately).

### 3. Start the frontend

```bash
cd frontend
npm install
npm run dev
```

Open `http://localhost:5174/kb/`. Vite already proxies `/kb/api` to `http://localhost:8081`.

### 4. Fully offline example (SQLite + Ollama)

```bash
java -jar target/ragqa-kb-1.0.0.jar \
  --spring.profiles.active=sqlite,local \
  --spring.ai.model.chat=ollama \
  --spring.ai.model.embedding=ollama
```

---

## Profiles

| Profile | Purpose |
|---|---|
| `mariadb` | MariaDB 13 as both the metadata database and the vector store (VECTOR + MHNSW index) |
| `sqlite` | SQLite as the metadata database and sqlite-vec as the vector store, removing all external databases |
| `minio` | Store original uploaded files in MinIO object storage |
| `dashscope` | Chat, embedding and reranking all go through Alibaba Cloud Bailian |
| `deepseek` | Switch the generation model to DeepSeek while embeddings stay local |
| `deepseek-chat` | Bailian embedding + reranking with only the generation model swapped to DeepSeek (no need to rebuild existing vectors) |
| `local` (custom) | Loads `config/application-local.yml` for private overrides; the file is never committed |

> Switching embedding providers changes the vector semantic space, so the vector store must be cleared and all documents re-ingested.

### Key environment variables

| Variable | Description | Default |
|---|---|---|
| `MARIADB_HOST` / `MARIADB_PORT` / `MARIADB_DATABASE` | MariaDB connection | `localhost` / `3306` / `ragqa` |
| `MARIADB_USER` / `MARIADB_PASSWORD` | MariaDB credentials | `root` / empty |
| `PGHOST` / `PGPORT` / `PGUSER` / `PGPASSWORD` | PostgreSQL + pgvector fallback | `localhost` / `15432` / `rag_user` / empty |
| `OLLAMA_HOST` | Ollama service address | `localhost` |
| `RERANKER_HOST` / `RERANKER_PORT` / `RERANKER_MODEL` | Local llama-server reranker | `localhost` / `8787` / `bge-reranker-v2-m3-Q4_K_M.gguf` |
| `MINIO_ENDPOINT` / `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` / `MINIO_BUCKET` | MinIO settings | `localhost:9000` / empty / empty / `ragqa` |
| `NEO4J_ENABLED` / `NEO4J_HOST` / `NEO4J_PORT` / `NEO4J_USER` / `NEO4J_PASSWORD` | Neo4j settings | `true` / `localhost` / `7687` / `neo4j` / empty |
| `DASHSCOPE_API_KEY` | Alibaba Cloud Bailian API key | empty |
| `DEEPSEEK_API_KEY` | DeepSeek API key | empty |
| `ADMIN_USERNAME` / `ADMIN_PASSWORD` | Admin account created on first start | `admin` / `admin123` |
| `DIR_IMPORT_ENABLED` / `DIR_IMPORT_BASE_DIR` | Server directory import switch and allow-list root | `false` / `/data/knowledge` |

---

## API overview

All endpoints are prefixed with `/kb/api/rag`.

| Method | Path | Description |
|---|---|---|
| GET | `/chat` | Q&A, returning the complete answer |
| GET | `/chat/stream` | Q&A over SSE, with the cited sources sent at the end (`lang` sets the answer language) |
| GET | `/stats` | Vector store statistics and samples |
| POST | `/upload` | Upload and ingest documents |
| POST | `/ingest` | Ingest pasted text |
| GET | `/uploads` `/questions` | Upload records / Q&A records |
| POST | `/questions/{id}/to-knowledge` | Promote a good Q&A pair into a knowledge base |
| GET | `/file/{storageRef}/preview` `/raw` | Document preview and original file |
| GET | `/file/{storageRef}/xls-json` `/chm-toc` | Dedicated preview payloads for Excel / CHM |
| GET | `/kbs` `/kbs/settings` | Knowledge base list and capability switches |
| GET | `/conversations` `/{id}/messages` | Conversation list and message history |
| GET | `/graph/status` `/graph/search` | Graph status and subgraph search |
| POST | `/graph/rebuild` | Rebuild the knowledge graph |
| GET | `/images/sources` | Image gallery sources and counts |
| POST | `/images/maintenance/ocr` | Trigger image OCR |
| POST | `/auth/login` `/auth/logout` `/auth/change-password` | Admin authentication |
| GET | `/auth/me` | Session check |

---

## Deployment notes

- The backend is always mounted under `/kb` (`server.servlet.context-path`), and `base` in the frontend `vite.config.js` is `/kb/` as well.
- In production, reverse-proxy `/kb/` to the backend on port 8081 with Nginx and serve the `npm run build` output from the `/kb/` static directory. SSE requires proxy buffering to be disabled (`proxy_buffering off`).
- The build produces Java 17 bytecode (`maven.compiler.release=17`) and runs on any JDK 17+ runtime.

---

## Security notes

- No real credentials are committed: everything comes from environment variables, and the defaults in `application.yml` are empty or placeholders.
- If real credentials were ever committed to Git history, rotate them immediately (database password, MinIO keys, Neo4j password, cloud API keys).
- Change the default admin password right after the first deployment (`POST /api/rag/auth/change-password`).
- `rag.kb.delete-enabled` and `rag.dir-import.enabled` are high-risk capabilities; keep them disabled in production.

---

## Contributing

Issues and pull requests are welcome. Before submitting, please make sure both builds pass:

```bash
mvn clean package                # backend compile + tests
cd frontend && npm run build     # frontend build
```

---

## License

Released under the [Apache License 2.0](LICENSE).
