package com.examscan.modules.paper.controller;

import com.examscan.common.BizException;
import com.examscan.common.R;
import com.examscan.modules.paper.dto.AddQuestionsRequest;
import com.examscan.modules.paper.dto.CustomPaperRequest;
import com.examscan.modules.paper.dto.PaperConfig;
import com.examscan.modules.paper.entity.Paper;
import com.examscan.modules.paper.entity.PaperFolder;
import com.examscan.modules.paper.service.PaperExportService;
import com.examscan.modules.paper.service.PaperService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping("/api/paper")
@RequiredArgsConstructor
public class PaperController {

    private final PaperService paperService;
    private final PaperExportService exportService;

    /** 自动组卷 */
    @PostMapping("/auto-build")
    public R<Map<String, Object>> autoBuild(@RequestBody PaperConfig cfg) {
        return R.ok(paperService.autoBuild(cfg));
    }

    /** 自定义组卷：用户逐题勾选并设置分值 */
    @PostMapping("/custom-build")
    public R<Map<String, Object>> customBuild(@RequestBody CustomPaperRequest req) {
        return R.ok(paperService.customBuild(req));
    }

    /** 题库批量加入试卷（可加入已有试卷，也可直接新建试卷），重复题目自动跳过 */
    @PostMapping("/add-questions")
    public R<Map<String, Object>> addQuestions(@RequestBody AddQuestionsRequest req) {
        return R.ok(paperService.addQuestions(req));
    }

    @GetMapping("/list")
    public R<List<Paper>> list() {
        return R.ok(paperService.list());
    }

    // ---------------- 试卷文件夹（分类管理） ----------------

    /** 文件夹列表 */
    @GetMapping("/folders")
    public R<List<PaperFolder>> folders() {
        return R.ok(paperService.listFolders());
    }

    /** 新建文件夹 */
    @PostMapping("/folder")
    public R<PaperFolder> addFolder(@RequestBody Map<String, String> body) {
        return R.ok(paperService.addFolder(body.get("name")));
    }

    /** 删除文件夹（文件夹内试卷回到未分类） */
    @DeleteMapping("/folder/{id}")
    public R<Void> deleteFolder(@PathVariable Long id) {
        paperService.deleteFolder(id);
        return R.ok();
    }

    /** 批量归类试卷到文件夹（folderId 为空 = 移出文件夹） */
    @PostMapping("/assign-folder")
    public R<Void> assignFolder(@RequestBody Map<String, Object> body) {
        List<?> raw = (List<?>) body.get("paperIds");
        List<Long> ids = raw == null ? List.of()
                : raw.stream().filter(Objects::nonNull).map(x -> Long.valueOf(String.valueOf(x))).toList();
        Object fid = body.get("folderId");
        Long folderId = fid == null || String.valueOf(fid).isBlank() ? null : Long.valueOf(String.valueOf(fid));
        paperService.assignFolder(ids, folderId);
        return R.ok();
    }

    /** 合并两份试卷为新试卷（A 在前，B 大题号顺延） */
    @PostMapping("/merge")
    public R<Paper> merge(@RequestBody Map<String, Object> body) {
        return R.ok(paperService.mergePapers(
                Long.valueOf(String.valueOf(body.get("idA"))),
                Long.valueOf(String.valueOf(body.get("idB"))),
                (String) body.get("title")));
    }

    @GetMapping("/{id}")
    public R<Map<String, Object>> detail(@PathVariable Long id) {
        return R.ok(paperService.detail(id));
    }

    /** 修改试卷名称（导出 Word 的文件名会随之更新） */
    @PostMapping("/{id}/title")
    public R<Paper> rename(@PathVariable Long id, @RequestParam String title) {
        return R.ok(paperService.renamePaper(id, title));
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        paperService.deletePaper(id);
        return R.ok();
    }

    /** 批量删除试卷（连同试卷明细） */
    @PostMapping("/batch-delete")
    public R<Integer> batchDelete(@RequestBody List<Long> ids) {
        int n = 0;
        if (ids != null) {
            for (Long id : ids) {
                paperService.deletePaper(id);
                n++;
            }
        }
        return R.ok(n);
    }

    /** 统一所有试卷及答题卡的大题顺序（填空→判断→选择→解答→实验探究→作图→计算→其他） */
    @PostMapping("/sections/reorder")
    public R<Map<String, Object>> reorderAllSections() {
        return R.ok(paperService.reorderAllSections());
    }

