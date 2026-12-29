package com.examscan.modules.question.controller;

import com.examscan.common.R;
import com.examscan.modules.question.service.QuestionTypeService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 题型字典：内置题型只读 + 自定义题型管理 */
@RestController
@RequestMapping("/api/question-types")
@RequiredArgsConstructor
public class QuestionTypeController {

    private final QuestionTypeService service;

    /** 全部题型（内置在前，自定义在后） */
    @GetMapping("/list")
    public R<List<Map<String, Object>>> list() {
        return R.ok(service.list());
    }

    /** 新增自定义题型：body { name } */
    @PostMapping("/add")
    public R<Map<String, Object>> add(@RequestBody Map<String, Object> body) {
        return R.ok(service.create(body == null ? null : String.valueOf(body.get("name"))));
    }

    /** 重命名自定义题型：body { name } */
    @PutMapping("/{id}")
    public R<Map<String, Object>> rename(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return R.ok(service.rename(id, body == null ? null : String.valueOf(body.get("name"))));
    }

    /** 删除自定义题型 */
    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return R.ok();
    }
}
