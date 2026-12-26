# java-backend

与现有 `backend/`（FastAPI）并行存在的新 Java 工程，用于等价替换后端。当前仓库中的 `frontend/`、`backend/` 代码不做任何改动。

## 当前阶段

仅完成工程骨架、配置加载、数据源、Jackson 契约基础设置、CORS、静态资源与健康检查；业务接口与评测引擎尚未实现。

## 配置优先级

从高到低：系统环境变量 → `../java-backend/.env` → `application.yml` 默认值。

`.env` 默认加载路径为 `../java-backend/.env`（相对进程工作目录），可通过 `ENV_FILE` 环境变量覆盖。文件不存在时仅告警，不影响启动。

## 关键配置

| 变量 | 默认值 | 说明 |
|---|---|---|
| `DATABASE_URL` | `jdbc:sqlite:../backend/eval_platform.db` | 直接读写现有 SQLite 文件，可通过环境变量覆盖 |
| `UPLOAD_DIR` | `../backend/uploads` | 与现有 RAG 文档路径保持一致，可通过环境变量覆盖 |
| `CORS_ORIGINS` | `http://localhost:5173` | 逗号分隔 |
| `ENV_FILE` | `../java-backend/.env` | `.env` 文件路径 |

## 构建与运行

```bash
cd java-backend
cp .env.example .env
mvn spring-boot:run
```

验证：`GET http://localhost:8000/api/health` 返回 `{"status":"ok"}`。

新 Java 代码需遵循 Alibaba Java 开发手册 / P3C 规则。
