package com.examscan.modules.paper.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.examscan.common.BizException;
import com.examscan.common.QuestionType;
import com.examscan.common.QuestionTypeRegistry;
import com.examscan.modules.answer.entity.AnswerSheet;
import com.examscan.modules.answer.mapper.AnswerSheetMapper;
import com.examscan.modules.answer.service.AnswerSheetService;
import com.examscan.modules.paper.dto.AddQuestionsRequest;
import com.examscan.modules.paper.dto.CustomPaperRequest;
import com.examscan.modules.paper.dto.PaperConfig;
import com.examscan.modules.paper.entity.Paper;
import com.examscan.modules.paper.entity.PaperFolder;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.entity.PaperSection;
import com.examscan.modules.paper.mapper.PaperFolderMapper;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.paper.mapper.PaperMapper;
import com.examscan.modules.paper.mapper.PaperSectionMapper;
import com.examscan.modules.question.entity.Question;
import com.examscan.modules.question.mapper.QuestionMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 组卷服务
 *
 * 核心能力：
 *  - 按题型配置题量与分值，自动选题（避免同卷重复相似题）
 *  - 分值设置与总分校验（可指定目标总分，自动微调）
 *  - 生成大题结构（一、二、三……）与卷内顺序
 *  - 试卷导出（Word）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaperService {

    private final PaperMapper paperMapper;
    private final PaperItemMapper itemMapper;
    private final PaperFolderMapper folderMapper;
    private final QuestionMapper questionMapper;
    private final AnswerSheetService answerSheetService;
    private final AnswerSheetMapper answerSheetMapper;
    private final PaperSectionMapper sectionMapper;
    private final QuestionTypeRegistry typeRegistry;
    private final ObjectMapper json = new ObjectMapper();

    @Value("${exam-scan.storage.root:./data/storage}")
    private String storageRoot;

    // ---------------- 试卷文件夹（分类管理） ----------------

    /** 文件夹列表（按创建顺序） */
    public List<PaperFolder> listFolders() {
        return folderMapper.selectList(new LambdaQueryWrapper<PaperFolder>().orderByAsc(PaperFolder::getId));
    }

    /** 新建文件夹（同名拒绝） */
    public PaperFolder addFolder(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) {
            throw new BizException("文件夹名称不能为空");
        }
        if (n.length() > 50) {
            throw new BizException("文件夹名称过长（不超过 50 字）");
        }
        Long dup = folderMapper.selectCount(new LambdaQueryWrapper<PaperFolder>().eq(PaperFolder::getName, n));
        if (dup != null && dup > 0) {
            throw new BizException("文件夹「" + n + "」已存在");
        }
        PaperFolder f = new PaperFolder();
        f.setName(n);
        folderMapper.insert(f);
        return f;
    }

    /** 删除文件夹：文件夹内试卷回到未分类 */
    @Transactional(rollbackFor = Exception.class)
    public void deleteFolder(Long id) {
        if (folderMapper.selectById(id) == null) {
            throw new BizException("文件夹不存在");
        }
        for (Paper p : paperMapper.selectList(new LambdaQueryWrapper<Paper>().eq(Paper::getFolderId, id))) {
            p.setFolderId(null);
            paperMapper.updateById(p);
        }
        folderMapper.deleteById(id);
    }

    /** 批量归类试卷到文件夹（folderId 为空 = 移出文件夹/未分类） */
    @Transactional(rollbackFor = Exception.class)
    public void assignFolder(List<Long> paperIds, Long folderId) {
        if (paperIds == null || paperIds.isEmpty()) {
            throw new BizException("请先勾选要归类的试卷");
        }
        if (folderId != null && folderMapper.selectById(folderId) == null) {
            throw new BizException("目标文件夹不存在");
        }
        for (Long pid : paperIds) {
            Paper p = paperMapper.selectById(pid);
            if (p != null) {
                p.setFolderId(folderId);
                paperMapper.updateById(p);
            }
        }
    }

    // ---------------- 试卷合并 ----------------

    /**
     * 合并两份试卷为新试卷：A 卷在前、B 卷在后（B 的大题号顺延），
     * 题目分值与选项顺序原样保留，总分自动重算。
     */
    @Transactional(rollbackFor = Exception.class)
    public Paper mergePapers(Long idA, Long idB, String title) {
        Paper a = paperMapper.selectById(idA);
        Paper b = paperMapper.selectById(idB);
        if (a == null || b == null) {
            throw new BizException("待合并的试卷不存在");
        }
        if (a.getId().equals(b.getId())) {
            throw new BizException("两份试卷不能是同一份");
        }
        Paper p = new Paper();
        p.setTitle((title == null || title.isBlank()) ? a.getTitle() + "+" + b.getTitle() : title.trim());
        p.setSubject(a.getSubject());
        p.setGrade(a.getGrade());
        p.setDuration(a.getDuration() == null ? 90 : a.getDuration());
        p.setPaperType("MANUAL");
        p.setStatus("DRAFT");
        p.setDeleted(0);
        p.setQuestionCount(0);
        p.setTotalScore(BigDecimal.ZERO);
        p.setFolderId(a.getFolderId());
        paperMapper.insert(p);
        int maxSec = 0;
        for (PaperItem it : itemsOf(a.getId())) {
            copyItem(p.getId(), it, 0);
            maxSec = Math.max(maxSec, it.getSectionNo() == null ? 0 : it.getSectionNo());
        }
        for (PaperItem it : itemsOf(b.getId())) {
            copyItem(p.getId(), it, maxSec);
        }
        // 合并后的题目按标准题型重新归类排序：填空→判断→选择→解答…，
        // 大题号/大题名/题号一并重编；否则 A 卷填空与 B 卷选择会混在同一大题里
        reorderPaper(p.getId());
        recalcTotal(p.getId());
        return paperMapper.selectById(p.getId());
    }

    private List<PaperItem> itemsOf(Long paperId) {
        return itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
    }

    private void copyItem(Long newPaperId, PaperItem src, int secOffset) {
        PaperItem it = new PaperItem();
        it.setPaperId(newPaperId);
        it.setQuestionId(src.getQuestionId());
        it.setSectionNo((src.getSectionNo() == null ? 1 : src.getSectionNo()) + secOffset);
        it.setSectionName(src.getSectionName());
        it.setQType(src.getQType());
        it.setSortNo(src.getSortNo());
        it.setScore(src.getScore());
        it.setOptionOrder(src.getOptionOrder());
        itemMapper.insert(it);
    }

    /**
     * 自动组卷
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> autoBuild(PaperConfig cfg) {
        if (cfg.getSections() == null || cfg.getSections().isEmpty()) {
            throw new BizException("请至少配置一个大题");
        }

        Paper paper = new Paper();
        paper.setTitle(cfg.getTitle() == null || cfg.getTitle().isBlank() ? "自动生成试卷" : cfg.getTitle());
        paper.setSubject(cfg.getSubject());
        paper.setGrade(cfg.getGrade());
        paper.setDuration(cfg.getDuration() == null ? 90 : cfg.getDuration());
        paper.setPaperType("AUTO");
        paper.setStatus("DRAFT");
        paper.setDeleted(0);
        paper.setQuestionCount(0);
        paper.setTotalScore(BigDecimal.ZERO);
        try {
            paper.setConfigJson(json.writeValueAsString(cfg));
        } catch (Exception ignored) {
        }
        paperMapper.insert(paper);

        List<String> warnings = new ArrayList<>();
        Set<Long> usedIds = new HashSet<>();
        BigDecimal total = BigDecimal.ZERO;
        int count = 0;

        // 大题顺序固定为：内置按标准卷面顺序，自定义题型排在内置之后（按创建顺序）
        List<PaperConfig.SectionConfig> sections = new ArrayList<>(cfg.getSections());
        sections.sort(Comparator.comparingInt(s -> typeRegistry.displayOrderOf(s.getQType())));
        int sectionIdx = 0;

        for (PaperConfig.SectionConfig sec : sections) {
            sectionIdx++;
            String typeCode = sec.getQType() == null || sec.getQType().isBlank()
                    ? QuestionType.OTHER.name() : sec.getQType();
            int need = sec.getCount() == null ? 0 : sec.getCount();
            if (need <= 0 && (sec.getQuestionIds() == null || sec.getQuestionIds().isEmpty())) {
                continue;
            }
            BigDecimal perScore = sec.getScorePerQuestion() == null
                    ? typeRegistry.defaultScore(typeCode) : sec.getScorePerQuestion();

            List<Question> picked = new ArrayList<>();

            // 1) 手工指定优先
            if (sec.getQuestionIds() != null && !sec.getQuestionIds().isEmpty()) {
                for (Long id : sec.getQuestionIds()) {
                    Question q = questionMapper.selectById(id);
                    if (q != null && !usedIds.contains(id)) {
                        picked.add(q);
                        usedIds.add(id);
                    }
                }
            }

            // 2) 不足部分自动候选
            if (picked.size() < need) {
                int remain = need - picked.size();
                List<Question> candidates = pickCandidates(cfg, typeCode, usedIds);
                for (Question q : candidates) {
                    if (remain <= 0) {
                        break;
                    }
                    if (usedIds.add(q.getId())) {
                        picked.add(q);
                        remain--;
                    }
                }
                if (remain > 0) {
                    warnings.add(String.format("%s 题量不足，需要 %d 道，实际仅凑到 %d 道",
                            typeRegistry.labelOf(typeCode), need, picked.size()));
                }
            }

            // 3) 写入明细
            String sectionName = sec.getSectionName() == null || sec.getSectionName().isBlank()
                    ? typeRegistry.labelOf(typeCode) : sec.getSectionName();
            for (Question q : picked) {
                PaperItem item = new PaperItem();
                item.setPaperId(paper.getId());
                item.setQuestionId(q.getId());
                item.setSectionNo(sectionIdx);
                item.setSectionName(sectionName);
                item.setQType(typeCode);
                item.setSortNo(count + 1);
                item.setScore(perScore);
                itemMapper.insert(item);
                total = total.add(perScore);
                count++;
            }
        }

        // 4) 总分校验与微调
        if (cfg.getTargetScore() != null && cfg.getTargetScore().compareTo(BigDecimal.ZERO) > 0
                && count > 0 && total.compareTo(cfg.getTargetScore()) != 0) {
            BigDecimal diff = cfg.getTargetScore().subtract(total);
            warnings.add(String.format("当前总分 %s 分，目标总分 %s 分，相差 %s 分",
                    strip(total), strip(cfg.getTargetScore()), strip(diff)));
        }

        paper.setTotalScore(total);
        paper.setQuestionCount(count);
        paperMapper.updateById(paper);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", paper.getId());
        out.put("totalScore", total);
        out.put("questionCount", count);
        out.put("warnings", warnings);
        return out;
    }

    /**
     * 候选题目挑选：按难度均衡抽取（避免整卷难度集中）
     */
    private List<Question> pickCandidates(PaperConfig cfg, String typeCode, Set<Long> used) {
        LambdaQueryWrapper<Question> w = new LambdaQueryWrapper<Question>()
                .eq(Question::getQType, typeCode);
        if (cfg.getSubject() != null && !cfg.getSubject().isBlank()) {
            w.eq(Question::getSubject, cfg.getSubject());
        }
        if (cfg.getGrade() != null && !cfg.getGrade().isBlank()) {
            w.eq(Question::getGrade, cfg.getGrade());
        }
        if (cfg.getMinDifficulty() != null) {
            w.ge(Question::getDifficulty, cfg.getMinDifficulty());
        }
        if (cfg.getMaxDifficulty() != null) {
            w.le(Question::getDifficulty, cfg.getMaxDifficulty());
        }
        if (cfg.getKnowledge() != null && !cfg.getKnowledge().isBlank()) {
            w.and(x -> {
                boolean first = true;
                for (String kp : cfg.getKnowledge().split(",")) {
                    if (kp.isBlank()) {
                        continue;
                    }
                    if (first) {
                        x.like(Question::getKnowledge, kp.trim());
                        first = false;
                    } else {
                        x.or().like(Question::getKnowledge, kp.trim());
                    }
                }
            });
        }
        if (cfg.getCourseNo() != null && !cfg.getCourseNo().isBlank()) {
            w.and(x -> {
                boolean first = true;
                for (String cn : cfg.getCourseNo().split(",")) {
                    if (cn.isBlank()) {
                        continue;
                    }
                    if (first) {
                        x.eq(Question::getCourseNo, cn.trim());
                        first = false;
                    } else {
                        x.or().eq(Question::getCourseNo, cn.trim());
                    }
                }
            });
        }
        List<Question> pool = questionMapper.selectList(w);
        pool.removeIf(q -> used.contains(q.getId()));

        // 难度轮转抽样：按难度分桶后交错取，保证梯度
        Map<Integer, List<Question>> buckets = pool.stream()
                .collect(Collectors.groupingBy(q -> q.getDifficulty() == null ? 3 : q.getDifficulty()));
        List<Integer> keys = new ArrayList<>(buckets.keySet());
        Collections.sort(keys);
        for (List<Question> l : buckets.values()) {
            Collections.shuffle(l);
        }
        List<Question> ordered = new ArrayList<>();
        int maxSize = buckets.values().stream().mapToInt(List::size).max().orElse(0);
        for (int i = 0; i < maxSize; i++) {
            for (Integer k : keys) {
                List<Question> l = buckets.get(k);
                if (i < l.size()) {
                    ordered.add(l.get(i));
                }
            }
        }
        return ordered;
    }

    private BigDecimal defaultScore(String code) {
        return typeRegistry.defaultScore(code);
    }

    private static String strip(BigDecimal b) {
        return b.stripTrailingZeros().toPlainString();
    }

    /**
     * 自定义组卷：用户在题库中逐题勾选，按提交顺序组卷，每题可单独设置分值。
     * 同题型的相邻题目自动归入同一个大题。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> customBuild(CustomPaperRequest req) {
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BizException("请先从题库中选择题目");
        }

        Paper paper = new Paper();
        paper.setTitle(req.getTitle() == null || req.getTitle().isBlank() ? "自定义试卷" : req.getTitle());
        paper.setSubject(req.getSubject());
        paper.setGrade(req.getGrade());
        paper.setDuration(req.getDuration() == null ? 90 : req.getDuration());
        paper.setPaperType("MANUAL");
        paper.setStatus("DRAFT");
        paper.setRemark(req.getRemark());
        paper.setDeleted(0);
        paper.setQuestionCount(0);
        paper.setTotalScore(BigDecimal.ZERO);
        paperMapper.insert(paper);

        List<String> warnings = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        List<Picked> pickedList = new ArrayList<>();

        for (CustomPaperRequest.Item it : req.getItems()) {
            if (it.getQuestionId() == null) {
                continue;
            }
            Question q = questionMapper.selectById(it.getQuestionId());
            if (q == null) {
                warnings.add("题目 " + it.getQuestionId() + " 不存在，已跳过");
                continue;
            }
            if (!seen.add(q.getId())) {
                warnings.add("题目 " + q.getQNo() + "（" + brief(q.getStem()) + "）重复添加，已跳过");
                continue;
            }
            BigDecimal score = it.getScore() == null || it.getScore().compareTo(BigDecimal.ZERO) <= 0
                    ? q.getScore() == null ? BigDecimal.valueOf(5) : q.getScore() : it.getScore();
            pickedList.add(new Picked(q, score));
        }

        // 按题型集中：同一题型的题目归入同一个大题，不受勾选顺序影响；
        // 大题顺序遵循常规卷面习惯（选择 → 填空 → 判断 → 计算 → 解答 → 作图 → 实验 → 其他）
        Map<String, List<Picked>> byType = new LinkedHashMap<>();
        for (Picked p : pickedList) {
            String t = p.question().getQType() == null ? QuestionType.OTHER.name() : p.question().getQType();
            byType.computeIfAbsent(t, k -> new ArrayList<>()).add(p);
        }
        List<String> types = new ArrayList<>(byType.keySet());
        types.sort(Comparator.comparingInt(typeRegistry::displayOrderOf));

        BigDecimal total = BigDecimal.ZERO;
        int count = 0;
        int sectionNo = 0;
        for (String type : types) {
            sectionNo++;
            for (Picked p : byType.get(type)) {
                PaperItem item = new PaperItem();
                item.setPaperId(paper.getId());
                item.setQuestionId(p.question().getId());
                item.setSectionNo(sectionNo);
                item.setSectionName(typeRegistry.labelOf(type));
                item.setQType(type);
                item.setSortNo(count + 1);
                item.setScore(p.score());
                itemMapper.insert(item);

                total = total.add(p.score());
                count++;
            }
        }

        if (count == 0) {
            throw new BizException("所选题目均无效，组卷失败");
        }
        paper.setTotalScore(total);
        paper.setQuestionCount(count);
        paperMapper.updateById(paper);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", paper.getId());
        out.put("totalScore", total);
        out.put("questionCount", count);
        out.put("sectionCount", sectionNo);
        out.put("warnings", warnings);
        return out;
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 20 ? s.substring(0, 20) + "…" : s;
    }

    /** 自定义组卷收集到的题目及其分值 */
    private record Picked(Question question, BigDecimal score) {
    }

    // ---------------- 查询 / 调整 ----------------

    public List<Paper> list() {
        return paperMapper.selectList(new LambdaQueryWrapper<Paper>().orderByDesc(Paper::getId));
    }

    /** 修改试卷名称；返回更新后的试卷，供前端直接刷新显示 */
    @Transactional(rollbackFor = Exception.class)
    public Paper renamePaper(Long paperId, String title) {
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) {
            throw new BizException("试卷名称不能为空");
        }
        if (t.length() > 100) {
            throw new BizException("试卷名称不能超过 100 字");
        }
        Paper paper = paperMapper.selectById(paperId);
        if (paper == null) {
            throw new BizException("试卷不存在");
        }
        paper.setTitle(t);
        paperMapper.updateById(paper);
        return paper;
    }

    /** 试卷详情：含题目明细与题目内容 */
    public Map<String, Object> detail(Long paperId) {
        Paper paper = paperMapper.selectById(paperId);
        if (paper == null) {
            throw new BizException("试卷不存在");
        }
        // 先按大题再按卷内顺序：保证同一题型的题目连续排列
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> customCrops = customPaperCrops(paper);
        for (PaperItem it : items) {
            Question q = questionMapper.selectById(it.getQuestionId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("item", it);
            m.put("question", q);
            // 自定义答题卡：逐小题原卷切图优先，未单独框选时沿用所属大题切图，供阅卷原图弹窗展示原题
            String sec = String.valueOf(it.getSectionNo() == null ? 0 : it.getSectionNo());
            String crop = customCrops.get(sec + "|" + it.getSortNo());
            if (crop == null) {
                crop = customCrops.get(sec + "|*");
            }
            if (crop != null) {
                m.put("paperCrop", crop);
            }
            rows.add(m);
        }
        // 按大题分组（仅含已有小题的大题）
        Map<Integer, List<Map<String, Object>>> sections = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            PaperItem it = (PaperItem) r.get("item");
            sections.computeIfAbsent(it.getSectionNo(), k -> new ArrayList<>()).add(r);
        }
        // 兼容历史试卷：按 paper_item 补齐大题定义；含空大题的大题列表供编辑页展示
        List<PaperSection> secs = syncSections(paperId);
        Map<Integer, Integer> counts = new HashMap<>();
        for (PaperItem it : items) {
            counts.merge(it.getSectionNo(), 1, Integer::sum);
        }
        List<Map<String, Object>> sectionList = new ArrayList<>();
        for (PaperSection ps : secs) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("sectionNo", ps.getSectionNo());
            sm.put("sectionName", ps.getSectionName());
            sm.put("qType", ps.getQType());
            sm.put("count", counts.getOrDefault(ps.getSectionNo(), 0));
            sectionList.add(sm);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paper", paper);
        out.put("items", rows);
        out.put("sections", sections);
        out.put("sectionList", sectionList);
        return out;
    }

    /**
     * 自定义答题卡：读取保存的原卷切图地址。
     * 返回两类键：{sectionNo}|{sortNo} 为逐小题切图，{sectionNo}|* 为大题级切图（兼容旧配置与缺省小题）。
     */
    private Map<String, String> customPaperCrops(Paper paper) {
        Map<String, String> out = new HashMap<>();
        if (paper == null || !"CUSTOM_SHEET".equals(paper.getPaperType())
                || paper.getConfigJson() == null || paper.getConfigJson().isBlank()) {
            return out;
        }
        try {
            List<Map<String, Object>> cfg = json.readValue(paper.getConfigJson(),
                    new TypeReference<List<Map<String, Object>>>() {});
            for (int i = 0; i < cfg.size(); i++) {
                Map<String, Object> sec = cfg.get(i);
                if (sec == null) continue;
                String secKey = (i + 1) + "|*";
                Object secCrop = sec.get("paperCrop");
                if (secCrop != null && !String.valueOf(secCrop).isBlank()) {
                    out.put(secKey, String.valueOf(secCrop));
                }
                if (sec.get("subItems") instanceof List<?> subs) {
                    for (int j = 0; j < subs.size(); j++) {
                        if (subs.get(j) instanceof Map<?, ?> sub) {
                            Object crop = sub.get("paperCrop");
                            if (crop != null && !String.valueOf(crop).isBlank()) {
                                out.put((i + 1) + "|" + (j + 1), String.valueOf(crop));
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * 同步大题定义：兼容没有 paper_section 记录的历史试卷（按 paper_item 的分段补齐）。
     * 已有空大题定义不会被删除。返回按 sectionNo 升序的大题定义列表。
     */
    private List<PaperSection> syncSections(Long paperId) {
        List<PaperSection> secs = sectionMapper.selectList(new LambdaQueryWrapper<PaperSection>()
                .eq(PaperSection::getPaperId, paperId)
                .orderByAsc(PaperSection::getSectionNo)
                .orderByAsc(PaperSection::getId));
        Set<Integer> defined = secs.stream().map(PaperSection::getSectionNo).collect(Collectors.toSet());
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        Map<Integer, PaperItem> firstBySec = new LinkedHashMap<>();
        for (PaperItem it : items) {
            int no = it.getSectionNo() == null ? 1 : it.getSectionNo();
            firstBySec.putIfAbsent(no, it);
        }
        boolean inserted = false;
        for (Map.Entry<Integer, PaperItem> e : firstBySec.entrySet()) {
            if (!defined.contains(e.getKey())) {
                PaperItem sample = e.getValue();
                PaperSection ps = new PaperSection();
                ps.setPaperId(paperId);
                ps.setSectionNo(e.getKey());
                ps.setSectionName(sample.getSectionName() == null || sample.getSectionName().isBlank()
                        ? typeRegistry.labelOf(sample.getQType()) : sample.getSectionName());
                ps.setQType(sample.getQType() == null || sample.getQType().isBlank()
                        ? QuestionType.OTHER.name() : sample.getQType());
                sectionMapper.insert(ps);
                secs.add(ps);
                inserted = true;
            }
        }
        if (inserted) {
            secs.sort(Comparator.comparingInt(PaperSection::getSectionNo)
                    .thenComparingLong(PaperSection::getId));
        }
        return secs;
    }

    /** 调整某题分值 */
    @Transactional(rollbackFor = Exception.class)
    public void updateItemScore(Long itemId, BigDecimal score) {
        PaperItem it = itemMapper.selectById(itemId);
        if (it == null) {
            throw new BizException("题目明细不存在");
        }
        if (score == null || score.compareTo(BigDecimal.ZERO) < 0) {
            throw new BizException("分值必须大于等于0");
        }
        it.setScore(score);
        itemMapper.updateById(it);
        recalcTotal(it.getPaperId());
    }

    /** 重新计算试卷总分 */
    public BigDecimal recalcTotal(Long paperId) {
        List<PaperItem> items = itemMapper.selectList(
                new LambdaQueryWrapper<PaperItem>().eq(PaperItem::getPaperId, paperId));
        BigDecimal total = items.stream()
                .map(PaperItem::getScore)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Paper p = paperMapper.selectById(paperId);
        if (p != null) {
            p.setTotalScore(total);
            p.setQuestionCount(items.size());
            paperMapper.updateById(p);
        }
        return total;
    }

    /** 从试卷移除一道题 */
    @Transactional(rollbackFor = Exception.class)
    public void removeItem(Long itemId) {
        PaperItem it = itemMapper.selectById(itemId);
        if (it == null) {
            return;
        }
        itemMapper.deleteById(itemId);
        recalcTotal(it.getPaperId());
    }

    /**
     * 题目上下换位：与同一大题内相邻的上一题/下一题交换 sortNo
     *
     * @param direction "up"=上移 / "down"=下移
     */
    @Transactional(rollbackFor = Exception.class)
    public void moveItem(Long itemId, String direction) {
        PaperItem cur = itemMapper.selectById(itemId);
        if (cur == null) {
            throw new BizException("题目明细不存在");
        }
        boolean up = "up".equalsIgnoreCase(direction);
        // 找同一大题内相邻的题目（按 sortNo 排序）
        List<PaperItem> sectionItems = itemMapper.selectList(
                new LambdaQueryWrapper<PaperItem>()
                        .eq(PaperItem::getPaperId, cur.getPaperId())
                        .eq(PaperItem::getSectionNo, cur.getSectionNo())
                        .orderByAsc(PaperItem::getSortNo));
        int idx = -1;
        for (int i = 0; i < sectionItems.size(); i++) {
            if (sectionItems.get(i).getId().equals(itemId)) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            throw new BizException("题目明细数据异常");
        }
        int target = up ? idx - 1 : idx + 1;
        if (target < 0) {
            throw new BizException("已经是第一题，不能再上移");
        }
        if (target >= sectionItems.size()) {
            throw new BizException("已经是最后一题，不能再下移");
        }
        PaperItem neighbor = sectionItems.get(target);
        Integer tmp = cur.getSortNo();
        cur.setSortNo(neighbor.getSortNo());
        neighbor.setSortNo(tmp);
        itemMapper.updateById(cur);
        itemMapper.updateById(neighbor);
    }

    /**
     * 同一大题内小题随机打乱（选择、判断组内同样打乱），大题之间顺序不变。
     * 打乱后重新生成该试卷的答题卡，使卷面题号与新顺序一致。
     *
     * @return 打乱的大题数与重新生成的答题卡数
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> shuffleItems(Long paperId) {
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        if (items.isEmpty()) {
            throw new BizException("试卷还没有题目");
        }
        // 按大题分组，组内随机
        Map<Integer, List<PaperItem>> sections = new LinkedHashMap<>();
        for (PaperItem it : items) {
            sections.computeIfAbsent(it.getSectionNo(), k -> new ArrayList<>()).add(it);
        }
        // 选择题的选项内容也随机重排（判断题 √/× 涂点语义固定，不参与）
        Set<Long> choiceIds = items.stream()
                .filter(i -> "CHOICE".equals(i.getQType()))
                .map(PaperItem::getQuestionId)
                .collect(Collectors.toSet());
        Map<Long, Integer> optCount = new HashMap<>();
        if (!choiceIds.isEmpty()) {
            for (Question q : questionMapper.selectBatchIds(choiceIds)) {
                try {
                    List<?> opts = new ObjectMapper().readValue(
                            q.getOptions() == null ? "[]" : q.getOptions(), List.class);
                    optCount.put(q.getId(), opts.size());
                } catch (Exception e) {
                    optCount.put(q.getId(), 0);
                }
            }
        }
        int shuffledOptions = 0;
        int changedSections = 0;
        for (List<PaperItem> group : sections.values()) {
            if (group.size() < 2) {
                continue;
            }
            List<PaperItem> shuffled = new ArrayList<>(group);
            Collections.shuffle(shuffled);
            if (shuffled.equals(group)) {
                Collections.shuffle(shuffled);
            }
            for (int i = 0; i < shuffled.size(); i++) {
                PaperItem it = shuffled.get(i);
                boolean dirty = false;
                if (it.getSortNo() == null || it.getSortNo() != i + 1) {
                    it.setSortNo(i + 1);
                    dirty = true;
                }
                if ("CHOICE".equals(it.getQType())) {
                    int n = optCount.getOrDefault(it.getQuestionId(), 0);
                    String order = randomOptionOrder(n);
                    if (order != null) {
                        it.setOptionOrder(order);
                        dirty = true;
                        shuffledOptions++;
                    }
                }
                if (dirty) {
                    itemMapper.updateById(it);
                }
            }
            changedSections++;
        }
        // 已生成答题卡的重新排版，使答题卡题号顺序与打乱后一致
        int sheets = 0;
        Long cnt = answerSheetMapper.selectCount(new LambdaQueryWrapper<AnswerSheet>()
                .eq(AnswerSheet::getPaperId, paperId)
                .eq(AnswerSheet::getDeleted, 0));
        if (cnt != null && cnt > 0) {
            sheets = regenerateSheets(paperId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sections", changedSections);
        out.put("sheetsRegenerated", sheets);
        out.put("optionsShuffled", shuffledOptions);
        return out;
    }

    /** 按课号排序：只重排各大题内部的小题，大题顺序保持不变 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> sortByCourseNo(Long paperId) {
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        if (items.isEmpty()) {
            throw new BizException("试卷还没有题目");
        }
        Set<Long> qids = items.stream().map(PaperItem::getQuestionId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> courseNos = new HashMap<>();
        if (!qids.isEmpty()) {
            for (Question q : questionMapper.selectBatchIds(qids)) {
                courseNos.put(q.getId(), q.getCourseNo() == null ? "" : q.getCourseNo().trim());
            }
        }
        Map<Integer, List<PaperItem>> sections = new LinkedHashMap<>();
        for (PaperItem it : items) {
            sections.computeIfAbsent(it.getSectionNo(), k -> new ArrayList<>()).add(it);
        }
        int changed = 0;
        for (List<PaperItem> group : sections.values()) {
            List<PaperItem> sorted = new ArrayList<>(group);
            sorted.sort(Comparator
                    .comparing((PaperItem it) -> courseNos.getOrDefault(it.getQuestionId(), ""),
                            PaperService::compareCourseNo)
                    .thenComparing(it -> it.getSortNo() == null ? Integer.MAX_VALUE : it.getSortNo())
                    .thenComparing(PaperItem::getId));
            for (int i = 0; i < sorted.size(); i++) {
                PaperItem it = sorted.get(i);
                if (it.getSortNo() == null || it.getSortNo() != i + 1) {
                    it.setSortNo(i + 1);
                    itemMapper.updateById(it);
                    changed++;
                }
            }
        }
        int sheets = 0;
        Long cnt = answerSheetMapper.selectCount(new LambdaQueryWrapper<AnswerSheet>()
                .eq(AnswerSheet::getPaperId, paperId)
                .eq(AnswerSheet::getDeleted, 0));
        if (cnt != null && cnt > 0) {
            sheets = regenerateSheets(paperId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changed", changed);
        out.put("sections", sections.size());
        out.put("sheetsRegenerated", sheets);
        return out;
    }

    /** 前后调换两个大题：重映射 sectionNo，小题跟随，大题内小题顺序不变（含空大题） */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> moveSection(Long paperId, Integer sectionNo, String direction) {
        List<PaperSection> secs = syncSections(paperId);
        if (secs.isEmpty()) {
            throw new BizException("试卷还没有大题");
        }
        List<Integer> nos = secs.stream().map(PaperSection::getSectionNo).collect(Collectors.toList());
        int idx = nos.indexOf(sectionNo);
        if (idx < 0) {
            throw new BizException("大题不存在");
        }
        int target = "up".equalsIgnoreCase(direction) ? idx - 1 : "down".equalsIgnoreCase(direction) ? idx + 1 : -1;
        if (target < 0 || target >= nos.size()) {
            Map<String, Object> noop = new LinkedHashMap<>();
            noop.put("changed", 0);
            noop.put("sheetsRegenerated", 0);
            return noop;
        }
        Collections.swap(nos, idx, target);
        Map<Integer, Integer> remap = new LinkedHashMap<>();
        for (int i = 0; i < nos.size(); i++) remap.put(nos.get(i), i + 1);
        int changed = 0;
        for (PaperSection ps : secs) {
            Integer next = remap.get(ps.getSectionNo());
            if (next != null && !Objects.equals(ps.getSectionNo(), next)) {
                ps.setSectionNo(next);
                sectionMapper.updateById(ps);
                changed++;
            }
        }
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId));
        for (PaperItem it : items) {
            Integer next = remap.get(it.getSectionNo());
            if (next != null && !Objects.equals(it.getSectionNo(), next)) {
                it.setSectionNo(next);
                itemMapper.updateById(it);
                changed++;
            }
        }
        int sheets = 0;
        Long cnt = answerSheetMapper.selectCount(new LambdaQueryWrapper<AnswerSheet>()
                .eq(AnswerSheet::getPaperId, paperId)
                .eq(AnswerSheet::getDeleted, 0));
        if (cnt != null && cnt > 0) {
            sheets = regenerateSheets(paperId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changed", changed);
        out.put("sheetsRegenerated", sheets);
        return out;
    }

    /** 按传入顺序重排同一大题内的小题；大题编号与名称不变 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> reorderSectionItems(Long paperId, List<Long> itemIds) {
        if (itemIds == null || itemIds.size() < 2) {
            throw new BizException("请至少传入两道题进行排序");
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>(itemIds);
        if (ids.size() != itemIds.size()) {
            throw new BizException("题目编号重复，无法排序");
        }
        List<PaperItem> picked = itemMapper.selectBatchIds(itemIds);
        if (picked.size() != itemIds.size()) {
            throw new BizException("部分题目不存在，无法排序");
        }
        Set<Integer> secs = picked.stream().map(PaperItem::getSectionNo).collect(Collectors.toSet());
        if (secs.size() != 1) {
            throw new BizException("只能在同一大题内拖动换位");
        }
        for (PaperItem it : picked) {
            if (!paperId.equals(it.getPaperId())) {
                throw new BizException("题目不属于当前试卷");
            }
        }
        Integer secNo = picked.get(0).getSectionNo();
        List<PaperItem> all = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .eq(PaperItem::getSectionNo, secNo)
                .orderByAsc(PaperItem::getSortNo));
        if (all.size() != itemIds.size() || all.stream().anyMatch(it -> !ids.contains(it.getId()))) {
            throw new BizException("排序数据不完整，请刷新后重试");
        }
        Map<Long, PaperItem> byId = new LinkedHashMap<>();
        for (PaperItem it : all) byId.put(it.getId(), it);
        int changed = 0;
        for (int i = 0; i < itemIds.size(); i++) {
            PaperItem it = byId.get(itemIds.get(i));
            if (it == null || (it.getSortNo() != null && it.getSortNo() == i + 1)) continue;
            it.setSortNo(i + 1);
            itemMapper.updateById(it);
            changed++;
        }
        int sheets = 0;
        Long cnt = answerSheetMapper.selectCount(new LambdaQueryWrapper<AnswerSheet>()
                .eq(AnswerSheet::getPaperId, paperId)
                .eq(AnswerSheet::getDeleted, 0));
        if (cnt != null && cnt > 0) {
            sheets = regenerateSheets(paperId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changed", changed);
        out.put("sheetsRegenerated", sheets);
        return out;
    }

    /** 课号排序：纯数字按数值，其他按字典序，数字在前，空课号排末尾 */
    private static int compareCourseNo(String a, String b) {
        boolean ea = a == null || a.isBlank();
        boolean eb = b == null || b.isBlank();
        if (ea && eb) return 0;
        if (ea) return 1;
        if (eb) return -1;
        boolean na = a.matches("\\d+");
        boolean nb = b.matches("\\d+");
        if (na && nb) return new BigDecimal(a).compareTo(new BigDecimal(b));
        if (na != nb) return na ? -1 : 1;
        return a.compareTo(b);
    }

    /**
     * 生成选项重排映射：新位置 i 显示原选项 order[i]。
     * 返回 null 表示不需要重排（选项不足 2 个或恰好打回原序）。
     */
    private static String randomOptionOrder(int n) {
        if (n < 2) {
            return null;
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            order.add(i);
        }
        boolean identity = true;
        for (int attempt = 0; attempt < 5; attempt++) {
            Collections.shuffle(order);
            identity = true;
            for (int i = 0; i < n; i++) {
                if (order.get(i) != i) {
                    identity = false;
                    break;
                }
            }
            if (!identity) {
                break;
            }
        }
        if (identity) {
            return null;
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < n; i++) {
            sb.append(order.get(i));
            if (i < n - 1) {
                sb.append(',');
            }
        }
        return sb.append(']').toString();
    }

    /** 向试卷追加一道题（放到指定大题末尾） */
    @Transactional(rollbackFor = Exception.class)
    public void addItem(Long paperId, Long questionId, String qType, BigDecimal score) {
        Question q = questionMapper.selectById(questionId);
        if (q == null) {
            throw new BizException("题目不存在");
        }
        // paper_item 没有唯一约束，业务层拦住重复添加
        Long dup = itemMapper.selectCount(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .eq(PaperItem::getQuestionId, questionId));
        if (dup != null && dup > 0) {
            throw new BizException("该题目已在试卷中");
        }
        List<PaperItem> existing = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        String typeCode = qType == null || qType.isBlank()
                ? (q.getQType() == null || q.getQType().isBlank() ? QuestionType.OTHER.name() : q.getQType())
                : qType;

        // 归入同题型的大题定义（含空大题）；没有该题型的大题时新建
        PaperSection sec = findOrCreateSectionForType(paperId, typeCode);
        int maxSort = existing.stream()
                .mapToInt(i -> i.getSortNo() == null ? 0 : i.getSortNo())
                .max().orElse(0);

        PaperItem item = new PaperItem();
        item.setPaperId(paperId);
        item.setQuestionId(questionId);
        item.setSectionNo(sec.getSectionNo());
        item.setSectionName(sec.getSectionName());
        item.setQType(typeCode);
        item.setSortNo(maxSort + 1);
        item.setScore(score == null ? typeRegistry.defaultScore(typeCode) : score);
        itemMapper.insert(item);
        recalcTotal(paperId);
        // 追加后按固定题型顺序归位，保证大题顺序始终符合标准卷面
        reorderPaper(paperId);
    }

    /**
     * 题库批量加入试卷：paperId 与 newTitle 二选一（newTitle 优先，直接新建试卷）。
     * 已存在于目标试卷的题目自动跳过，不报错；返回 {paperId, added, skipped}。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> addQuestions(AddQuestionsRequest req) {
        List<Long> ids = req.getQuestionIds() == null ? List.of()
                : req.getQuestionIds().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            throw new BizException("请先勾选要加入的题目");
        }
        Paper paper;
        if (req.getNewTitle() != null && !req.getNewTitle().isBlank()) {
            paper = new Paper();
            paper.setTitle(req.getNewTitle().trim());
            paper.setSubject(req.getNewSubject());
            paper.setGrade(req.getNewGrade());
            paper.setDuration(req.getNewDuration() == null ? 90 : req.getNewDuration());
            paper.setPaperType("MANUAL");
            paper.setStatus("DRAFT");
            paper.setDeleted(0);
            paper.setQuestionCount(0);
            paper.setTotalScore(BigDecimal.ZERO);
            paperMapper.insert(paper);
        } else {
            if (req.getPaperId() == null) {
                throw new BizException("请选择目标试卷或填写新试卷标题");
            }
            paper = paperMapper.selectById(req.getPaperId());
            if (paper == null) {
                throw new BizException("目标试卷不存在");
            }
        }
        int added = 0;
        int skipped = 0;
        for (Long qid : ids) {
            Long dup = itemMapper.selectCount(new LambdaQueryWrapper<PaperItem>()
                    .eq(PaperItem::getPaperId, paper.getId())
                    .eq(PaperItem::getQuestionId, qid));
            if (dup != null && dup > 0) {
                skipped++;
                continue;
            }
            try {
                addItem(paper.getId(), qid, null, null);
                added++;
            } catch (BizException e) {
                skipped++;
            }
        }
        return Map.of("paperId", paper.getId(), "paperTitle", paper.getTitle(),
                "added", added, "skipped", skipped);
    }

    /**
     * 用题库里的另一道题替换试卷中已有的某题。
     * 保留原 paper_item 的 id、位置（sectionNo/sortNo）与分值，只把题目内容指向新题；
     * 题型变化时按标准大题顺序归位，避免同一大题里混入不同题型。
     */
    @Transactional(rollbackFor = Exception.class)
    public void replaceItem(Long itemId, Long questionId, BigDecimal score) {
        PaperItem it = itemMapper.selectById(itemId);
        if (it == null) {
            throw new BizException("题目明细不存在");
        }
        Question q = questionMapper.selectById(questionId);
        if (q == null) {
            throw new BizException("题目不存在");
        }
        Long dup = itemMapper.selectCount(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, it.getPaperId())
                .eq(PaperItem::getQuestionId, questionId)
                .ne(PaperItem::getId, itemId));
        if (dup != null && dup > 0) {
            throw new BizException("该题目已在试卷中");
        }
        String typeCode = q.getQType() == null || q.getQType().isBlank()
                ? QuestionType.OTHER.name() : q.getQType();
        PaperSection sec = findOrCreateSectionForType(it.getPaperId(), typeCode);
        it.setQuestionId(questionId);
        it.setQType(typeCode);
        it.setSectionNo(sec.getSectionNo());
        it.setSectionName(sec.getSectionName());
        if (score != null) {
            it.setScore(score);
        }
        itemMapper.updateById(it);
        recalcTotal(it.getPaperId());
        reorderPaper(it.getPaperId());
    }

    /**
     * 题目题型变更时，同步更新所有已组试卷中该题的题型快照，并重排对应试卷的大题。
     * 只处理传了新题型的保存请求，避免批量更正课号等局部更新误触发。
     */
    @Transactional(rollbackFor = Exception.class)
    public int reclassifyQuestion(Long questionId, String newQType) {
        if (questionId == null || newQType == null || newQType.isBlank()) {
            return 0;
        }
        String typeCode = newQType.trim();
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getQuestionId, questionId));
        if (items.isEmpty()) {
            return 0;
        }
        Set<Long> paperIds = new LinkedHashSet<>();
        for (PaperItem it : items) {
            paperIds.add(it.getPaperId());
        }
        // 按试卷分别找到或新建目标题型的大题定义，再归位并重排
        Map<Long, PaperSection> targetByPaper = new LinkedHashMap<>();
        for (Long paperId : paperIds) {
            targetByPaper.put(paperId, findOrCreateSectionForType(paperId, typeCode));
        }
        for (PaperItem it : items) {
            PaperSection sec = targetByPaper.get(it.getPaperId());
            if (!typeCode.equals(it.getQType()) || !Objects.equals(it.getSectionNo(), sec.getSectionNo())) {
                it.setQType(typeCode);
                it.setSectionNo(sec.getSectionNo());
                it.setSectionName(sec.getSectionName());
                itemMapper.updateById(it);
            }
        }
        for (Long paperId : paperIds) {
            reorderPaper(paperId);
        }
        return items.size();
    }

    /**
     * 把所有试卷的大题按固定顺序（填空→判断→选择→解答→实验探究→作图→计算→其他）重排，
     * 并重新生成对应的答题卡，使全局大题顺序统一。
     *
     * @return 处理过的试卷数与重新生成的答题卡数
     */
    public Map<String, Object> reorderAllSections() {
        List<Paper> papers = paperMapper.selectList(new LambdaQueryWrapper<Paper>()
                .eq(Paper::getDeleted, 0));
        int papersDone = 0;
        int sheetsRegen = 0;
        for (Paper paper : papers) {
            int n = reorderPaper(paper.getId());
            papersDone++;
            if (n > 0) {
                sheetsRegen += regenerateSheets(paper.getId());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("papers", papersDone);
        out.put("sheetsRegenerated", sheetsRegen);
        return out;
    }

    /** 找到试卷中首个指定题型的大题定义；没有则在该试卷末尾新建一个 */
    private PaperSection findOrCreateSectionForType(Long paperId, String typeCode) {
        String code = typeCode == null || typeCode.isBlank() ? QuestionType.OTHER.name() : typeCode.trim();
        List<PaperSection> secs = syncSections(paperId);
        for (PaperSection ps : secs) {
            if (code.equals(ps.getQType())) {
                return ps;
            }
        }
        PaperSection ps = new PaperSection();
        ps.setPaperId(paperId);
        ps.setSectionNo(secs.stream().mapToInt(PaperSection::getSectionNo).max().orElse(0) + 1);
        ps.setSectionName(typeRegistry.labelOf(code));
        ps.setQType(code);
        sectionMapper.insert(ps);
        return ps;
    }

    /**
     * 把单份试卷的大题按固定题型顺序重排 sectionNo（大题定义含空大题，组间按 displayOrder 递增）。
     * 自定义大题名称与空大题均保留；同名同题型的大题保持原有相对顺序。
     *
     * @return 该试卷题目数（0 表示空卷，无需处理）
     */
    @Transactional(rollbackFor = Exception.class)
    public int reorderPaper(Long paperId) {
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        if (items.isEmpty()) {
            return 0;
        }
        // 以大题定义为准（含空大题），按题型标准顺序排布
        List<PaperSection> secs = syncSections(paperId);
        secs.sort(Comparator.comparingInt((PaperSection s) ->
                typeRegistry.displayOrderOf(s.getQType()))
                .thenComparingInt(PaperSection::getSectionNo));
        Map<Integer, Integer> remap = new LinkedHashMap<>();
        for (int i = 0; i < secs.size(); i++) {
            int newNo = i + 1;
            remap.put(secs.get(i).getSectionNo(), newNo);
            if (newNo != secs.get(i).getSectionNo()) {
                secs.get(i).setSectionNo(newNo);
                sectionMapper.updateById(secs.get(i));
            }
        }
        for (PaperItem it : items) {
            Integer next = remap.get(it.getSectionNo());
            if (next == null) continue;
            PaperSection def = secs.get(next - 1);
            String name = def.getSectionName() == null || def.getSectionName().isBlank()
                    ? typeRegistry.labelOf(def.getQType()) : def.getSectionName();
            if (!Objects.equals(it.getSectionNo(), next) || !name.equals(it.getSectionName())) {
                it.setSectionNo(next);
                it.setSectionName(name);
                itemMapper.updateById(it);
            }
        }
        return items.size();
    }

    /**
     * 修改试卷中某个大题的题型与名称（仅作用于本卷该大题，不改题库题目、不影响其他试卷/题型）。
     * 大题位置与卷内小题顺序保持不变；允许作用于空大题；若已生成答题卡则同步重新排版。
     *
     * @param sectionName 可选，留空则使用新题型的标准名称
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> updateSectionType(Long paperId, Integer sectionNo,
                                                 String qType, String sectionName) {
        if (paperMapper.selectById(paperId) == null) {
            throw new BizException("试卷不存在");
        }
        if (sectionNo == null || qType == null || !typeRegistry.isValid(qType)) {
            throw new BizException("请选择有效的题型");
        }
        List<PaperSection> secs = syncSections(paperId);
        PaperSection sec = secs.stream().filter(s -> Objects.equals(s.getSectionNo(), sectionNo))
                .findFirst().orElse(null);
        if (sec == null) {
            throw new BizException("该大题不存在");
        }
        String name = sectionName == null || sectionName.isBlank()
                ? typeRegistry.labelOf(qType) : sectionName.trim();
        if (name.length() > 100) {
            throw new BizException("大题名称不能超过 100 字");
        }
        if (!qType.equals(sec.getQType()) || !name.equals(sec.getSectionName())) {
            sec.setQType(qType);
            sec.setSectionName(name);
            sectionMapper.updateById(sec);
        }
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .eq(PaperItem::getSectionNo, sectionNo));
        int updated = 0;
        for (PaperItem it : items) {
            if (!qType.equals(it.getQType()) || !name.equals(it.getSectionName())) {
                it.setQType(qType);
                it.setSectionName(name);
                itemMapper.updateById(it);
                updated++;
            }
        }
        int sheets = 0;
        Long cnt = answerSheetMapper.selectCount(new LambdaQueryWrapper<AnswerSheet>()
                .eq(AnswerSheet::getPaperId, paperId)
                .eq(AnswerSheet::getDeleted, 0));
        if (cnt != null && cnt > 0) {
            sheets = regenerateSheets(paperId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("updated", updated);
        out.put("sheetsRegenerated", sheets);
        return out;
    }

    /**
     * 在试卷末尾新增一个大题名称（允许暂时没有小题，可随后拖入其它大题的小题）。
     * 仅作用于本卷大题定义，不触碰题库题目与题型。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> addSection(Long paperId, String sectionName, String qType) {
        if (paperMapper.selectById(paperId) == null) {
            throw new BizException("试卷不存在");
        }
        String name = sectionName == null ? "" : sectionName.trim();
        if (name.isEmpty()) {
            throw new BizException("大题名称不能为空");
        }
        if (name.length() > 100) {
            throw new BizException("大题名称不能超过 100 字");
        }
        String code = qType == null || qType.isBlank() ? QuestionType.OTHER.name() : qType.trim();
        if (!typeRegistry.isValid(code)) {
            throw new BizException("请选择有效的题型");
        }
        List<PaperSection> secs = syncSections(paperId);
        int nextNo = secs.stream().mapToInt(PaperSection::getSectionNo).max().orElse(0) + 1;
        PaperSection ps = new PaperSection();
        ps.setPaperId(paperId);
        ps.setSectionNo(nextNo);
        ps.setSectionName(name);
        ps.setQType(code);
        sectionMapper.insert(ps);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sectionNo", nextNo);
        out.put("sectionName", name);
        out.put("qType", code);
        return out;
    }

    /**
     * 删除试卷中的一个大题名称：仅当该大题下没有任何小题时允许删除。
     * 删除后重新编号其余大题与小题的 sectionNo，保持连续；不触碰题库题目。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> deleteSection(Long paperId, Integer sectionNo) {
        if (paperMapper.selectById(paperId) == null) {
            throw new BizException("试卷不存在");
        }
        List<PaperSection> secs = syncSections(paperId);
        if (sectionNo == null || secs.stream().noneMatch(s -> Objects.equals(s.getSectionNo(), sectionNo))) {
            throw new BizException("该大题不存在");
        }
        Long cnt = itemMapper.selectCount(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .eq(PaperItem::getSectionNo, sectionNo));
        if (cnt != null && cnt > 0) {
            throw new BizException("该大题下还有 " + cnt + " 道小题，请先移走小题再删除大题名称");
        }
        sectionMapper.delete(new LambdaQueryWrapper<PaperSection>()
                .eq(PaperSection::getPaperId, paperId)
                .eq(PaperSection::getSectionNo, sectionNo));
        // 重新编号大题定义与小题的 sectionNo，保证连续（1..N）
        List<PaperSection> rest = sectionMapper.selectList(new LambdaQueryWrapper<PaperSection>()
                .eq(PaperSection::getPaperId, paperId)
                .orderByAsc(PaperSection::getSectionNo)
                .orderByAsc(PaperSection::getId));
        Map<Integer, Integer> remap = new LinkedHashMap<>();
        for (int i = 0; i < rest.size(); i++) {
            int newNo = i + 1;
            remap.put(rest.get(i).getSectionNo(), newNo);
            if (newNo != rest.get(i).getSectionNo()) {
                rest.get(i).setSectionNo(newNo);
                sectionMapper.updateById(rest.get(i));
            }
        }
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId));
        for (PaperItem it : items) {
            Integer next = remap.get(it.getSectionNo());
            if (next != null && !Objects.equals(it.getSectionNo(), next)) {
                it.setSectionNo(next);
                itemMapper.updateById(it);
            }
        }
        int sheets = 0;
        Long sheetCnt = answerSheetMapper.selectCount(new LambdaQueryWrapper<AnswerSheet>()
                .eq(AnswerSheet::getPaperId, paperId)
                .eq(AnswerSheet::getDeleted, 0));
        if (sheetCnt != null && sheetCnt > 0) {
            sheets = regenerateSheets(paperId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("sheetsRegenerated", sheets);
        return out;
    }

    /**
     * 把某道试卷小题拖入目标大题（可跨大题，也可在目标大题内指定插入位置）。
     * 只改 paper_item 的 sectionNo/sectionName/qType/sortNo 与两段的小题顺序，
     * 不修改题库中的题目及其题型；若已生成答题卡则同步重新排版。
     *
     * @param itemId      paper_item.id
     * @param targetSecNo 目标大题序号
     * @param index       插入到目标大题的第几个位置（0 起，null=末尾）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> moveItemToSection(Long paperId, Long itemId,
                                                 Integer targetSecNo, Integer index) {
        if (paperMapper.selectById(paperId) == null) {
            throw new BizException("试卷不存在");
        }
        PaperItem moved = itemId == null ? null : itemMapper.selectById(itemId);
        if (moved == null || !paperId.equals(moved.getPaperId())) {
            throw new BizException("题目不属于当前试卷");
        }
        List<PaperSection> secs = syncSections(paperId);
        PaperSection target = secs.stream().filter(s -> Objects.equals(s.getSectionNo(), targetSecNo))
                .findFirst().orElse(null);
        if (target == null) {
            throw new BizException("目标大题不存在");
        }
        int fromSec = moved.getSectionNo() == null ? 1 : moved.getSectionNo();
        String targetName = target.getSectionName() == null || target.getSectionName().isBlank()
                ? typeRegistry.labelOf(target.getQType()) : target.getSectionName();

        if (fromSec == targetSecNo) {
            // 同一大题内换位：沿用现有重排逻辑
            List<PaperItem> group = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                    .eq(PaperItem::getPaperId, paperId)
                    .eq(PaperItem::getSectionNo, targetSecNo)
                    .orderByAsc(PaperItem::getSortNo));
            List<Long> ids = new ArrayList<>();
            for (PaperItem it : group) ids.add(it.getId());
            if (!ids.contains(itemId)) {
                throw new BizException("题目数据异常");
            }
            ids.remove(itemId);
            int pos = index == null ? ids.size() : Math.max(0, Math.min(index, ids.size()));
            ids.add(pos, itemId);
            return reorderSectionItems(paperId, ids);
        }

        // 源大题剩余小题重排
        List<PaperItem> srcItems = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .eq(PaperItem::getSectionNo, fromSec)
                .orderByAsc(PaperItem::getSortNo));
        int sort = 0;
        for (PaperItem it : srcItems) {
            if (it.getId().equals(itemId)) continue;
            it.setSortNo(++sort);
            itemMapper.updateById(it);
        }
        // 目标大题小题按插入位置重排
        List<PaperItem> dstItems = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .eq(PaperItem::getSectionNo, targetSecNo)
                .orderByAsc(PaperItem::getSortNo));
        int pos = index == null ? dstItems.size() : Math.max(0, Math.min(index, dstItems.size()));
        dstItems.add(pos, moved);
        for (int i = 0; i < dstItems.size(); i++) {
            PaperItem it = dstItems.get(i);
            boolean isMoved = it.getId().equals(itemId);
            if (isMoved || !Objects.equals(it.getSectionName(), targetName)
                    || (it.getSortNo() == null || it.getSortNo() != i + 1)) {
                if (isMoved) {
                    // 只改所属大题与显示名，题型快照保持原值（不触碰题库题型）
                    it.setSectionNo(targetSecNo);
                    it.setSectionName(targetName);
                } else {
                    it.setSectionName(targetName);
                }
                it.setSortNo(i + 1);
                itemMapper.updateById(it);
            }
        }
        int sheets = 0;
        Long cnt = answerSheetMapper.selectCount(new LambdaQueryWrapper<AnswerSheet>()
                .eq(AnswerSheet::getPaperId, paperId)
                .eq(AnswerSheet::getDeleted, 0));
        if (cnt != null && cnt > 0) {
            sheets = regenerateSheets(paperId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changed", 1);
        out.put("sheetsRegenerated", sheets);
        return out;
    }

    /** 删除该试卷的旧答题卡，并重新生成一张，使答题卡顺序与试卷保持一致 */
    private int regenerateSheets(Long paperId) {
        List<AnswerSheet> old = answerSheetMapper.selectList(new LambdaQueryWrapper<AnswerSheet>()
                .eq(AnswerSheet::getPaperId, paperId)
                .eq(AnswerSheet::getDeleted, 0));
        for (AnswerSheet s : old) {
            answerSheetMapper.deleteById(s.getId());
        }
        answerSheetService.generate(paperId, null);
        return 1;
    }

    // ---------------- 试卷备份与恢复 ----------------

    /** 导出试卷备份 ZIP：paper.json + images/（含题目全文与卷面结构） */
    public byte[] exportBackup(Long paperId) {
        Map<String, Object> d = detail(paperId);
        Paper paper = (Paper) d.get("paper");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) d.get("items");
        List<Map<String, Object>> questions = new ArrayList<>();
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, String> imageRefs = new LinkedHashMap<>();
        Map<String, Path> imageFiles = new LinkedHashMap<>();
        Path root = Paths.get(storageRoot).toAbsolutePath().normalize();

        for (Map<String, Object> row : rows) {
            PaperItem it = (PaperItem) row.get("item");
            Question q = (Question) row.get("question");
            if (it == null || q == null) continue;
            Map<String, Object> qm = new LinkedHashMap<>();
            qm.put("refId", String.valueOf(q.getId()));
            qm.put("qNo", q.getQNo());
            qm.put("qType", q.getQType());
            qm.put("sectionOrder", q.getSectionOrder());
            qm.put("sectionTitle", q.getSectionTitle());
            qm.put("courseNo", q.getCourseNo());
            qm.put("seq", q.getSeq());
            qm.put("stem", q.getStem());
            qm.put("options", q.getOptions());
            qm.put("answer", q.getAnswer());
            qm.put("analysis", q.getAnalysis());
            qm.put("difficulty", q.getDifficulty());
            qm.put("score", q.getScore());
            qm.put("subject", q.getSubject());
            qm.put("grade", q.getGrade());
            qm.put("knowledge", q.getKnowledge());
            qm.put("imagePath", collectImages(q.getImagePath(), root, imageRefs, imageFiles));
            questions.add(qm);

            Map<String, Object> im = new LinkedHashMap<>();
            im.put("questionRef", String.valueOf(q.getId()));
            im.put("sectionNo", it.getSectionNo());
            im.put("sectionName", it.getSectionName());
            im.put("qType", it.getQType());
            im.put("sortNo", it.getSortNo());
            im.put("score", it.getScore());
            im.put("optionOrder", it.getOptionOrder());
            items.add(im);
        }

        Map<String, Object> pm = new LinkedHashMap<>();
        pm.put("title", paper.getTitle());
        pm.put("subject", paper.getSubject());
        pm.put("grade", paper.getGrade());
        pm.put("duration", paper.getDuration());
        pm.put("paperType", paper.getPaperType());
        pm.put("status", paper.getStatus());
        pm.put("remark", paper.getRemark());
        pm.put("totalScore", paper.getTotalScore());
        pm.put("questionCount", paper.getQuestionCount());

        List<Map<String, Object>> sections = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sectionList = (List<Map<String, Object>>) d.get("sectionList");
        for (Map<String, Object> sm : sectionList) {
            Map<String, Object> copy = new LinkedHashMap<>();
            copy.put("sectionNo", sm.get("sectionNo"));
            copy.put("sectionName", sm.get("sectionName"));
            copy.put("qType", sm.get("qType"));
            sections.add(copy);
        }

        Map<String, Object> backup = new LinkedHashMap<>();
        backup.put("format", "examscan-paper-backup");
        backup.put("version", 1);
        backup.put("exportedAt", LocalDateTime.now().toString());
        backup.put("paper", pm);
        backup.put("sections", sections);
        backup.put("questions", questions);
        backup.put("items", items);
        backup.put("imageRefs", imageRefs);

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.putNextEntry(new ZipEntry("paper.json"));
            zos.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(backup));
            zos.closeEntry();
            for (Map.Entry<String, Path> e : imageFiles.entrySet()) {
                String entry = imageRefs.get(e.getKey());
                if (entry == null || !Files.isRegularFile(e.getValue())) continue;
                zos.putNextEntry(new ZipEntry(entry));
                Files.copy(e.getValue(), zos);
                zos.closeEntry();
            }
        } catch (Exception e) {
            throw new BizException("生成备份失败: " + e.getMessage());
        }
        return bos.toByteArray();
    }

    /** 把题图路径换成备份包内的引用标记，并把真实文件登记到 ZIP */
    private String collectImages(String imagePath, Path root,
                                 Map<String, String> refs, Map<String, Path> files) {
        if (imagePath == null || imagePath.isBlank()) return null;
        List<String> tokens = new ArrayList<>();
        for (String s : imagePath.split(",")) {
            String t = s.trim();
            if (t.isEmpty()) continue;
            Path p;
            if (t.startsWith("/files/")) {
                p = root.resolve(t.substring("/files/".length()).replace('\\', '/')).normalize();
                if (!p.startsWith(root)) continue;
            } else {
                p = Paths.get(t).toAbsolutePath().normalize();
            }
            if (!Files.isRegularFile(p)) continue;
            String token = "img" + (files.size() + 1);
            files.put(token, p);
            refs.put(token, "images/" + token + "_" + safeFileName(p.getFileName().toString()));
            tokens.add(token);
        }
        return tokens.isEmpty() ? null : String.join(",", tokens);
    }

    private String safeFileName(String n) {
        return (n == null || n.isBlank() ? "image" : n).replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** 从备份 ZIP 导入为一份新试卷（题目新建，不覆盖原试卷） */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> importBackup(byte[] bytes) {
        Map<String, Object> backup = null;
        Map<String, byte[]> images = new HashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                if ("paper.json".equals(name)) {
                    backup = json.readValue(zis.readAllBytes(), new TypeReference<Map<String, Object>>() {});
                } else if (name.startsWith("images/")) {
                    images.put(name, zis.readAllBytes());
                }
            }
        } catch (Exception e) {
            throw new BizException("备份文件解析失败: " + e.getMessage());
        }
        if (backup == null || !"examscan-paper-backup".equals(str(backup.get("format")))) {
            throw new BizException("不是有效的试卷备份文件");
        }
        Map<String, Object> pm = asMap(backup.get("paper"));
        List<Map<String, Object>> qs = asMapList(backup.get("questions"));
        List<Map<String, Object>> its = asMapList(backup.get("items"));
        if (qs.isEmpty()) throw new BizException("备份中没有题目");

        Paper p = new Paper();
        String title = str(pm.get("title"));
        p.setTitle((title == null || title.isBlank() ? "导入试卷" : title) + "（导入）");
        p.setSubject(str(pm.get("subject")));
        p.setGrade(str(pm.get("grade")));
        p.setDuration(intVal(pm.get("duration"), 90));
        p.setPaperType("MANUAL"); // 备份中的 AUTO 配置指向旧题 ID，导入后按手动卷处理
        p.setStatus("DRAFT");
        p.setRemark(str(pm.get("remark")));
        p.setQuestionCount(0);
        p.setTotalScore(BigDecimal.ZERO);
        p.setDeleted(0);
        paperMapper.insert(p);

        // 恢复大题定义（含空大题）；旧备份没有 sections 字段时由 syncSections 从明细补齐
        for (Map<String, Object> sm : asMapList(backup.get("sections"))) {
            PaperSection ps = new PaperSection();
            ps.setPaperId(p.getId());
            ps.setSectionNo(intVal(sm.get("sectionNo"), 1));
            ps.setSectionName(str(sm.get("sectionName")));
            ps.setQType(str(sm.get("qType")));
            sectionMapper.insert(ps);
        }
        syncSections(p.getId());

        Map<String, String> refs = asStringMap(backup.get("imageRefs"));
        Path root = Paths.get(storageRoot).toAbsolutePath().normalize();
        String relDir = "backup/" + UUID.randomUUID();
        Path dir = root.resolve(relDir).normalize();
        if (!dir.startsWith(root)) throw new BizException("备份图片目录非法");
        AtomicInteger imageCount = new AtomicInteger();
        Map<String, Long> refMap = new HashMap<>();

        for (Map<String, Object> qm : qs) {
            String stem = str(qm.get("stem"));
            if (stem == null || stem.isBlank()) continue;
            Question q = new Question();
            q.setQNo(str(qm.get("qNo")));
            q.setQType(str(qm.get("qType")));
            q.setSectionOrder(intVal(qm.get("sectionOrder"), 0));
            q.setSectionTitle(str(qm.get("sectionTitle")));
            q.setCourseNo(str(qm.get("courseNo")));
            q.setSeq(intVal(qm.get("seq"), 0));
            q.setStem(stem);
            q.setOptions(str(qm.get("options")));
            q.setAnswer(str(qm.get("answer")));
            q.setAnalysis(str(qm.get("analysis")));
            q.setDifficulty(intVal(qm.get("difficulty"), 0));
            q.setScore(dec(qm.get("score")));
            q.setSubject(str(qm.get("subject")));
            q.setGrade(str(qm.get("grade")));
            q.setKnowledge(str(qm.get("knowledge")));
            String imagePath = restoreImages(str(qm.get("imagePath")), refs, images, dir, relDir, imageCount);
            q.setImagePath(imagePath);
            q.setHasImage(imagePath == null || imagePath.isBlank() ? 0 : 1);
            q.setSource("BACKUP");
            q.setStatus("NORMAL");
            q.setDeleted(0);
            questionMapper.insert(q);
            String oldRef = str(qm.get("refId"));
            if (oldRef != null) refMap.put(oldRef, q.getId());
        }

        int count = 0;
        for (Map<String, Object> im : its) {
            Long qid = refMap.get(str(im.get("questionRef")));
            if (qid == null) continue;
            PaperItem it = new PaperItem();
            it.setPaperId(p.getId());
            it.setQuestionId(qid);
            it.setSectionNo(intVal(im.get("sectionNo"), 1));
            it.setSectionName(str(im.get("sectionName")));
            it.setQType(str(im.get("qType")));
            it.setSortNo(intVal(im.get("sortNo"), count + 1));
            it.setScore(dec(im.get("score")));
            it.setOptionOrder(str(im.get("optionOrder")));
            itemMapper.insert(it);
            count++;
        }
        BigDecimal total = recalcTotal(p.getId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", p.getId());
        out.put("paperTitle", p.getTitle());
        out.put("questionCount", count);
        out.put("totalScore", total);
        out.put("importedImages", imageCount.get());
        return out;
    }

    /** 把备份中的 imgN 引用还原为服务器文件，返回逗号分隔的 /files/... 路径 */
    private String restoreImages(String paths, Map<String, String> refs, Map<String, byte[]> images,
                                 Path dir, String relDir, AtomicInteger counter) {
        if (paths == null || paths.isBlank()) return null;
        List<String> out = new ArrayList<>();
        for (String token : paths.split(",")) {
            String entry = refs.get(token.trim());
            if (entry == null) continue;
            byte[] data = images.get(entry);
            if (data == null) continue;
            try {
                if (!Files.isDirectory(dir)) Files.createDirectories(dir);
                String name = UUID.randomUUID() + "_" + safeFileName(Paths.get(entry).getFileName().toString());
                Files.write(dir.resolve(name), data);
                out.add("/files/" + relDir + "/" + name);
                counter.incrementAndGet();
            } catch (Exception e) {
                log.warn("备份题图写入失败 {}: {}", entry, e.getMessage());
            }
        }
        return out.isEmpty() ? null : String.join(",", out);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : Map.of();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asMapList(Object v) {
        if (!(v instanceof List<?> list)) return List.of();
        return list.stream().filter(x -> x instanceof Map).map(x -> (Map<String, Object>) x)
                .collect(Collectors.toList());
    }

    private Map<String, String> asStringMap(Object v) {
        Map<String, String> out = new LinkedHashMap<>();
        asMap(v).forEach((k, val) -> out.put(k, str(val)));
        return out;
    }

    private String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private Integer intVal(Object v, int def) {
        if (v == null || String.valueOf(v).isBlank()) return def;
        try {
            return Integer.valueOf(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private BigDecimal dec(Object v) {
        if (v == null || String.valueOf(v).isBlank()) return null;
        try {
            return new BigDecimal(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public void deletePaper(Long paperId) {
        paperMapper.deleteById(paperId);
        itemMapper.delete(new LambdaQueryWrapper<PaperItem>().eq(PaperItem::getPaperId, paperId));
        sectionMapper.delete(new LambdaQueryWrapper<PaperSection>().eq(PaperSection::getPaperId, paperId));
    }
}
