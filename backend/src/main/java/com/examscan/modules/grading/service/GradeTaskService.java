package com.examscan.modules.grading.service;

import com.examscan.common.BizException;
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
                job.status = "PROCESSING";
                try {
                    // 校验 mergeInto 目标仍有效，失效则降级为新建记录（不丢学生答卷）
                    Long merge = job.mergeInto;
                    if (merge != null && !gradeExists(merge)) {
                        log.warn("异步任务 {} 的 mergeInto={} 不存在，降级为新建记录", job.id, merge);
                        merge = null;
                    }
                    job.result = gradingService.grade(job.image, job.paperId, job.sheetId,
                            job.mode, job.pageIndex, merge);
                    job.status = "DONE";
                    log.info("异步阅卷任务 {} 完成 gradeId={}", job.id, job.result.get("gradeId"));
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

    /** 查询任务状态；DONE 时带 result */
    public Map<String, Object> status(String taskId) {
        Job job = jobs.get(taskId);
        if (job == null) {
            throw new BizException("任务不存在或已过期（服务重启后内存任务清空）");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", job.id);
        out.put("status", job.status);
        out.put("queueSize", queue.size());
        out.put("elapsed", (job.doneTime > 0 ? job.doneTime : System.currentTimeMillis()) - job.submitTime);
        if ("DONE".equals(job.status)) {
            out.put("result", job.result);
        } else if ("FAILED".equals(job.status)) {
            out.put("error", job.error);
        }
        return out;
    }

    /** 任务列表（供手机端批量查看进度） */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Job job : jobs.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskId", job.id);
            m.put("status", job.status);
            m.put("gradeId", job.result == null ? null : job.result.get("gradeId"));
            m.put("totalScore", job.result == null ? null : job.result.get("totalScore"));
            m.put("fullScore", job.result == null ? null : job.result.get("fullScore"));
            m.put("studentName", job.result == null ? null : job.result.get("studentName"));
            m.put("submitTime", job.submitTime);
            out.add(m);
        }
        out.sort((a, b) -> Long.compare((Long) b.get("submitTime"), (Long) a.get("submitTime")));
        return out;
    }
}