    /** 调整单题分值 */
    @PostMapping("/item/{itemId}/score")
    public R<BigDecimal> updateScore(@PathVariable Long itemId,
                                     @RequestParam BigDecimal score) {
        paperService.updateItemScore(itemId, score);
        return R.ok(score);
    }

    @DeleteMapping("/item/{itemId}")
    public R<Void> removeItem(@PathVariable Long itemId) {
        paperService.removeItem(itemId);
        return R.ok();
    }

    /** 题目上下换位 */
    @PostMapping("/item/{itemId}/move")
    public R<Void> moveItem(@PathVariable Long itemId,
                            @RequestParam String direction) {
        paperService.moveItem(itemId, direction);
        return R.ok();
    }

    /** 同一大题内小题随机打乱（选择/判断组内同样打乱），大题顺序不变；答题卡自动重新排版 */
    @PostMapping("/{id}/shuffle")
    public R<Map<String, Object>> shuffle(@PathVariable Long id) {
        return R.ok(paperService.shuffleItems(id));
    }

    /** 在试卷末尾新增大题名称（可为空大题，仅本卷生效，不改题库） */
    @PostMapping("/{id}/section")
    public R<Map<String, Object>> addSection(@PathVariable Long id,
                                             @RequestBody Map<String, Object> body) {
        String name = body == null ? null : String.valueOf(body.get("sectionName") == null ? "" : body.get("sectionName"));
        String qType = body == null ? null : String.valueOf(body.get("qType") == null ? "" : body.get("qType"));
        return R.ok(paperService.addSection(id, name, qType));
    }

    /** 删除空的大题名称（该大题下还有小题时拒绝；仅本卷生效，不改题库） */
    @DeleteMapping("/{id}/section/{sectionNo}")
    public R<Map<String, Object>> deleteSection(@PathVariable Long id, @PathVariable Integer sectionNo) {
        return R.ok(paperService.deleteSection(id, sectionNo));
    }

    /** 把某道小题拖入目标大题（跨大题移动或大题内换位；仅本卷生效，不改题库题型） */
    @PostMapping("/{id}/move-item")
    public R<Map<String, Object>> moveItemToSection(@PathVariable Long id,
                                                    @RequestBody Map<String, Object> body) {
        Object rawId = body == null ? null : body.get("itemId");
        Long itemId = rawId == null ? null : Long.valueOf(String.valueOf(rawId));
        Object rawSec = body == null ? null : body.get("sectionNo");
        Integer sectionNo = rawSec == null ? null : Integer.valueOf(String.valueOf(rawSec));
        Object rawIdx = body == null ? null : body.get("index");
        Integer index = rawIdx == null || String.valueOf(rawIdx).isBlank()
                ? null : Integer.valueOf(String.valueOf(rawIdx));
        return R.ok(paperService.moveItemToSection(id, itemId, sectionNo, index));
    }

    /** 修改试卷中某个大题的题型/名称（仅本卷生效，不改题库题目） */
    @PostMapping("/{id}/section-type")
    public R<Map<String, Object>> updateSectionType(@PathVariable Long id,
                                                    @RequestBody Map<String, Object> body) {
        Integer sectionNo = body == null || body.get("sectionNo") == null
                ? null : Integer.valueOf(String.valueOf(body.get("sectionNo")));
        String qType = body == null ? null : String.valueOf(body.get("qType") == null ? "" : body.get("qType"));
        String sectionName = body == null ? null
                : (body.get("sectionName") == null ? null : String.valueOf(body.get("sectionName")));
        return R.ok(paperService.updateSectionType(id, sectionNo, qType, sectionName));
    }

    /** 前后调换大题位置：小题跟随，答题卡同步重排 */
    @PostMapping("/{id}/section-move")
    public R<Map<String, Object>> moveSection(@PathVariable Long id,
                                              @RequestBody Map<String, Object> body) {
        Integer sectionNo = body == null || body.get("sectionNo") == null
                ? null : Integer.valueOf(String.valueOf(body.get("sectionNo")));
        String direction = body == null ? null : String.valueOf(body.get("direction") == null ? "" : body.get("direction"));
        return R.ok(paperService.moveSection(id, sectionNo, direction));
    }

    /** 按课号排序：只重排各大题内部小题，大题顺序不变 */
    @PostMapping("/{id}/sort-by-course-no")
    public R<Map<String, Object>> sortByCourseNo(@PathVariable Long id) {
        return R.ok(paperService.sortByCourseNo(id));
    }

