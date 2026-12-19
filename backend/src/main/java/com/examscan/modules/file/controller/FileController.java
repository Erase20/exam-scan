package com.examscan.modules.file.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.examscan.common.BizException;
import com.examscan.common.R;
import com.examscan.modules.question.entity.Question;
import com.examscan.modules.question.mapper.QuestionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通用附件上传：目前用于题目配图（单题编辑时替换/新增图片）。
 * 文件落到 storage/attachment/yyyyMM/，通过 /files/** 直接访问。
 */
@Slf4j
@RequiredArgsConstructor
@RestController
@RequestMapping("/api/file")
public class FileController {

    private static final Set<String> IMAGE_EXT = Set.of(".png", ".jpg", ".jpeg", ".gif", ".bmp");
    private static final Pattern URL_PATTERN = Pattern.compile(
            "^/files/attachment/(\\d{6})/([0-9a-f]{32}\\.(png|jpg|jpeg|gif|bmp))$");

    private final QuestionMapper questionMapper;

    @Value("${exam-scan.storage.root:./data/storage}")
    private String storageRoot;

    @PostMapping("/upload")
    public R<Map<String, Object>> upload(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BizException("请选择要上传的图片");
        }
        String original = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String ext = extOf(original);
        if (!IMAGE_EXT.contains(ext)) {
            throw new BizException("仅支持 png / jpg / jpeg / gif / bmp 图片");
        }
        try {
            byte[] bytes = file.getBytes();
            BufferedImage bi = ImageIO.read(new ByteArrayInputStream(bytes));
            if (bi == null || bi.getWidth() <= 0 || bi.getHeight() <= 0) {
                throw new BizException("文件不是有效图片");
            }
            String month = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
            Path dir = Paths.get(storageRoot).toAbsolutePath().normalize()
                    .resolve("attachment").resolve(month);
            Files.createDirectories(dir);
            String name = UUID.randomUUID().toString().replace("-", "") + ext;
            Files.write(dir.resolve(name), bytes);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("url", "/files/attachment/" + month + "/" + name);
            m.put("name", name);
            m.put("width", bi.getWidth());
            m.put("height", bi.getHeight());
            m.put("size", bytes.length);
            return R.ok(m);
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.error("图片上传失败", e);
            throw new BizException("图片上传失败：" + e.getMessage());
        }
    }

    /** 删除已移除的题目配图；仍被其他题目引用时跳过，避免误删共享图片 */
    @PostMapping("/delete")
    public R<Map<String, Object>> delete(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("urls");
        List<String> deleted = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        if (raw instanceof Iterable<?> it) {
            for (Object o : it) {
                if (o == null) continue;
                String url = String.valueOf(o).trim();
                Matcher m = URL_PATTERN.matcher(url);
                if (!m.matches()) {
                    skipped.add(url);
                    continue;
                }
                Long refs = questionMapper.selectCount(new LambdaQueryWrapper<Question>()
                        .like(Question::getImagePath, url));
                if (refs != null && refs > 0) {
                    skipped.add(url);
                    continue;
                }
                try {
                    Path base = Paths.get(storageRoot).toAbsolutePath().normalize().resolve("attachment");
                    Path file = base.resolve(m.group(1)).resolve(m.group(2)).normalize();
                    if (!file.startsWith(base) || !Files.deleteIfExists(file)) {
                        skipped.add(url);
                    } else {
                        deleted.add(url);
                    }
                } catch (Exception e) {
                    log.warn("删除配图失败 {}: {}", url, e.getMessage());
                    skipped.add(url);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", deleted);
        out.put("skipped", skipped);
        return R.ok(out);
    }

    private static String extOf(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i).toLowerCase(Locale.ROOT);
    }
}
