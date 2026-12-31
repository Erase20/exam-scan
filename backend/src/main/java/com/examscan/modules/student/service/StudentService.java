package com.examscan.modules.student.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.examscan.common.BizException;
import com.examscan.modules.grading.entity.GradeSheet;
import com.examscan.modules.grading.mapper.GradeSheetMapper;
import com.examscan.modules.paper.entity.Paper;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.paper.mapper.PaperMapper;
import com.examscan.modules.paper.service.PaperExportService;
import com.examscan.modules.student.entity.Student;
import com.examscan.modules.student.mapper.StudentMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 考生管理：名单导入（Excel）、维护、阅卷自动补录、成绩汇总导出。
 * 考生表与阅卷记录（grade_sheet）通过考号关联。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StudentService {

    private final StudentMapper studentMapper;
    private final GradeSheetMapper gradeSheetMapper;
    private final PaperItemMapper itemMapper;
    private final PaperMapper paperMapper;
    private final ObjectMapper json = new ObjectMapper();

    /** 考生列表：keyword 模糊匹配考号/姓名，className 精确过滤 */
    private List<Student> listStudents(String keyword, String className) {
        LambdaQueryWrapper<Student> w = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            String k = keyword.trim();
            w.and(x -> x.like(Student::getStudentNo, k).or().like(Student::getName, k));
        }
        if (className != null && !className.isBlank()) {
            w.eq(Student::getClassName, className.trim());
        }
        w.orderByAsc(Student::getClassName).orderByAsc(Student::getStudentNo);
        return studentMapper.selectList(w);
    }

    /**
     * 考生列表（含考试记录）：每个考生附加 exams = 参加过的试卷及错题号，
     * 供前端「参加试卷 / 错题号」列显示与跳转链接。
     *
     * @param paperId 考试场次（试卷）过滤：非空时只返回参加过该试卷考试的考生
     */
    public List<Map<String, Object>> list(String keyword, String className, Long paperId) {
        List<Student> students = listStudents(keyword, className);
        if (paperId != null) {
            // 只保留在该场次（试卷）有阅卷记录的考生
            List<GradeSheet> examSheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                    .eq(GradeSheet::getPaperId, paperId)
                    .select(GradeSheet::getStudentNo));
            Set<String> attended = new HashSet<>();
            for (GradeSheet gs : examSheets) {
                if (gs.getStudentNo() != null) {
                    attended.add(gs.getStudentNo());
                }
            }
            students = students.stream().filter(s -> attended.contains(s.getStudentNo())).toList();
        }
        if (students.isEmpty()) {
            return List.of();
        }
        // 该批考号的所有阅卷记录（未删除），按考号分组；仅取列表所需字段
        List<String> nos = students.stream().map(Student::getStudentNo).distinct().toList();
        List<GradeSheet> sheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                .in(GradeSheet::getStudentNo, nos)
                .eq(paperId != null, GradeSheet::getPaperId, paperId)
                .select(GradeSheet::getId, GradeSheet::getPaperId, GradeSheet::getStudentNo,
                        GradeSheet::getTotalScore, GradeSheet::getFullScore, GradeSheet::getDetailJson)
                .orderByAsc(GradeSheet::getId));
        // 涉及试卷的标题与卷内题号映射
        Set<Long> paperIds = new LinkedHashSet<>();
        for (GradeSheet gs : sheets) {
            if (gs.getPaperId() != null) {
                paperIds.add(gs.getPaperId());
            }
        }
        Map<Long, Paper> paperMap = new HashMap<>();
        if (!paperIds.isEmpty()) {
            for (Paper p : paperMapper.selectList(new LambdaQueryWrapper<Paper>()
                    .in(Paper::getId, paperIds)
                    .select(Paper::getId, Paper::getTitle))) {
                paperMap.put(p.getId(), p);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, List<GradeSheet>> byNo = new LinkedHashMap<>();
        Map<Long, PaperItemIndex> itemIndexCache = new HashMap<>();
        for (GradeSheet gs : sheets) {
            if (gs.getStudentNo() != null) {
                byNo.computeIfAbsent(gs.getStudentNo(), k -> new ArrayList<>()).add(gs);
            }
        }
        for (Student s : students) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.getId());
            m.put("studentNo", s.getStudentNo());
            m.put("name", s.getName());
            m.put("className", s.getClassName());
            m.put("grade", s.getGrade());
            m.put("gender", s.getGender());
            m.put("createTime", s.getCreateTime());
            List<Map<String, Object>> exams = new ArrayList<>();
            for (GradeSheet gs : byNo.getOrDefault(s.getStudentNo(), List.of())) {
                // 按考试场次筛选时，参加试卷/成绩/错题号列只展示该场次的记录
                if (paperId != null && !paperId.equals(gs.getPaperId())) {
                    continue;
                }
                // 试卷已删除（逻辑删除）的记录不再作为「参加试卷」展示
                if (gs.getPaperId() == null || !paperMap.containsKey(gs.getPaperId())) {
                    continue;
                }
                Paper p = paperMap.get(gs.getPaperId());
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("paperId", gs.getPaperId());
                e.put("paperTitle", p == null ? "试卷 " + gs.getPaperId() : p.getTitle());
                e.put("gradeId", gs.getId());
                e.put("totalScore", gs.getTotalScore());
                e.put("fullScore", gs.getFullScore());
                e.put("wrongQnos", wrongQnos(gs, itemIndexCache));
                exams.add(e);
            }
            m.put("exams", exams);
            out.add(m);
        }
        return out;
    }

    /**
     * 按考生分组收集错题（供导出错题重测卷）：复用 list() 的筛选与错题号计算，
     * 只收集有错题的考生，每位考生一份独立题单，不含答案，供重新测试。
     *
     * @param studentIds 指定考生 id 列表：非空时只导出这些考生（仍叠加当前场次/班级/关键字筛选）
     */
    public List<PaperExportService.WrongGroup> wrongGroupsForExport(Long paperId, String className, String keyword,
                                                                   List<Long> studentIds) {
        List<Map<String, Object>> rows = list(keyword, className, paperId);
        if (studentIds != null && !studentIds.isEmpty()) {
            Set<String> wanted = studentIds.stream().map(String::valueOf).collect(Collectors.toSet());
            rows = rows.stream().filter(r -> wanted.contains(String.valueOf(r.get("id")))).toList();
        }
        List<PaperExportService.WrongGroup> groups = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            List<PaperExportService.WrongItem> items = new ArrayList<>();
            Object examsObj = row.get("exams");
            if (examsObj instanceof List<?> examList) {
                for (Object exObj : examList) {
                    Map<?, ?> ex = (Map<?, ?>) exObj;
                    Object pt = ex.get("paperTitle");
                    String paperTitle = pt == null ? "" : String.valueOf(pt);
                    Object wq = ex.get("wrongQnos");
                    if (!(wq instanceof List<?> wrongList)) {
                        continue;
                    }
                    for (Object qObj : wrongList) {
                        Map<?, ?> q = (Map<?, ?>) qObj;
                        Object qid = q.get("questionId");
                        if (qid == null) {
                            continue;
                        }
                        Long questionId = Long.valueOf(String.valueOf(qid));
                        Object pid = q.get("paperItemId");
                        Long paperItemId = pid == null ? null : Long.valueOf(String.valueOf(pid));
                        Object qno = q.get("qno");
                        Object sec = q.get("sectionName");
                        items.add(new PaperExportService.WrongItem(
                                paperTitle, qno == null ? "" : String.valueOf(qno),
                                sec == null ? "" : String.valueOf(sec),
                                questionId, paperItemId));
                    }
                }
            }
            if (items.isEmpty()) {
                continue;
            }
            Object no = row.get("studentNo"), nm = row.get("name"), cls = row.get("className");
            groups.add(new PaperExportService.WrongGroup(
                    no == null ? "" : String.valueOf(no),
                    nm == null ? "" : String.valueOf(nm),
                    cls == null ? "" : String.valueOf(cls),
                    items));
        }
        if (groups.isEmpty()) {
            throw new BizException("没有可导出的错题，请先完成阅卷并确认错题号");
        }
        return groups;
    }

    /** 清理阅卷记录中试卷已删除的场次（逻辑删除成绩快照，避免考生管理显示失效试卷） */
    @Transactional(rollbackFor = Exception.class)
    public int cleanupMissingPapers() {
        List<Paper> papers = paperMapper.selectList(null);
        Set<Long> ids = papers == null ? Set.of()
                : papers.stream().map(Paper::getId).filter(Objects::nonNull).collect(Collectors.toSet());
        LambdaQueryWrapper<GradeSheet> w = new LambdaQueryWrapper<GradeSheet>()
                .isNotNull(GradeSheet::getPaperId);
        if (!ids.isEmpty()) {
            w.notIn(GradeSheet::getPaperId, ids);
        }
        return gradeSheetMapper.delete(w);
    }

    /** 单张试卷的题号映射缓存，避免每条阅卷记录重复查 paper_item */
    private static final class PaperItemIndex {
        final Map<Long, String> noByItem = new HashMap<>();
        final Map<Long, PaperItem> itemById = new HashMap<>();
    }

    private PaperItemIndex loadItemIndex(Long paperId) {
        PaperItemIndex idx = new PaperItemIndex();
        if (paperId == null) {
            return idx;
        }
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        int prevSec = -1;
        int no = 0;
        for (PaperItem it : items) {
            if (it.getSectionNo() != prevSec) {
                prevSec = it.getSectionNo();
                no = 1;
            }
            idx.noByItem.put(it.getId(), String.valueOf(no));
            idx.itemById.put(it.getId(), it);
            no++;
        }
        return idx;
    }

    /** 一条阅卷记录的错题列表：卷内题号 + 题目ID（供前端直接预览题目） */
    private List<Map<String, Object>> wrongQnos(GradeSheet gs, Map<Long, PaperItemIndex> itemIndexCache) {
        if (gs.getDetailJson() == null || gs.getDetailJson().isBlank() || gs.getPaperId() == null) {
            return List.of();
        }
        PaperItemIndex idx = itemIndexCache.computeIfAbsent(gs.getPaperId(), this::loadItemIndex);
        Map<Long, String> itemNo = idx.noByItem;
        Map<Long, PaperItem> itemMap = idx.itemById;
        List<Map<String, Object>> wrong = new ArrayList<>();
        try {
            List<Map<String, Object>> details = json.readValue(gs.getDetailJson(),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            for (Map<String, Object> d : details) {
                Object idv = d.get("paperItemId");
                if (idv == null) {
                    continue;
                }
                BigDecimal got = toBd(d.get("gotScore"));
                // detailJson 内 score 为该卷分值，直接用，查不到再回退 paper_item
                BigDecimal full = toBd(d.get("score"));
                if (got != null && full != null && got.compareTo(full) < 0) {
                    Long itemId = Long.valueOf(String.valueOf(idv));
                    PaperItem pi = itemMap.get(itemId);
                    Map<String, Object> w = new LinkedHashMap<>();
                    w.put("qno", itemNo.getOrDefault(itemId, String.valueOf(itemId)));
                    w.put("sectionNo", pi == null ? null : pi.getSectionNo());
                    w.put("sectionName", pi == null ? "" : pi.getSectionName());
                    w.put("sortNo", pi == null ? 0 : pi.getSortNo());
                    w.put("questionId", d.get("questionId"));
                    w.put("paperItemId", itemId);
                    w.put("gradeId", gs.getId());
                    w.put("paperId", gs.getPaperId());
                    wrong.add(w);
                }
            }
        } catch (Exception e) {
            log.warn("解析错题明细失败 gradeId={}: {}", gs.getId(), e.getMessage());
        }
        wrong.sort((a, b) -> {
            int sa = a.get("sectionNo") == null ? Integer.MAX_VALUE : ((Number) a.get("sectionNo")).intValue();
            int sb = b.get("sectionNo") == null ? Integer.MAX_VALUE : ((Number) b.get("sectionNo")).intValue();
            int c = Integer.compare(sa, sb);
            if (c != 0) return c;
            int xa = a.get("sortNo") == null ? 0 : ((Number) a.get("sortNo")).intValue();
            int xb = b.get("sortNo") == null ? 0 : ((Number) b.get("sortNo")).intValue();
            return Integer.compare(xa, xb);
        });
        return wrong;
    }

    /** 新增考生；考号已存在时更新原记录 */
    @Transactional(rollbackFor = Exception.class)
    public Student add(String studentNo, String name, String className, String grade,
                       String gender) {
        String no = trimToNull(studentNo);
        if (no == null) {
            throw new BizException("考号不能为空");
        }
        Student s = findByNo(no);
        if (s == null) {
            s = new Student();
            s.setStudentNo(no);
        }
        apply(s, name, className, grade, gender);
        if (s.getId() == null) {
            studentMapper.insert(s);
        } else {
            studentMapper.updateById(s);
        }
        return s;
    }

    /** 修改考生信息（考号改动时校验唯一） */
    @Transactional(rollbackFor = Exception.class)
    public Student update(Long id, String studentNo, String name, String className, String grade,
                          String gender) {
        Student s = studentMapper.selectById(id);
        if (s == null) {
            throw new BizException("考生不存在");
        }
        String no = trimToNull(studentNo);
        if (no != null) {
            Student dup = findByNo(no);
            if (dup != null && !dup.getId().equals(id)) {
                throw new BizException("考号 " + no + " 已被考生「" + dup.getName() + "」使用");
            }
            s.setStudentNo(no);
        }
        apply(s, name, className, grade, gender);
        studentMapper.updateById(s);
        return s;
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {
        studentMapper.deleteById(id);
    }

    /** 批量删除考生（物理删除，与单个删除一致；不级联删除其阅卷成绩记录） */
    @Transactional(rollbackFor = Exception.class)
    public int batchDelete(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BizException("请先勾选要删除的考生");
        }
        List<Long> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            throw new BizException("请先勾选要删除的考生");
        }
        int n = studentMapper.deleteByIds(distinct);
        log.info("批量删除考生: 请求 {} 人，实际删除 {} 人，ids={}", distinct.size(), n, distinct);
        return n;
    }

    /**
     * 考生导入模板（Excel）：表头 + 示例行，另附「填写说明」页。
     * 列顺序与 importExcel 一致：考号、姓名、班级（可选）、年级（可选）。
     */
    public byte[] importTemplate() {
        try (Workbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("考生名单");
            CellStyle bold = wb.createCellStyle();
            Font f = wb.createFont();
            f.setBold(true);
            bold.setFont(f);
            String[] headers = {"考号", "姓名", "班级", "年级", "性别"};
            Row head = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) {
                Cell c = head.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(bold);
                sheet.setColumnWidth(i, i == 0 ? 4800 : 5200);
            }
            // 示例行：导入前请删除（界面上也提示）
            CellStyle gray = wb.createCellStyle();
            gray.setFillForegroundColor(org.apache.poi.ss.usermodel.IndexedColors.GREY_25_PERCENT.getIndex());
            gray.setFillPattern(org.apache.poi.ss.usermodel.FillPatternType.SOLID_FOREGROUND);
            Row sample = sheet.createRow(1);
            String[] sampleData = {"20260001", "张三（示例，导入前请删除本行）", "五（1）班", "六年级", "男"};
            for (int i = 0; i < sampleData.length; i++) {
                Cell c = sample.createCell(i);
                c.setCellValue(sampleData[i]);
                c.setCellStyle(gray);
            }
            // 填写说明页
            Sheet help = wb.createSheet("填写说明");
            help.setColumnWidth(0, 11000);
            String[] tips = {
                "1. 请在本页之后的「考生名单」页填写，第一行表头（考号/姓名/班级/年级/性别）不要改动或删除；",
                "2. 考号必填，且须与答题卡上涂写/书写的考号一致；已有考号会被覆盖更新；",
                "3. 姓名、班级为阅卷核对考生库的依据，建议填写完整；年级、性别选填；",
                "4. 灰色示例行仅作参考，导入前请整行删除；",
                "5. 性别填「男」或「女」，用于成绩阶梯图人物卡；",
                "6. 系统按考号匹配：考号已存在的考生只更新姓名/班级/年级/性别，不重复新增。"
            };
            for (int i = 0; i < tips.length; i++) {
                help.createRow(i).createCell(0).setCellValue(tips[i]);
            }
            wb.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("生成考生导入模板失败", e);
            throw new BizException("生成模板失败: " + e.getMessage());
        }
    }

    /**
     * Excel 名单导入。列顺序：考号、姓名、班级（可选）、年级（可选）；首行表头自动跳过。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> importExcel(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BizException("请选择要导入的 Excel 文件");
        }
        int inserted = 0;
        int updated = 0;
        int skipped = 0;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(file.getBytes()))) {
            Sheet sheet = wb.getSheetAt(0);
            for (int i = sheet.getFirstRowNum(); i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null) {
                    continue;
                }
                String no = str(row.getCell(0));
                String name = str(row.getCell(1));
                String cls = str(row.getCell(2));
                String grade = str(row.getCell(3));
                String gender = str(row.getCell(4));
                // 表头行（含"考号/学号"字样）或无考号的行跳过
                if (no == null || no.contains("考号") || no.contains("学号")) {
                    skipped++;
                    continue;
                }
                Student exist = findByNo(no);
                if (exist == null) {
                    Student s = new Student();
                    s.setStudentNo(no);
                    s.setName(name == null ? "待确认" : name);
                    s.setClassName(cls);
                    s.setGrade(grade);
                    s.setGender(gender);
                    studentMapper.insert(s);
                    inserted++;
                } else {
                    apply(exist, name, cls, grade, gender);
                    studentMapper.updateById(exist);
                    updated++;
                }
            }
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.error("考生名单导入失败", e);
            throw new BizException("导入失败: " + e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("inserted", inserted);
        out.put("updated", updated);
        out.put("skipped", skipped);
        return out;
    }

    /**
     * 阅卷自动补录：阅卷保存成绩后按考号登记考生。
     * 已登记的只补缺失/占位信息；未识别的考号跳过；失败不影响阅卷主流程。
     */
    @Transactional(rollbackFor = Exception.class)
    public void upsertFromGrading(String studentNo, String studentName, String className) {
        String no = trimToNull(studentNo);
        if (no == null || "未识别".equals(no)) {
            return;
        }
        try {
            Student s = findByNo(no);
            if (s == null) {
                s = new Student();
                s.setStudentNo(no);
                s.setName(studentName == null || studentName.isBlank() ? "待确认" : studentName.trim());
                s.setClassName(trimToNull(className));
                studentMapper.insert(s);
            } else {
                boolean changed = false;
                if ((s.getName() == null || s.getName().isBlank() || "待确认".equals(s.getName()))
                        && studentName != null && !studentName.isBlank()
                        && !"待确认".equals(studentName.trim())) {
                    s.setName(studentName.trim());
                    changed = true;
                }
                if ((s.getClassName() == null || s.getClassName().isBlank()) && trimToNull(className) != null) {
                    s.setClassName(className.trim());
                    changed = true;
                }
                if (changed) {
                    studentMapper.updateById(s);
                }
            }
        } catch (Exception e) {
            log.warn("考生自动补录失败 no={}: {}", studentNo, e.getMessage());
        }
    }

    private void apply(Student s, String name, String className, String grade,
                       String gender) {
        if (name != null && !name.isBlank()) {
            s.setName(name.trim());
        }
        if (className != null && !className.isBlank()) {
            s.setClassName(className.trim());
        }
        if (grade != null && !grade.isBlank()) {
            s.setGrade(grade.trim());
        }
        if (gender != null && !gender.isBlank()) {
            s.setGender(gender.trim());
        }
        if (s.getName() == null || s.getName().isBlank()) {
            s.setName("待确认");
        }
    }

    private Student findByNo(String no) {
        List<Student> l = studentMapper.selectList(new LambdaQueryWrapper<Student>()
                .eq(Student::getStudentNo, no));
        return l.isEmpty() ? null : l.get(0);
    }

    /** 阅卷核对：按考号精确匹配考生库；未登记返回 null */
    public Student matchByNo(String studentNo) {
        String no = trimToNull(studentNo);
        return no == null ? null : findByNo(no);
    }

    /**
     * 阅卷记录考号修正辅助：按考号查询考生，并同时返回考生库中紧排在后的下一个考生
     * （按考号升序），供老师连续登记多张答题卡时快速核对下一张的考号。
     */
    public Map<String, Object> lookup(String studentNo) {
        String no = trimToNull(studentNo);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("match", no == null ? null : findByNo(no));
        List<Student> next = no == null ? List.of() : studentMapper.selectList(new LambdaQueryWrapper<Student>()
                .gt(Student::getStudentNo, no)
                .orderByAsc(Student::getStudentNo)
                .last("LIMIT 1"));
        m.put("next", next.isEmpty() ? null : next.get(0));
        return m;
    }

    /** 阅卷核对：按姓名精确匹配；仅当库中唯一命中时返回（重名不猜，避免张冠李戴） */
    public Student matchByName(String name) {
        String n = trimToNull(name);
        if (n == null || "待确认".equals(n)) {
            return null;
        }
        List<Student> l = studentMapper.selectList(new LambdaQueryWrapper<Student>()
                .eq(Student::getName, n));
        return l.size() == 1 ? l.get(0) : null;
    }

    private static String str(Cell cell) {
        if (cell == null) {
            return null;
        }
        try {
            String s = switch (cell.getCellType()) {
                case STRING -> cell.getStringCellValue();
                case NUMERIC -> {
                    double d = cell.getNumericCellValue();
                    yield d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
                }
                case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
                case FORMULA -> cell.getCellFormula();
                default -> null;
            };
            if (s == null) {
                return null;
            }
            s = s.trim();
            return s.isEmpty() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private static String trimToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    /**
     * 考生成绩汇总表（Excel）：考生表关联阅卷表，每行一条阅卷记录，
     * 列 = 考号、姓名、班级、试卷、总分、卷面满分、错题（得分低于满分的卷内题号列表）。
     */
    public byte[] exportGrades(Long paperId, String className) {
        List<GradeSheet> sheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                .eq(paperId != null, GradeSheet::getPaperId, paperId)
                .orderByAsc(GradeSheet::getPaperId)
                .orderByAsc(GradeSheet::getId));
        if (sheets.isEmpty()) {
            throw new BizException("没有阅卷记录，请先完成阅卷");
        }
        // 卷内题号映射（错题列显示卷内题号）与题满分
        Map<Long, String> itemNo = new HashMap<>();
        Map<Long, BigDecimal> itemScore = new HashMap<>();
        Set<Long> paperIds = new LinkedHashSet<>();
        Map<Long, Paper> paperMap = new HashMap<>();
        for (GradeSheet gs : sheets) {
            paperIds.add(gs.getPaperId());
        }
        for (Long pid : paperIds) {
            Paper p = paperMapper.selectById(pid);
            if (p != null) {
                paperMap.put(pid, p);
            }
            List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                    .eq(PaperItem::getPaperId, pid)
                    .orderByAsc(PaperItem::getSectionNo)
                    .orderByAsc(PaperItem::getSortNo));
            int prevSec = -1;
            int no = 0;
            for (PaperItem it : items) {
                if (it.getSectionNo() != prevSec) {
                    prevSec = it.getSectionNo();
                    no = 1;
                }
                itemNo.put(it.getId(), String.valueOf(no));
                itemScore.put(it.getId(), it.getScore());
                no++;
            }
        }
        // 考生名单（按考号补全姓名/班级；未登记考生直接用阅卷识别信息）
        Map<String, Student> stuMap = new LinkedHashMap<>();
        for (Student s : studentMapper.selectList(null)) {
            stuMap.put(s.getStudentNo(), s);
        }

        try (Workbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("考生成绩汇总");
            String[] headers = {"考号", "姓名", "班级", "性别", "试卷", "总分", "卷面满分", "错题(卷内题号)"};
            CellStyle bold = wb.createCellStyle();
            Font f = wb.createFont();
            f.setBold(true);
            bold.setFont(f);
            Row head = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) {
                Cell c = head.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(bold);
                sheet.setColumnWidth(i, i == 7 ? 9000 : 5000);
            }
            int row = 1;
            for (GradeSheet gs : sheets) {
                Student stu = stuMap.get(gs.getStudentNo());
                String name = stu != null ? stu.getName() : gs.getStudentName();
                String cls = stu != null && stu.getClassName() != null ? stu.getClassName() : gs.getClassName();
                // 空白考号跳过（未识别且未补录的记录无法关联考生）
                if (gs.getStudentNo() == null || gs.getStudentNo().isBlank() || "未识别".equals(gs.getStudentNo())) {
                    continue;
                }
                Paper p = paperMap.get(gs.getPaperId());
                Row r = sheet.createRow(row++);
                String paperTitle = p == null ? String.valueOf(gs.getPaperId()) : p.getTitle();
                r.createCell(0).setCellValue(gs.getStudentNo());
                r.createCell(1).setCellValue(name == null ? "" : name);
                r.createCell(2).setCellValue(cls == null ? "" : cls);
                r.createCell(3).setCellValue(stu == null || stu.getGender() == null ? "" : stu.getGender());
                r.createCell(4).setCellValue(paperTitle);
                r.createCell(5).setCellValue(gs.getTotalScore() == null ? "" : gs.getTotalScore().toPlainString());
                r.createCell(6).setCellValue(gs.getFullScore() == null ? "" : gs.getFullScore().toPlainString());
                r.createCell(7).setCellValue(wrongItems(gs, itemNo, itemScore));
            }
            wb.write(out);
            return out.toByteArray();
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.error("导出考生成绩汇总失败", e);
            throw new BizException("导出失败: " + e.getMessage());
        }
    }

    /** 解析逐题判分明细，返回得分低于满分的卷内题号（逗号分隔） */
    private String wrongItems(GradeSheet gs, Map<Long, String> itemNo, Map<Long, BigDecimal> itemScore) {
        if (gs.getDetailJson() == null || gs.getDetailJson().isBlank()) {
            return "";
        }
        List<String> wrong = new ArrayList<>();
        try {
            List<Map<String, Object>> details = json.readValue(gs.getDetailJson(),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            for (Map<String, Object> d : details) {
                Object idv = d.get("paperItemId");
                if (idv == null) {
                    continue;
                }
                Long itemId = Long.valueOf(String.valueOf(idv));
                BigDecimal got = toBd(d.get("gotScore"));
                BigDecimal full = itemScore.get(itemId);
                if (got == null) {
                    got = BigDecimal.ZERO;
                }
                if (full != null && got.compareTo(full) < 0) {
                    wrong.add(itemNo.getOrDefault(itemId, String.valueOf(itemId)));
                }
            }
        } catch (Exception e) {
            log.warn("解析逐题明细失败 gradeId={}: {}", gs.getId(), e.getMessage());
        }
        return String.join("、", wrong);
    }

    private static BigDecimal toBd(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(o));
        } catch (Exception e) {
            return null;
        }
    }
}