    /** 同大题内拖拽换位：按传入 paperItemId 顺序重排，大题不变 */
    @PostMapping("/{id}/reorder-items")
    public R<Map<String, Object>> reorderItems(@PathVariable Long id,
                                               @RequestBody Map<String, Object> body) {
        List<Long> ids = new ArrayList<>();
        Object raw = body == null ? null : body.get("itemIds");
        if (raw instanceof Iterable<?> it) {
            for (Object o : it) {
                if (o == null) continue;
                ids.add(o instanceof Number n ? n.longValue() : Long.valueOf(String.valueOf(o).trim()));
            }
        }
        return R.ok(paperService.reorderSectionItems(id, ids));
    }

    /** 导出试卷备份（ZIP：试卷结构 + 题目全文 + 题图），可重新导入生成新试卷 */
    @GetMapping("/{id}/export/backup")
    public ResponseEntity<?> exportBackup(@PathVariable Long id) {
        try {
            Map<String, Object> d = paperService.detail(id);
            Paper paper = (Paper) d.get("paper");
            byte[] bytes = paperService.exportBackup(id);
            String fn = URLEncoder.encode(paper.getTitle() + "_备份.zip",
                    StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + fn)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(bytes);
        } catch (Exception e) {
            return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                    .body(R.fail("导出备份失败: " + e.getMessage()));
        }
    }

    /** 导入试卷备份，生成一份新试卷（不覆盖原试卷） */
    @PostMapping("/import")
    public R<Map<String, Object>> importBackup(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) throw new BizException("请选择备份文件");
        try {
            return R.ok(paperService.importBackup(file.getBytes()));
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("导入备份失败: " + e.getMessage());
        }
    }

    /** 导出题号对照表（Excel）：卷内大题/题号 ↔ 题库 ID 映射，供打印后导入/扫描时对照 */
    @GetMapping("/{id}/export/numbering")
    public ResponseEntity<?> exportNumbering(@PathVariable Long id) {
        try {
            Map<String, Object> d = paperService.detail(id);
            Paper paper = (Paper) d.get("paper");
            byte[] bytes = exportService.exportNumbering(id);
            String fn = URLEncoder.encode(paper.getTitle() + "_题号对照表.xlsx",
                    StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + fn)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(bytes);
        } catch (Exception e) {
            return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                    .body(R.fail("导出失败: " + e.getMessage()));
        }
    }

    /** 向试卷追加题目 */
    @PostMapping("/{paperId}/item")
    public R<Void> addItem(@PathVariable Long paperId,
                           @RequestParam Long questionId,
                           @RequestParam(required = false) String qType,
                           @RequestParam(required = false) BigDecimal score) {
        paperService.addItem(paperId, questionId, qType, score);
        return R.ok();
    }

    /** 用题库里的另一道题替换试卷中已有的某题（保留原位置与分值） */
    @PostMapping("/item/{itemId}/replace")
    public R<Void> replaceItem(@PathVariable Long itemId,
                               @RequestParam Long questionId,
                               @RequestParam(required = false) BigDecimal score) {
        paperService.replaceItem(itemId, questionId, score);
        return R.ok();
    }

    /**
     * 导出 Word。
     *
     * @param answerMode 答案呈现：none（不含答案）/ inline（答案填在相应位置：填空逐空填入空位）/ separate（答案集中排在末页）
     * @param withAnswer 兼容旧参数：true 等价于 answerMode=separate
     */
    @GetMapping("/{id}/export")
    public ResponseEntity<?> export(@PathVariable Long id,
                                    @RequestParam(required = false) String answerMode,
                                    @RequestParam(defaultValue = "false") boolean withAnswer) {
        String mode = (answerMode == null || answerMode.isBlank())
                ? (withAnswer ? "separate" : "none") : answerMode;
        String tag = switch (mode) {
            case "inline" -> "_含答案";
            case "separate" -> "_含答案(答案页)";
            default -> "";
        };
        try {
            Map<String, Object> d = paperService.detail(id);
            Paper paper = (Paper) d.get("paper");
            byte[] bytes = exportService.exportDocx(id, mode);
            String fn = URLEncoder.encode(paper.getTitle() + tag + ".docx",
                    StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + fn)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(bytes);
        } catch (Exception e) {
            return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                    .body(R.fail("导出失败: " + e.getMessage()));
        }
    }
}
