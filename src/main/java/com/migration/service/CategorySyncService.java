package com.migration.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.migration.entity.KilimallCategory;
import com.migration.repository.KilimallCategoryRepository;
import com.migration.upload.TokenManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Kilimall分类同步服务 - 从本地文件或API获取分类数据并保存到数据库
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CategorySyncService {

    private final KilimallCategoryRepository categoryRepository;
    private final TokenManager tokenManager;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final String KILIMALL_API_BASE = "https://seller-api.kilimall.ke";
    private static final String LOCAL_CATEGORY_FILE = "分类.js";

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build();

    /**
     * 同步Kilimall分类数据 - 优先从classpath读取，然后尝试本地文件
     */
    public SyncResult syncCategories() {
        // 1. 先尝试从classpath读取（打包在jar里的）
        try {
            ClassPathResource resource = new ClassPathResource("分类.js");
            if (resource.exists()) {
                log.info("从classpath读取分类文件");
                try (InputStream is = resource.getInputStream()) {
                    String content = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                    return importFromContent(content);
                }
            }
        } catch (Exception e) {
            log.warn("从classpath读取分类文件失败: {}", e.getMessage());
        }
        
        // 2. 尝试多个可能的本地路径
        String[] possiblePaths = {
            "分类.js",                    // 当前目录
            "../分类.js",                 // 上级目录（java目录的上级）
            "../../分类.js",              // 再上一级
            System.getProperty("user.dir") + "/分类.js",
            System.getProperty("user.dir") + "/../分类.js"
        };
        
        log.info("当前工作目录: {}", System.getProperty("user.dir"));
        
        for (String path : possiblePaths) {
            File localFile = new File(path);
            log.info("检查文件: {} -> 存在: {}", localFile.getAbsolutePath(), localFile.exists());
            if (localFile.exists()) {
                log.info("发现本地分类文件: {}", localFile.getAbsolutePath());
                return importFromLocalFile(localFile);
            }
        }

        log.warn("未找到本地分类文件，尝试从API获取");
        // 本地文件不存在，从API获取
        return syncFromApi();
    }
    
    /**
     * 从内容字符串导入分类
     */
    private SyncResult importFromContent(String content) {
        try {
            log.info("开始导入Kilimall分类...");
            
            JsonNode json = objectMapper.readTree(content);

            if (!json.has("data") || !json.get("data").has("categories")) {
                return new SyncResult(false, "文件格式错误", 0);
            }

            JsonNode categoriesNode = json.get("data").get("categories");
            if (!categoriesNode.isArray()) {
                return new SyncResult(false, "分类数据格式错误", 0);
            }

            // 解析为扁平列表 - 使用"sub"字段
            List<KilimallCategory> flatCategories = new ArrayList<>();
            for (JsonNode category : categoriesNode) {
                parseCategoryFromFile(category, 1, null, new ArrayList<>(), flatCategories);
            }

            // 清空旧数据并保存新数据
            categoryRepository.deleteAll();
            categoryRepository.saveAll(flatCategories);

            log.info("导入完成，共导入 {} 个分类", flatCategories.size());
            return new SyncResult(true, "导入成功", flatCategories.size());
        } catch (Exception e) {
            log.error("导入分类失败: {}", e.getMessage());
            return new SyncResult(false, "导入失败: " + e.getMessage(), 0);
        }
    }

    /**
     * 从本地文件导入分类
     */
    private SyncResult importFromLocalFile(File file) {
        try {
            log.info("开始从本地文件导入Kilimall分类...");
            
            String content = Files.readString(file.toPath());
            return importFromContent(content);

        } catch (Exception e) {
            log.error("从本地文件导入失败", e);
            return new SyncResult(false, "导入异常: " + e.getMessage(), 0);
        }
    }

    /**
     * 解析本地文件中的分类（使用"sub"字段）
     */
    private void parseCategoryFromFile(JsonNode category, int level, String parentId,
            List<String> parentPath, List<KilimallCategory> result) {

        String catId = category.has("id") ? category.get("id").asText() : null;
        String catName = category.has("name") ? category.get("name").asText() : "未知分类";

        if (catId == null) return;

        // 构建完整路径
        List<String> currentPath = new ArrayList<>(parentPath);
        currentPath.add(catName);
        String fullPath = String.join(" > ", currentPath);

        // 创建分类实体
        KilimallCategory entity = new KilimallCategory();
        entity.setCategoryId(catId);
        entity.setName(catName);
        entity.setFullPath(fullPath);
        entity.setLevel(level);
        entity.setParentId(parentId);
        result.add(entity);

        // 递归处理子分类 - 本地文件使用"sub"字段
        JsonNode children = category.get("sub");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                parseCategoryFromFile(child, level + 1, catId, currentPath, result);
            }
        }
    }

    /**
     * 从API同步分类数据
     */
    private SyncResult syncFromApi() {
        try {
            String token = tokenManager.getToken();
            if (token == null) {
                return new SyncResult(false, "未登录，请先登录（或将分类.js文件放到项目根目录）", 0);
            }

            log.info("开始从API同步Kilimall分类数据...");

            String nonce = String.valueOf(System.currentTimeMillis());
            Request request = new Request.Builder()
                    .url(KILIMALL_API_BASE + "/categories?regionId=6")
                    .header("AccessToken", token)
                    .header("Request-Nonce", nonce)
                    .header("kili-language", "zh")
                    .header("Origin", "https://seller.kilimall.ke")
                    .header("Referer", "https://seller.kilimall.ke/")
                    .get()
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) {
                    return new SyncResult(false, "API请求失败: " + response.code(), 0);
                }

                String respBody = response.body().string();
                JsonNode json = objectMapper.readTree(respBody);

                if (!json.has("code") || json.get("code").asInt() != 0) {
                    String msg = json.has("msg") ? json.get("msg").asText() : "未知错误";
                    return new SyncResult(false, "API返回错误: " + msg, 0);
                }

                JsonNode data = json.get("data");
                JsonNode categoriesNode = data.get("categories");

                if (categoriesNode == null || !categoriesNode.isArray()) {
                    return new SyncResult(false, "分类数据格式错误", 0);
                }

                // 解析为扁平列表 - API使用"children"字段
                List<KilimallCategory> flatCategories = new ArrayList<>();
                for (JsonNode category : categoriesNode) {
                    parseCategoryRecursive(category, 1, null, new ArrayList<>(), flatCategories);
                }

                categoryRepository.deleteAll();
                categoryRepository.saveAll(flatCategories);

                log.info("从API同步完成，共同步 {} 个分类", flatCategories.size());
                return new SyncResult(true, "从API同步成功", flatCategories.size());
            }

        } catch (Exception e) {
            log.error("从API同步分类失败", e);
            return new SyncResult(false, "同步异常: " + e.getMessage(), 0);
        }
    }

    /**
     * 递归解析分类树
     */
    private void parseCategoryRecursive(JsonNode category, int level, String parentId, 
            List<String> parentPath, List<KilimallCategory> result) {
        
        String catId = category.has("id") ? category.get("id").asText() : null;
        String catName = category.has("name") ? category.get("name").asText() : "未知分类";

        if (catId == null) return;

        // 构建完整路径
        List<String> currentPath = new ArrayList<>(parentPath);
        currentPath.add(catName);
        String fullPath = String.join(" > ", currentPath);

        // 创建分类实体
        KilimallCategory entity = new KilimallCategory();
        entity.setCategoryId(catId);
        entity.setName(catName);
        entity.setFullPath(fullPath);
        entity.setLevel(level);
        entity.setParentId(parentId);
        result.add(entity);

        // 递归处理子分类
        JsonNode children = category.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                parseCategoryRecursive(child, level + 1, catId, currentPath, result);
            }
        }
    }

    /**
     * 获取当前分类数量
     */
    public long getCategoryCount() {
        return categoryRepository.count();
    }

    /**
     * 同步结果
     */
    public record SyncResult(boolean success, String message, int count) {}
}
