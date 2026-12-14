# AI Data Insights Dashboard

招聘数据分析看板：岗位数据可视化 + AI 求职分析。

由两个独立服务组成：本仓库是**业务后端**（Spring Boot），配套的 **ai-service**（FastAPI）负责模型调用。AI 服务无状态、不连数据库，只允许后端通过内网调用。

## 系统架构

```
浏览器
  │
  ▼
Nginx（前端静态资源 + /api 反向代理）
  │
  ▼
server  Spring Boot :8081    context-path = /api
  ├── MySQL 8.4    业务数据
  ├── Redis 7      缓存 / 短信验证码 / JWT 黑名单
  └── HTTP + X-Internal-Token
        │
        ▼
     ai-service  FastAPI :8000（仅内网可达）
        │
        ▼
     DeepSeek（OpenAI 兼容协议）
```

## 功能模块

| 模块 | 接口前缀 | 说明 |
|---|---|---|
| 认证 | `/api/auth` | 短信验证码、注册、密码登录、验证码登录（未注册自动注册）、重置密码、退出登录 |
| 首页 | `/api/home` | 岗位列表与详情、薪资区间分布、技能热度、城市分布、经验薪资、下拉选项（免登录） |
| AI | `/api/ai` | 流式对话（SSE）、岗位匹配分析、会话列表/详情/批量删除 |
| 用户 | `/api/user` | 岗位收藏、岗位匹配报告保存/查询/删除 |
| 个人信息 | `/api/personalInfo` | 个人资料、头像上传、求职意向 |

AI 对话使用 SSE 流式返回，帧格式固定：首帧 `conversationId` → `content` 增量 → `[DONE]`，异常为 `error`。

### 岗位问答

登录后向 `POST /api/ai/chat` 发送以下 JSON，并携带 `Authorization: Bearer <token>`。

```json
{
  "scene": "jobSearch",
  "input": "北京有哪些岗位要求 Python 或数据看板经验？",
  "city": "北京",
  "keywords": ["Python", "数据看板"]
}
```

`city` 和 `keywords` 可省略。后端会尝试从本轮问题识别城市和关键词。需要控制召回时，直接提供城市或最多 6 个关键词。多个词任一匹配即可进入候选，命中更多关键词和岗位标题的结果优先。继续追问时可沿用 `conversationId` 并通过 `messages` 发送上下文，最后一条用户消息用于本轮检索。

关键词检索直接读取 `job_positions_v2` 中有 JD 正文的岗位，每轮最多注入 5 条证据。爬虫写入的新正文在下次查询时即可参与关键词检索。回答附候选岗位 ID，可用 `GET /api/home/jobDetail?id=<岗位 ID>` 查看。开启可选的向量召回后，普通岗位查询在关键词和同义词都未命中时会尝试查 Chroma。

本地调试时，在 ai-service 的虚拟环境安装 `requirements-vector.txt`，启动 Chroma 并为它指定持久化目录。

```powershell
.\.venv\Scripts\python.exe -m pip install -r requirements-vector.txt
.\.venv\Scripts\chroma.exe run --host 127.0.0.1 --port 8002 --path .chroma-data
```

在另一个终端为同步脚本配置 `MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USERNAME` 和 `MYSQL_PASSWORD`，然后在 ai-service 目录执行：

```powershell
.\.venv\Scripts\python.exe -m app.sync_job_vectors
```

在 FastAPI 和 Java 的运行环境都设置 `AI_VECTOR_ENABLED=true` 后重启服务。同步脚本默认连接本机 8002 端口，可用 `AI_CHROMA_HOST` 和 `AI_CHROMA_PORT` 覆盖。新 JD 写入后再次执行脚本即可更新索引。首次运行会下载 BGE 模型，`AI_EMBEDDING_CACHE` 可指定模型缓存位置。初始余弦相似度门槛为 0.62，可通过 `AI_VECTOR_MIN_SIMILARITY` 调整。

生产部署时在 `.env.prod` 设置 `AI_VECTOR_ENABLED=true`，在 `deploy/` 执行：

```bash
docker compose --env-file .env.prod -f docker-compose.prod.yml --profile vector up -d --build
docker compose --env-file .env.prod -f docker-compose.prod.yml --profile vector exec -T ai-service python -m app.sync_job_vectors
```

## 技术栈

- **后端**：Java 17、Spring Boot 3.5.16、MyBatis-Plus 3.5.18、Spring Security + JWT、MySQL 8.4、Redis 7、Knife4j
- **AI 服务**：Python 3.12、FastAPI、Uvicorn、openai SDK（`deepseek-chat`；`fake` 通道用于联调，不产生费用）

## 目录结构

```
server/
├── src/main/java/com/aidata/insights/
│   ├── controller/     接口层（auth / home / ai / user / personalInfo）
│   ├── service/        业务实现
│   ├── mapper/         数据访问
│   ├── entity/         实体
│   ├── security/       JWT 认证与鉴权
│   └── config/         安全、Redis、S3、线程池等配置
├── src/main/resources/ application.yml、application-dev.yml、application-prod.yml
├── deploy/             生产部署（Compose、Nginx、SQL、部署手册）
└── pom.xml
```

配套 ai-service 的目录结构：

```
ai-service/
├── app/
│   ├── main.py          FastAPI 入口
│   ├── api/internal.py  内部接口（/internal/chat/stream、/internal/report）
│   ├── services/llm.py  模型调用与流式输出
│   ├── prompts.py       按 scene 维护系统提示词
│   └── core/config.py   AI_ 前缀环境变量
└── Dockerfile
```

## 本地启动

前置依赖：MySQL（库 `recruitment_dashboard`）、Redis。

分别在两个目录下执行（两个独立服务，各开一个终端）。

```powershell
# 终端 1：在 ai-service 目录
.\.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000 --reload
```

```powershell
# 终端 2：在本仓库（server）根目录，默认 profile=dev，端口 8081
mvn spring-boot:run
```

验证：

- 后端健康检查 `http://localhost:8081/api/actuator/health`
- 接口文档 `http://localhost:8081/api/doc.html`（仅 dev 开启）
- AI 服务 `http://127.0.0.1:8000/healthz`

## 生产部署

Docker Compose 编排 `nginx + server + ai-service + mysql + redis`（MinIO 走 `s3` profile，默认不启动），完整步骤、环境变量与验证命令见 [deploy/README.md](deploy/README.md)。

## 配置要点

- `AI_INTERNAL_TOKEN` 两侧必须完全一致，不一致时 AI 对话全部 401，但服务表面正常。
- 生产环境 `JWT_SECRET` 强制由环境变量注入，缺失直接启动失败。
- 生产 `UPLOAD_STORAGE_TYPE` 默认 `s3`，`S3_*` 未配全会启动失败。
- 系统提示词以 ai-service 的 `app/prompts.py` 为唯一来源；后端 `app.ai.system-prompt` 留空，仅用于紧急覆盖。

## 数据库

初始化脚本位于 `deploy/sql/`：

| 文件 | 用途 |
|---|---|
| `initdb/00_schema.sql` | 空库建表，14 张表 |
| `initdb/01_data.sql` | 业务数据（体积大，不入库，部署时手动上传） |
| `01_schema.sql` | 已有库的幂等增量（索引 + 技能字典表） |
| `02_skill_seed.sql` | 技能字典与标签映射种子数据 |

核心表：`job_positions_v2`（岗位主表，含 JD 全文与技能标签）、`app_user`、`user_preference`、`user_favorite`、`job_match_report`、`ai_conversation`、`ai_message`、`city`、`skill_dict`、`tag_skill_map`。
