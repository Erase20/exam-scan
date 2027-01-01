package com.examscan.modules.answer.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.examscan.common.R;
import com.examscan.modules.answer.dto.AnswerSetRequest;
import com.examscan.modules.answer.dto.CustomSheetRequest;
import com.examscan.modules.answer.entity.AnswerSheet;
import com.examscan.modules.answer.service.AnswerSheetService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/answer-sheet")
@RequiredArgsConstructor
public class AnswerSheetController {

    private final AnswerSheetService service;

    /** 依据试卷生成答题卡 */
    @PostMapping("/generate")
    public R<AnswerSheet> generate(@RequestParam Long paperId,
                                   @RequestParam(required = false) String title) {
        return R.ok(service.generate(paperId, title));
    }

    /** 新建自定义答题卡（A4，自定义大题/小题/分值/大小/页数） */
    @PostMapping("/custom")
    public R<AnswerSheet> createCustom(@RequestBody CustomSheetRequest req) {
        return R.ok(service.createCustom(req));
    }

    /** 编辑自定义答题卡配置 */
    @PutMapping("/{id}/custom")
    public R<AnswerSheet> updateCustom(@PathVariable Long id, @RequestBody CustomSheetRequest req) {
        return R.ok(service.updateCustom(id, req));
    }

    /** 上传自定义答题卡的原卷试卷图片（返回 token，供框选区域与保存切图） */
    @PostMapping(value = "/paper-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<Map<String, Object>> uploadPaperImage(@RequestParam("file") MultipartFile file) {
        return R.ok(service.uploadPaperImage(file));
    }

    /** 查看已上传的原卷试卷图片（自定义答题卡编辑弹窗框选区域时显示） */
    @GetMapping("/paper-image/{token}")
    public ResponseEntity<byte[]> paperImage(@PathVariable String token) {
        byte[] b = service.loadPaperImage(token);
        return b == null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(b);
    }

    /** 自定义答题卡保存的原卷区域切图（按隐藏试卷 ID + 大题序号），供阅卷分析时展示原题 */
    @GetMapping("/paper-region/{paperId}/{sectionNo}")
    public ResponseEntity<byte[]> paperRegion(@PathVariable Long paperId, @PathVariable int sectionNo) {
        byte[] b = service.loadPaperRegion(paperId, sectionNo);
        return b == null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(b);
    }

    /** 自定义答题卡保存的逐小题原卷区域切图（隐藏试卷 ID + 大题序号 + 大题内小题序号） */
    @GetMapping("/paper-region/{paperId}/{sectionNo}/{sortNo}")
    public ResponseEntity<byte[]> paperItemRegion(@PathVariable Long paperId,
                                                  @PathVariable int sectionNo,
                                                  @PathVariable int sortNo) {
        byte[] b = service.loadPaperItemRegion(paperId, sectionNo, sortNo);
        return b == null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(b);
    }

    /** 读取自定义答题卡配置，供编辑弹窗回填 */
    @GetMapping("/{id}/custom")
    public R<Map<String, Object>> customConfig(@PathVariable Long id) {
        return R.ok(service.customConfig(id));
    }

    /** 按最新规则重新排版已有答题卡（保留标题与标准答案） */
    @PostMapping("/{id}/regenerate")
    public R<AnswerSheet> regenerate(@PathVariable Long id) {
        return R.ok(service.regenerate(id));
    }

    /** 已生成答题卡的试卷 ID（移动端轻量查询，不返回 layoutJson） */
    @GetMapping("/paper-ids")
    public R<List<Long>> paperIds() {
        return R.ok(service.paperIds());
    }

    /** 某试卷最新答题卡页数（移动端轻量查询，不返回 layoutJson） */
    @GetMapping("/page-count")
    public R<Integer> pageCount(@RequestParam Long paperId) {
        return R.ok(service.pageCountOfPaper(paperId));
    }

    @GetMapping("/list")
    public R<Page<AnswerSheet>> list(@RequestParam(defaultValue = "1") int page,
                                     @RequestParam(defaultValue = "10") int size,
                                     @RequestParam(required = false) String title,
                                     @RequestParam(required = false) Long paperId,
                                     @RequestParam(required = false) String startTime,
                                     @RequestParam(required = false) String endTime) {
        return R.ok(service.list(page, size, title, paperId, startTime, endTime));
    }

    @GetMapping("/{id}")
    public R<AnswerSheet> get(@PathVariable Long id) {
        return R.ok(service.get(id));
    }

    /** 预览图（PNG），可直接打印 */
    @GetMapping("/{id}/image")
    public ResponseEntity<byte[]> image(@PathVariable Long id,
                                        @RequestParam(defaultValue = "1") int scale) {
        AnswerSheet s = service.get(id);
        BufferedImage img = service.renderPreview(s, Math.max(1, scale));
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", out);
            String fn = URLEncoder.encode(s.getTitle() + ".png", StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + fn)
                    .contentType(MediaType.IMAGE_PNG)
                    .body(out.toByteArray());
        } catch (Exception e) {
            return ResponseEntity.internalServerError().build();
        }
    }

    /** 按 A4 分页的多页 PDF，每页答题卡对应一张 A4，直接打印不串页 */
    @GetMapping("/{id}/pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable Long id) {
        AnswerSheet s = service.get(id);
        byte[] data = service.renderPdf(s);
        try {
            String fn = URLEncoder.encode(s.getTitle() + ".pdf", StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + fn)
                    .contentType(MediaType.APPLICATION_PDF)
                    .body(data);
        } catch (Exception e) {
            return ResponseEntity.internalServerError().build();
        }
    }

    /** 单页 PNG（0 起），供浏览器按 A4 逐页打印 */
    @GetMapping("/{id}/page/{pageIndex}/image")
    public ResponseEntity<byte[]> pageImage(@PathVariable Long id,
                                            @PathVariable int pageIndex,
                                            @RequestParam(defaultValue = "1") int scale) {
        AnswerSheet s = service.get(id);
        BufferedImage img = service.renderPage(s, pageIndex, Math.max(1, scale));
        if (img == null) {
            return ResponseEntity.notFound().build();
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", out);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_PNG)
                    .body(out.toByteArray());
        } catch (Exception e) {
            return ResponseEntity.internalServerError().build();
        }
    }

    /** 答案清单：按卷内顺序返回题目与题库当前答案 */
    @GetMapping("/{id}/answers")
    public R<Map<String, Object>> answers(@PathVariable Long id) {
        return R.ok(service.answerList(id));
    }

    /** 快速保存标准答案：写入题库，并同步答题卡布局快照 */
    @PostMapping("/{id}/answers")
    public R<Map<String, Object>> saveAnswers(@PathVariable Long id,
                                              @RequestBody AnswerSetRequest req) {
        return R.ok(service.saveAnswers(id, req));
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return R.ok();
    }

    /** 批量删除答题卡（逻辑删除） */
    @PostMapping("/batch-delete")
    public R<Integer> batchDelete(@RequestBody List<Long> ids) {
        return R.ok(service.batchDelete(ids));
    }

    /** 待删除答题卡关联的阅卷记录数（删除前警告用） */
    @PostMapping("/grade-count")
    public R<Integer> gradeCount(@RequestBody List<Long> ids) {
        return R.ok(service.countGrades(ids));
    }
}
