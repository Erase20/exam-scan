-- H2 (MySQL 兼容模式) 建表脚本 —— 结构与 schema-mysql.sql 一致
CREATE TABLE IF NOT EXISTS scan_doc (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_name       VARCHAR(200) NOT NULL,
    doc_type       VARCHAR(20)  DEFAULT 'PAPER',
    subject        VARCHAR(50),
    grade          VARCHAR(50),
    source_file    VARCHAR(500),
    page_count     INT DEFAULT 1,
    status         VARCHAR(20) DEFAULT 'UPLOADED',
    ocr_engine     VARCHAR(30),
    parse_ms       BIGINT DEFAULT 0,
    remark         VARCHAR(500),
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        TINYINT DEFAULT 0
);

CREATE TABLE IF NOT EXISTS scan_page (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_id         BIGINT NOT NULL,
    page_no        INT NOT NULL,
    image_path     VARCHAR(500),
    width          INT DEFAULT 0,
    height         INT DEFAULT 0,
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS scan_block (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_id         BIGINT NOT NULL,
    page_id        BIGINT NOT NULL,
    page_no        INT NOT NULL,
    block_type     VARCHAR(20) NOT NULL,
    x              INT DEFAULT 0,
    y              INT DEFAULT 0,
    w              INT DEFAULT 0,
    h              INT DEFAULT 0,
    sort_no        INT DEFAULT 0,
    content        CLOB,
    confidence     DECIMAL(5,4),
    image_path     VARCHAR(500),
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS knowledge_point (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    name           VARCHAR(120) NOT NULL,
    subject        VARCHAR(50),
    grade          VARCHAR(50),
    parent_id      BIGINT DEFAULT 0,
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS question (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_id         BIGINT,
    block_id       BIGINT,
    page_no        INT,
    q_no           VARCHAR(20),
    q_type         VARCHAR(20) DEFAULT 'OTHER',
    section_order  INT DEFAULT 0      COMMENT '大题序号(一/二/三 -> 1/2/3), 0 表示未识别到题型大类',
    section_title  VARCHAR(100)       COMMENT '大题标题, 如 填空题',
    seq            INT DEFAULT 0      COMMENT '卷内连续序号',
    course_no      VARCHAR(64) DEFAULT NULL COMMENT '课号(课程编号, 字符串, 可为空), 即原来的课序',
    stem           CLOB NOT NULL,
    options        CLOB,
    answer         CLOB,
    analysis       CLOB,
    difficulty     TINYINT DEFAULT 3,
    score          DECIMAL(5,1) DEFAULT 5.0,
    subject        VARCHAR(50),
    grade          VARCHAR(50),
    knowledge      VARCHAR(255),
    has_image      TINYINT DEFAULT 0,
    image_path     VARCHAR(500),
    source         VARCHAR(50) DEFAULT 'SCAN',
    status         VARCHAR(20) DEFAULT 'NORMAL',
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        TINYINT DEFAULT 0
);

-- 兼容已存在的库：列已存在时 IF NOT EXISTS 使其安全跳过
ALTER TABLE question ADD COLUMN IF NOT EXISTS course_no VARCHAR(64);
-- 「课序」已并入「课号」：旧库可按需执行一次数据迁移（整数 -> 字符串）后删除废弃列
-- UPDATE question SET course_no = CAST(lesson_order AS VARCHAR) WHERE (course_no IS NULL OR course_no = '') AND lesson_order IS NOT NULL;
-- ALTER TABLE question DROP COLUMN IF EXISTS lesson_order;

CREATE TABLE IF NOT EXISTS paper (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    title          VARCHAR(200) NOT NULL,
    subject        VARCHAR(50),
    grade          VARCHAR(50),
    total_score    DECIMAL(6,1) DEFAULT 0,
    duration       INT DEFAULT 90,
    question_count INT DEFAULT 0,
    paper_type     VARCHAR(20) DEFAULT 'MANUAL',
    config_json    CLOB,
    status         VARCHAR(20) DEFAULT 'DRAFT',
    remark         VARCHAR(500),
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        TINYINT DEFAULT 0
);

CREATE TABLE IF NOT EXISTS paper_item (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    paper_id       BIGINT NOT NULL,
    question_id    BIGINT NOT NULL,
    section_no     INT DEFAULT 1,
    section_name   VARCHAR(100),
    q_type         VARCHAR(20) NOT NULL,
    sort_no        INT DEFAULT 0,
    score          DECIMAL(5,1) DEFAULT 5.0,
    option_order   VARCHAR(60)
);

CREATE TABLE IF NOT EXISTS answer_sheet (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    paper_id       BIGINT,
    title          VARCHAR(200) NOT NULL,
    layout_json    CLOB,
    page_count     INT DEFAULT 2,
    marker_count   INT DEFAULT 4,
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        TINYINT DEFAULT 0
);

CREATE TABLE IF NOT EXISTS student (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    name           VARCHAR(50) NOT NULL,
    student_no     VARCHAR(40) NOT NULL,
    class_name     VARCHAR(60),
    grade          VARCHAR(50),
    gender         VARCHAR(10),
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS grade_sheet (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    sheet_id       BIGINT,
    paper_id       BIGINT NOT NULL,
    student_no     VARCHAR(40),
    student_name   VARCHAR(50),
    image_path     VARCHAR(500),
    objective_score DECIMAL(6,1) DEFAULT 0,
    subjective_score DECIMAL(6,1) DEFAULT 0,
    total_score    DECIMAL(6,1) DEFAULT 0,
    full_score     DECIMAL(6,1) DEFAULT 0,
    status         VARCHAR(20) DEFAULT 'AUTO',
    detail_json    CLOB,
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted        TINYINT DEFAULT 0
);

-- ------------------------------------------------------------
-- 兼容升级：为已有库补齐「题型大类」归属字段
-- ------------------------------------------------------------
ALTER TABLE question ADD COLUMN IF NOT EXISTS section_order INT DEFAULT 0;
ALTER TABLE question ADD COLUMN IF NOT EXISTS section_title VARCHAR(100);
ALTER TABLE question ADD COLUMN IF NOT EXISTS seq INT DEFAULT 0;

-- 阅卷记录补录班级
ALTER TABLE grade_sheet ADD COLUMN IF NOT EXISTS class_name VARCHAR(50);
-- 阅卷模式：ocr=全部OCR / fast=快速截图（不调 OCR）
ALTER TABLE grade_sheet ADD COLUMN IF NOT EXISTS mode VARCHAR(10) DEFAULT 'ocr';
-- 选项随机重排映射（新位置 i 显示原选项 order[i]；null=未重排）
ALTER TABLE paper_item ADD COLUMN IF NOT EXISTS option_order VARCHAR(60);
-- 考生性别（阶梯人物卡）
ALTER TABLE student ADD COLUMN IF NOT EXISTS gender VARCHAR(10);
ALTER TABLE student DROP COLUMN IF EXISTS exam_room;

-- ------------------------------------------------------------
-- 试卷文件夹（已组试卷分类管理）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS paper_folder (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    name        VARCHAR(50) NOT NULL,
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
ALTER TABLE paper ADD COLUMN IF NOT EXISTS folder_id BIGINT;

-- ------------------------------------------------------------
-- 自定义题型（内置题型仍由 QuestionType 枚举定义，本表只存用户新增的题型）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS question_type (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    code           VARCHAR(40) NOT NULL,
    name           VARCHAR(50) NOT NULL,
    display_order  INT DEFAULT 9,
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- ------------------------------------------------------------
-- 试卷大题定义（按试卷保存大题名称与题型；允许存在没有小题的空大题）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS paper_section (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    paper_id       BIGINT NOT NULL,
    section_no     INT NOT NULL,
    section_name   VARCHAR(100) NOT NULL,
    q_type         VARCHAR(40) NOT NULL DEFAULT 'OTHER',
    create_time    TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
