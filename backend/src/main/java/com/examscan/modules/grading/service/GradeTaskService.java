package com.examscan.modules.grading.service;

import com.examscan.common.BizException;
import com.examscan.modules.grading.entity.GradeSheet;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步阅卷任务队列：上传即返回 taskId，后台单线程串行消费。
 *
 * 为什么不并发处理整张阅卷：实测 2 核机器上整流程并发 2 张耗时 78s，
 * 比串行 2 张 47s 更慢（Java 透视校正与 Python OCR 争抢 CPU）。
 * 异步的价值在于「上传不阻塞、可连续拍照」，而不是让单张更快；
 * 单张耗时的优化在 GradingService 内部（涂卡考号跳过 OCR、warp 提速等）。
 *
 * 任务状态保存在内存（重启后丢失，但阅卷结果已落库，仅状态查询丢失，可接受）。
 */
@Slf4j
@Service
public class GradeTaskService {

    private final GradingService gradingService;

    private final AtomicLong seq = new AtomicLong();
    private final BlockingQueue<Job> queue = new LinkedBlockingQueue<>();
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ExecutorService worker;

    public GradeTaskService(GradingService gradingService) {
        this.gradingService = gradingService;
        // 单 worker：避免 2 核 CPU 上 Java+OCR 争抢导致整体变慢
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "grade-async-worker");
            t.setDaemon(true);
            return t;
        });
        worker.submit(this::consume);
    }

    private static class Job {
        final String id;
        final byte[] image;
        final Long paperId, sheetId, mergeInto;
        final Integer pageIndex;
        final String mode;
        volatile String status = "PENDING";   // PENDING → PROCESSING → DONE / FAILED
        volatile Map<String, Object> result;
        volatile String error;
        volatile long submitTime = System.currentTimeMillis();
        volatile long doneTime;
        // 队列内可改的考生信息：识别前录入则完成后写回结果，识别后录入则直接改库
        volatile String studentNo = "";
        volatile String studentName = "";
        volatile String className = "";
        volatile boolean cancelRequested = false;

        Job(String id, byte[] image, Long paperId, Long sheetId, Long mergeInto,
            Integer pageIndex, String mode) {
            this.id = id;
            this.image = image;
            this.paperId = paperId;
            this.sheetId = sheetId;
            this.mergeInto = mergeInto;
            this.pageIndex = pageIndex;
            this.mode = mode;
        }
    }

    /** 提交任务：立即返回 taskId，不等待识别完成 */
    public Map<String, Object> submit(byte[] image, Long paperId, Long sheetId,
                                      Long mergeInto, Integer pageIndex, String mode) {
        if (image == null || image.length == 0) {
            throw new BizException("图片为空");
        }
        String id = "G" + System.currentTimeMillis() + "-" + seq.incrementAndGet();
        Job job = new Job(id, image, paperId, sheetId, mergeInto, pageIndex, mode);
        jobs.put(id, job);
        queue.offer(job);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", id);
        out.put("status", job.status);
        out.put("queueSize", queue.size());
        return out;
    }

    private void consume() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Job job = queue.take();
                if (job.cancelRequested) {
                    jobs.remove(job.id);
                    continue;
                }
                job.status = "PROCESSING";
                try {
                    // 校验 mergeInto 目标仍有效，失效则降级为新建记录（不丢学生答卷）
                    Long merge = job.mergeInto;
                    if (merge != null && !gradeExists(merge)) {
                        log.warn("异步任务 {} 的 mergeInto={} 不存在，降级为新建记录", job.id, merge);
                        merge = null;
                    }
                    Map<String, Object> result = gradingService.grade(job.image, job.paperId, job.sheetId,
                            job.mode, job.pageIndex, merge);
                    Long gradeId = toLong(result.get("gradeId"));
                    // 识别期间用户点了删除：删掉刚落库的记录，不从队列列表露出
                    if (gradeId != null && job.cancelRequested) {
                        gradingService.deleteRecords(List.of(gradeId));
                        jobs.remove(job.id);
                        continue;
                    }
                    applyInfoOverride(job, result, gradeId);
                    job.result = result;
                    job.status = "DONE";
                    log.info("异步阅卷任务 {} 完成 gradeId={}", job.id, gradeId);
                } catch (Exception e) {
                    job.status = "FAILED";
                    job.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    log.warn("异步阅卷任务 {} 失败: {}", job.id, job.error);
                } finally {
                    job.doneTime = System.currentTimeMillis();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                log.error("异步阅卷 worker 异常", t);
            }
        }
    }

    private boolean gradeExists(Long gradeId) {
        try {
            return gradingService.detail(gradeId) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try { return Long.valueOf(String.valueOf(v).trim()); } catch (Exception e) { return null; }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static boolean hasInfo(Job job) {
        return notBlank(job.studentNo) || notBlank(job.studentName) || notBlank(job.className);
    }

    /** 离线录入的考生信息：识别完成后写回落库记录与结果 Map */
    private void applyInfoOverride(Job job, Map<String, Object> result, Long gradeId) {
        if (gradeId == null || !hasInfo(job)) return;
        try {
            applyInfoToResult(job, gradingService.updateInfo(
                    gradeId, job.studentNo, job.studentName, job.className));
        } catch (Exception e) {
            log.warn("异步任务 {} 应用考生信息失败: {}", job.id, e.getMessage());
        }
    }

    private void applyInfoToResult(Job job, GradeSheet gs) {
        if (gs == null || job.result == null) return;
        job.result.put("studentNo", gs.getStudentNo());
        job.result.put("studentName", gs.getStudentName());
        job.result.put("className", gs.getClassName());
    }

    /** 队列内修改考生信息：未识别时暂存，识别后直接改库 */
    public Map<String, Object> updateInfo(String taskId, String studentNo,
                                          String studentName, String className) {
        Job job = jobs.get(taskId);
        if (job == null) throw new BizException("任务不存在或已过期");
        job.studentNo = studentNo == null ? "" : studentNo.trim();
        job.studentName = studentName == null ? "" : studentName.trim();
        job.className = className == null ? "" : className.trim();
        Long gradeId = toLong(job.result == null ? null : job.result.get("gradeId"));
        if (gradeId != null) {
            try {
                applyInfoToResult(job, gradingService.updateInfo(
                        gradeId, job.studentNo, job.studentName, job.className));
            } catch (Exception e) {
                throw new BizException("任务信息已更新，但已入库记录修改失败：" + e.getMessage());
            }
        }
        return taskView(job);
    }

    /** 从队列删除：排队中直接移除；识别中标记取消；已完成同时删掉阅卷记录 */
    public Map<String, Object> delete(String taskId) {
        Job job = jobs.get(taskId);
        if (job == null) throw new BizException("任务不存在或已过期");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        if ("PENDING".equals(job.status)) {
            queue.remove(job);
            jobs.remove(taskId);
            out.put("deleted", true);
            return out;
        }
        job.cancelRequested = true;
        if ("PROCESSING".equals(job.status)) {
            out.put("deleted", false);
            out.put("message", "已标记取消，识别完成后不会显示");
            return out;
        }
        Long gradeId = toLong(job.result == null ? null : job.result.get("gradeId"));
        if (gradeId != null) gradingService.deleteRecords(List.of(gradeId));
        jobs.remove(taskId);
        out.put("deleted", true);
        out.put("gradeId", gradeId);
        return out;
    }

    /**
     * 已完成任务确认后移出内存队列：仅移除任务，不删除已入库的阅卷记录。
     * 供手机拍照页在结果确认后调用，避免已完成的答题卡一直堆在识别队列里。
     */
    public boolean ackDone(String taskId) {
        Job job = jobs.get(taskId);
        if (job == null) return true;
        if ("DONE".equals(job.status) || "FAILED".equals(job.status)) {
            jobs.remove(taskId);
            return true;
        }
        return false;
    }

    private static String infoValue(Job job, String override, String resultKey) {
        if (notBlank(override)) return override;
        Object v = job.result == null ? null : job.result.get(resultKey);
        return v == null ? null : String.valueOf(v);
    }

    private int progress(Job job) {
        if ("DONE".equals(job.status) || "FAILED".equals(job.status)) return 100;
        if ("PENDING".equals(job.status)) return 8;
        long elapsed = System.currentTimeMillis() - job.submitTime;
        return (int) Math.max(10, Math.min(90, 10 + elapsed / 1000));
    }

    /** 统一任务投影：前端进度条、编辑和删除都依赖这些字段 */
    private Map<String, Object> taskView(Job job) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", job.id);
        out.put("status", job.status);
        out.put("mode", job.mode);
        out.put("progress", progress(job));
        out.put("queueSize", queue.size());
        out.put("elapsed", (job.doneTime > 0 ? job.doneTime : System.currentTimeMillis()) - job.submitTime);
        out.put("gradeId", job.result == null ? null : job.result.get("gradeId"));
        out.put("totalScore", job.result == null ? null : job.result.get("totalScore"));
        out.put("fullScore", job.result == null ? null : job.result.get("fullScore"));
        out.put("studentNo", infoValue(job, job.studentNo, "studentNo"));
        out.put("studentName", infoValue(job, job.studentName, "studentName"));
        out.put("className", infoValue(job, job.className, "className"));
        out.put("submitTime", job.submitTime);
        if (job.result != null) {
            out.put("pageCount", job.result.get("pageCount"));
            out.put("pageIndex", job.result.get("pageIndex"));
            out.put("pages", job.result.get("pages"));
            out.put("scannedPages", job.result.get("scannedPages"));
            out.put("nextPageIndex", job.result.get("nextPageIndex"));
            out.put("needNextPage", job.result.get("needNextPage"));
            out.put("sectionScores", job.result.get("sectionScores"));
        }
        if ("FAILED".equals(job.status)) out.put("error", job.error);
        return out;
    }

    /** 查询任务状态；DONE 时带 result */
    public Map<String, Object> status(String taskId) {
        Job job = jobs.get(taskId);
        if (job == null) {
            throw new BizException("任务不存在或已过期（服务重启后内存任务清空）");
        }
        Map<String, Object> out = taskView(job);
        if ("DONE".equals(job.status)) out.put("result", job.result);
        return out;
    }

    /** 任务列表（供手机端批量查看进度） */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Job job : jobs.values()) out.add(taskView(job));
        out.sort((a, b) -> Long.compare((Long) b.get("submitTime"), (Long) a.get("submitTime")));
        return out;
    }
}
