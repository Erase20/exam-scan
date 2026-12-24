package com.examscan.modules.student.controller;

import com.examscan.common.R;
import com.examscan.modules.paper.service.PaperExportService;
import com.examscan.modules.student.entity.Student;
import com.examscan.modules.student.service.StudentService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 考生管理：名单（Excel 导入 / 手动维护）+ 成绩汇总导出（考生表关联阅卷表）。
 */
@RestController
@RequestMapping("/api/student")
@RequiredArgsConstructor
public class StudentController {

    private final StudentService service;
    private final PaperExportService paperExportService;

    /** 考生列表（含参加试卷与错题号，供前端链接跳转）；paperId=按考试场次（试卷）筛选 */
    @GetMapping("/list")
    public R<List<Map<String, Object>>> list(@RequestParam(required = false) String keyword,
                                             @RequestParam(required = false) String className,
                                             @RequestParam(required = false) Long paperId) {
        return R.ok(service.list(keyword, className, paperId));
    }

    /** 清理阅卷记录中试卷已被删除的场次，返回清理条数 */
    @PostMapping("/cleanup-missing-papers")
    public R<Integer> cleanupMissingPapers() {
        return R.ok(service.cleanupMissingPapers());
    }

    /** 按考号查询考生（match），并返回考生库中紧排在后的下一个考生（next），考号修正联动用 */
    @GetMapping("/lookup/{no}")
    public R<Map<String, Object>> lookup(@PathVariable String no) {
        return R.ok(service.lookup(no));
    }

    @PostMapping
    public R<Student> add(@RequestBody Map<String, String> body) {
        return R.ok(service.add(body.get("studentNo"), body.get("name"),
                body.get("className"), body.get("grade"), body.get("gender")));
    }

    @PostMapping("/{id}")
    public R<Student> update(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return R.ok(service.update(id, body.get("studentNo"), body.get("name"),
                body.get("className"), body.get("grade"), body.get("gender")));
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return R.ok();
    }

    /** 批量删除考生 */
    @PostMapping("/batch-delete")
    public R<Integer> batchDelete(@RequestBody List<Long> ids) {
        return R.ok(service.batchDelete(ids));
    }

    /** Excel 名单导入（列：考号、姓名、班级、年级，首行表头自动跳过） */
    @PostMapping(value = "/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<Map<String, Object>> importExcel(@RequestPart("file") MultipartFile file) {
        return R.ok(service.importExcel(file));
    }

    /** 考生成绩汇总表导出（考号/姓名/班级/试卷/总分/满分/错题；paperId、className 可选过滤） */
    @GetMapping("/export/grades")
    public ResponseEntity<?> exportGrades(@RequestParam(required = false) Long paperId,
                                          @RequestParam(required = false) String className) {
        try {
            byte[] bytes = service.exportGrades(paperId, className);
            String fn = URLEncoder.encode("考生成绩汇总表.xlsx", StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + fn)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(bytes);
        } catch (Exception e) {
            return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                    .body(R.fail("导出失败: " + e.getMessage()));
        }
    }

    /** 错题重测卷导出（Word，按考生分组，不含答案；paperId/className/keyword/studentIds 可选过滤） */
    @GetMapping("/export/wrong-docx")
    public ResponseEntity<?> exportWrongDocx(@RequestParam(required = false) Long paperId,
                                             @RequestParam(required = false) String className,
                                             @RequestParam(required = false) String keyword,
                                             @RequestParam(required = false) List<Long> studentIds) {
        try {
            byte[] bytes = paperExportService.exportWrongDocx(
                    service.wrongGroupsForExport(paperId, className, keyword, studentIds));
            String fn = URLEncoder.encode("错题重测卷（按考生分组）.docx", StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + fn)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(bytes);
        } catch (Exception e) {
            return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                    .body(R.fail("导出失败: " + e.getMessage()));
        }
    }

    /** 考生导入模板下载（表头 + 示例行 + 填写说明页） */
    @GetMapping("/import-template")
    public ResponseEntity<?> importTemplate() {
        try {
            byte[] bytes = service.importTemplate();
            String fn = URLEncoder.encode("考生导入模板.xlsx", StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + fn)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(bytes);
        } catch (Exception e) {
            return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                    .body(R.fail("生成模板失败: " + e.getMessage()));
        }
    }
}
