# 纸质试卷智能扫描识别系统（Exam Scan）

一套完整的试卷数字化解决方案：扫描 → 图文分区 → OCR 识别 → 按题型切题入库 → 搜题 → 智能组卷 → 生成答题卡 → 扫描阅卷。

## 技术栈

| 层 | 技术 | 端口 |
|---|---|---|
| 前端 | Vue 3 + Vite + Element Plus | 5173 |
| 后端 | Spring Boot 3.3 + MyBatis-Plus 3.5 | 8090 |
| OCR 服务 | Python FastAPI + RapidOCR(PP-OCRv4) + OpenCV | 8801 |
| 数据库 | 默认 H2（免安装），生产切换 MySQL 8 | - |

## 快速启动

```bash
# Windows：一键启动 OCR(8801) + 后端(8091) + 前端(5173)
start-exam.bat

# 停止全部服务
stop-exam.bat

# 只启动单个服务（在新窗口直接运行对应的 run 脚本即可）
run-ocr.bat         # OCR 服务 (8801)
run-backend.bat     # Spring Boot 后端 (8091)
run-frontend.bat    # 前端开发服务器 (5173)
```

打开 http://localhost:5173 即可使用。首次启动自动导入 27 道演示题。

> 不启动 OCR 服务也能用：后端自动降级为演示模式（Mock 数据模拟识别结果）。

## 九大功能对应实现

1. **图文区域划分** — `ocr-service/layout.py`：倾斜校正 + 自适应二值化 + 形态学分析，区分 TEXT / IMAGE / TABLE 区块，前端可视化叠加显示
2. **OCR 识别** — RapidOCR（PP-OCRv4 中英文模型），单页约 3 秒，可插拔引擎（`OcrClient` 支持 local / cloud / mock）
3. **按题型分类** — `QuestionSplitter.java`：大题标题上下文 + 题干特征 + 选项检测，识别选择/填空/判断/计算/解答/作图/实验 7 类题型
4. **存入本地数据库** — H2 文件库开箱即用；MySQL 脚本在 `backend/src/main/resources/db/schema-mysql.sql`，切换只需 `--spring.profiles.active=mysql`
5. **搜题** — 关键词/题型/学科/难度/知识点多维筛选 + 基于 2-gram TF-IDF 余弦相似度的相似题推荐（粘贴题干即可搜题）
6. **组卷（可设分值）** — 按题型配置题量与每题分值，自动选题（难度梯度抽样）、总分校验、卷内逐题调分、导出 Word
7. **解答功能** — 题目详情页展示答案与解析，支持人工编辑校正 OCR 结果
8. **生成答题卡** — 依据试卷自动排版：四角定位块 + 考号涂卡区 + 客观题涂点 + 主观题答题框，可预览/下载 PNG（300dpi A4）
9. **扫描阅卷** — 四点透视校正（纯 Java 单应矩阵实现）→ 涂点填充率识别 → 自动判分（含多涂/空白检测、判断题√×映射）→ 主观题人工复核

## 目录结构

```
exam-scan/
├── backend/          # Spring Boot 后端（含全部业务模块）
│   └── src/main/java/com/examscan/modules/
│       ├── scan/       扫描识别（上传/OCR编排/切题/入库）
│       ├── question/   题库与搜题
│       ├── paper/      组卷与导出
│       ├── answer/     答题卡生成
│       └── grading/    阅卷判分
├── frontend/         # Vue3 前端（6 个页面）
├── ocr-service/      # Python OCR 服务（版面分析 + RapidOCR）
├── data/             # 运行时数据（H2 库、上传图片、切图）
├── start-exam.bat    # 一键启动 / stop-exam.bat 一键停止
├── run-*.bat         # 单独启动某个服务
└── env.bat           # 本机环境变量（Java/Python/Node 路径、端口）
```

## 切换 MySQL

1. 执行 `backend/src/main/resources/db/schema-mysql.sql` 建库建表（幂等脚本，不会删除已有数据）
2. 通过环境变量提供数据库账号密码（不要写进仓库）：
   - `SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD`（systemd 可放 `/etc/exam-scan/mysql.env`）
