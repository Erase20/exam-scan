package com.examscan.modules.grading.controller;

import com.examscan.common.R;
import com.examscan.modules.grading.entity.GradeSheet;
import com.examscan.modules.grading.service.GradeStatsService;
import com.examscan.modules.grading.service.GradeTaskService;
import com.examscan.modules.grading.service.GradingService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/grading")
@RequiredArgsConstructor
public class GradingController {

    private final GradingService service;
    private final GradeStatsService statsService;
    private final GradeTaskService taskService;

    /** 异步提交阅卷：上传即返回 taskId（不等待识别），后台串行处理，前端轮询 /task/{id} 取结果 */
    @PostMapping(value = "/grade-async", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<Map<String, Object>> gradeAsync(@RequestPart("file") MultipartFile file,
                                              @RequestParam Long paperId,
                                              @RequestParam(required = false) Long sheetId,
                                              @RequestParam(required = false) Long mergeInto,
                                              @RequestParam(required = false) Integer pageIndex,
                                              @RequestParam(required = false, defaultValue = "ocr") String mode) throws IOException {
        return R.ok(taskService.submit(file.getBytes(), paperId, sheetId, mergeInto, pageIndex, mode));
    }

    /** 查询异步阅卷任务状态 */
    @GetMapping("/task/{taskId}")
    public R<Map<String, Object>> taskStatus(@PathVariable String taskId) {
        return R.ok(taskService.status(taskId));
    }

    /** 异步任务列表 */
    @GetMapping("/tasks")
    public R<List<Map<String, Object>>> tasks() {
        return R.ok(taskService.list());
    }

    /** 队列内修改考生信息（排队中暂存，已完成则直接改库） */
    @PutMapping("/task/{taskId}/info")
    public R<Map<String, Object>> taskInfo(@PathVariable String taskId,
                                           @RequestBody Map<String, String> body) {
        return R.ok(taskService.updateInfo(taskId, body.get("studentNo"),
                body.get("studentName"), body.get("className")));
    }

    /** 队列内删除/取消答题卡（已完成则同时删除阅卷记录） */
    @DeleteMapping("/task/{taskId}")
    public R<Map<String, Object>> taskDelete(@PathVariable String taskId) {
        return R.ok(taskService.delete(taskId));
    }

    /** 确认结果后把已完成任务移出识别队列（保留阅卷记录） */
    @PostMapping("/task/{taskId}/ack")
    public R<Boolean> taskAck(@PathVariable String taskId) {
        return R.ok(taskService.ackDone(taskId));
    }

    /** 上传答题卡扫描件并自动阅卷 */
    @PostMapping(value = "/grade", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<Map<String, Object>> grade(@RequestPart("file") MultipartFile file,
                                        @RequestParam Long paperId,
                                        @RequestParam(required = false) Long sheetId,
                                        @RequestParam(required = false) Long mergeInto,
                                        @RequestParam(required = false) Integer pageIndex,
                                        @RequestParam(required = false, defaultValue = "ocr") String mode) throws IOException {
        return R.ok(service.grade(file.getBytes(), paperId, sheetId, mode, pageIndex, mergeInto));
    }

    @GetMapping("/list")
    public R<List<GradeSheet>> list(@RequestParam(required = false) Long paperId,
                                    @RequestParam(required = false) Long afterId) {
        return R.ok(service.list(paperId, afterId));
    }

    /**
     * 本场考试成绩统计：卷面总分 / 平均分 / 最高分 / 最低分 + 图表数据。
     * 以试卷界定场次，可再按班级、阅卷日期范围缩小范围。
     */
    @GetMapping("/stats")
    public R<Map<String, Object>> stats(@RequestParam(required = false) Long paperId,
                                        @RequestParam(required = false) String className,
                                        @RequestParam(required = false) String startDate,
                                        @RequestParam(required = false) String endDate) {
        return R.ok(statsService.stats(paperId, className, startDate, endDate));
    }

    @GetMapping("/{id}")
    public R<Map<String, Object>> detail(@PathVariable Long id,
                                         @RequestParam(defaultValue = "false") boolean withCellData) {
        return R.ok(service.detail(id, withCellData));
    }

    /** 人工复核主观题分数 */
    @PostMapping("/{id}/adjust")
    public R<GradeSheet> adjust(@PathVariable Long id,
                                @RequestBody List<Map<String, Object>> manualScores) {
        return R.ok(service.adjust(id, manualScores));
    }

    /** 调整单条记录的识别答案并重新判分（只更新提交的题目） */
    @PostMapping("/{id}/recheck")
    public R<GradeSheet> recheck(@PathVariable Long id,
                                 @RequestBody List<Map<String, Object>> items) {
        return R.ok(service.recheck(id, items));
    }

    /** 单题重识别涂卡：按已保存作答区截图重算涂点、答案与得分 */
    @PostMapping("/{id}/recheck-bubble/{paperItemId}")
    public R<Map<String, Object>> redetectBubble(@PathVariable Long id,
                                                 @PathVariable Long paperItemId) {
        return R.ok(service.redetectBubble(id, paperItemId));
    }

    /** 补录/修改学号、班级与姓名（三者允许人工更正；三者一致则在阅卷统计中合并为一条成绩） */
    @PostMapping("/{id}/info")
    public R<GradeSheet> info(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return R.ok(service.updateInfo(id, body.get("studentNo"),
                body.get("className"), body.get("studentName")));
    }

    /** 按题查错：某道题失分（得分 < 满分）的考生列表 */
    @GetMapping("/wrong-students")
    public R<List<Map<String, Object>>> wrongStudents(@RequestParam Long paperId,
                                                      @RequestParam Long paperItemId) {
        return R.ok(service.wrongStudents(paperId, paperItemId));
    }

    /** 错题统计：按出错率由高到低，每题附失分考生名单，供错题重新组卷 */
    @GetMapping("/wrong-questions")
    public R<List<Map<String, Object>>> wrongQuestions(@RequestParam Long paperId) {
        return R.ok(service.wrongQuestions(paperId));
    }

    /** 答题卡原图 */
    @GetMapping("/{id}/image")
    public ResponseEntity<byte[]> image(@PathVariable Long id) {
        byte[] bytes = service.loadImage(id);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(bytes);
    }

    /** 单页记录列表缩略图（小图） */
    @GetMapping("/{id}/thumb")
    public ResponseEntity<byte[]> thumb(@PathVariable Long id) {
        byte[] bytes = service.loadThumbPreview(id, 0);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(bytes);
    }

    /** 透视校正整图（与每题作答区坐标同系，原图对错标记用） */
    @GetMapping("/{id}/norm")
    public ResponseEntity<byte[]> normImage(@PathVariable Long id) {
        byte[] bytes = service.loadNormPreview(id, 0);
        if (bytes == null) {
            bytes = service.loadNormImage(id);
        }
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(bytes);
    }

    /** 多页答题卡：指定页原图 */
    @GetMapping("/{id}/page/{pageIndex}/image")
    public ResponseEntity<byte[]> pageImage(@PathVariable Long id, @PathVariable int pageIndex) {
        byte[] bytes = service.loadPageImage(id, pageIndex, false);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(bytes);
    }

    /** 多页答题卡：指定页列表缩略图（小图，供列表快速加载） */
    @GetMapping("/{id}/page/{pageIndex}/thumb")
    public ResponseEntity<byte[]> pageThumb(@PathVariable Long id, @PathVariable int pageIndex) {
        byte[] bytes = service.loadThumbPreview(id, pageIndex);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(bytes);
    }

    /** 多页答题卡：指定页透视校正图 */
    @GetMapping("/{id}/page/{pageIndex}/norm")
    public ResponseEntity<byte[]> pageNormImage(@PathVariable Long id, @PathVariable int pageIndex) {
        byte[] bytes = service.loadNormPreview(id, pageIndex);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(bytes);
    }

    /** 为历史记录补生成校正图（原图标记功能首次使用时自动调用） */
    @PostMapping("/{id}/regen-norm")
    public R<Boolean> regenNorm(@PathVariable Long id) {
        return R.ok(service.regenNorm(id));
    }

    /** 删除阅卷记录（单条/批量，body 传 ids） */
    @DeleteMapping("/{id}")
    public R<Map<String, Object>> delete(@PathVariable Long id) {
        return R.ok(Map.of("deleted", service.deleteRecords(List.of(id))));
    }

    @PostMapping("/batch-delete")
    public R<Map<String, Object>> deleteBatch(@RequestBody Map<String, List<Long>> body) {
        return R.ok(Map.of("deleted", service.deleteRecords(body.get("ids") == null ? List.of() : body.get("ids"))));
    }

    /** 单题作答区 OCR 文字（人工打分参考；识别不出返回空串，可看截图） */
    @GetMapping("/{id}/cell/{itemId}/ocr")
    public R<Map<String, Object>> cellOcr(@PathVariable Long id, @PathVariable Long itemId) {
        return R.ok(Map.of("text", service.ocrCellCrop(id, itemId)));
    }

    /** 单题作答区截图（客观题涂点位置 / 主观题答题框），供人工核对打分 */
    @GetMapping("/{id}/cell/{itemId}")
    public ResponseEntity<byte[]> cellCrop(@PathVariable Long id, @PathVariable Long itemId) {
        byte[] b = service.loadCellCrop(id, itemId);
        return b == null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(b);
    }

    /** 姓名/班级/学号选区截图及完整信息区整图（type = name | class | id | info） */
    @GetMapping("/{id}/crop/{type}")
    public ResponseEntity<byte[]> crop(@PathVariable Long id, @PathVariable String type) {
        if (!"name".equals(type) && !"class".equals(type) && !"id".equals(type) && !"info".equals(type)) {
            return ResponseEntity.badRequest().build();
        }
        byte[] bytes = service.loadCrop(id, type);
        if (bytes == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(bytes);
    }
}