3. 启动参数加 `--spring.profiles.active=mysql`
4. 生产 MySQL 建议配置：`bind-address=127.0.0.1`、`mysqlx=OFF`、`innodb_buffer_pool_size=128M`、`disable_log_bin`、`performance_schema=OFF`

## 登录鉴权

- 系统默认启用登录保护：除登录页、帮助页外，`/api/**` 与 `/files/**` 均需登录（支持浏览器 HttpOnly Cookie 与 `Authorization: Bearer <token>`）。
- 通过环境变量配置：`EXAM_AUTH_USERNAME`、`EXAM_AUTH_PASSWORD`、`EXAM_AUTH_SECRET`（systemd 可放 `/etc/exam-scan/auth.env`，权限 600）；`EXAM_AUTH_SECRET` 用于签名 token（默认 30 天有效），未配置时每次重启生成临时密钥。
- 本地 H2 开发默认账号：`admin / examscan123`（生产 mysql profile 未配置 `EXAM_AUTH_PASSWORD` 会拒绝启动）。
- 登录接口：`POST /api/auth/login`（`{"username","password"}`）、`GET /api/auth/me`、`POST /api/auth/logout`；同一 IP 连续 5 次密码错误锁定 5 分钟。

## 运维备份与恢复

- 服务器脚本在 `deploy/linux/backup/`：
  - `mysql-backup.sh`：每日 `mysqldump --single-transaction` 压缩备份，保留 14 天（cron 03:30）
  - `storage-backup.sh`：每日完整快照 `data/storage`，保留 7 天（cron 03:15）
- 恢复演练要点：
  - MySQL：将 dump 中表名加临时前缀导入同库校验 13 张表行数后删除临时表，或恢复到新库；
  - 存储：从快照目录复制文件到临时目录做 SHA256 对比，确认与线上一致。
- 回退 H2：systemd 中把 `--spring.profiles.active=mysql` 改回 `h2`，旧 H2 数据文件与切换前备份保留在 `/opt/exam-scan/backups/`。

## OCR 与阅卷性能说明

- 考生信息区仅识别手写考号（姓名/班级由考号查询考生库）；空白考号区只做 1 次普通 OCR 后提前结束，不再走增强与整区兜底；增强兜底走 `/ocr/recognize_enhanced` 单遍识别。
- OCR 服务启动时自动预热检测/识别/增强模型，避免重启后首张答题卡识别明显变慢。
- 阅卷模式默认 `fast`（快速截图，主观题人工判分），可在阅卷页切换为 `ocr`（额外识别主观题手写答案作打分参考）；`ocr` 模式主观题逐题增强识别，2 核服务器上耗时明显更长。
- 阅卷详情接口默认不再内联 base64 切图（前端用 `cellCrop` URL 按需加载），也不再回传 `detailJson` 原始字符串，单条详情从约 390KB 降至约 12KB。
- 阅卷记录轮询支持 `afterId` 增量拉取（`: GET /api/grading/list?paperId=&afterId=`），无新记录时仅返回空数组（约 40B），桌面端约每分钟自动全量刷新兜底。
- 上传图片前端压缩：手机阅卷/扫描最长边 2000px、质量 0.85；桌面阅卷最长边 2400px、质量 0.9，降低上传与预处理开销。

## 自动化测试

```bash
# 后端测试（Spring Boot Test + H2 内存库 + MockMvc，无需 MySQL/OCR 服务）
cd backend && mvn test
```

测试覆盖：登录/Cookie/Bearer 鉴权与限流、自定义答题卡创建/保存答案/渲染、阅卷列表（不含 detailJson）、重判/人工给分、成绩统计与错题统计、考生错题与 Excel 导出。

## 已验证的端到端测试

- 上传试卷图片 → 版面分区（3 文字块 + 1 图片块，3 秒）→ 切出 6 题 → 题型分类正确 → 入库
- 自动组卷 21 题 96 分，缺题时给出警告提示
- 生成答题卡 → 模拟填涂 → 扫描阅卷：考号 `20240108` 识别正确，10 道客观题判分全部正确（对 6 错 4）
- Word 导出（试卷/含答案版）
