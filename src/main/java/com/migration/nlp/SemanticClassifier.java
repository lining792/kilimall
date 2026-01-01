package com.migration.nlp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.migration.entity.KilimallCategory;
import com.migration.repository.KilimallCategoryRepository;
import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 语义分类器 - 基于通义千问大模型进行商品分类
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SemanticClassifier {

    private final KilimallCategoryRepository categoryRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${dashscope.api-key:}")
    private String apiKey;

    @Value("${migration.nlp.top-k:3}")
    private int topK;

    private static final String QWEN_API_URL = "https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation";

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build();

    private List<KilimallCategory> categories = new ArrayList<>();
    private Map<String, KilimallCategory> categoryMap = new HashMap<>();
    private boolean initialized = false;

    @PostConstruct
    public void initialize() {
        try {
            log.info("开始初始化语义分类器...");
            loadCategories();
            initialized = true;
            log.info("语义分类器初始化完成，使用通义千问大模型");
        } catch (Exception e) {
            log.error("初始化语义分类器失败", e);
            initialized = true;
        }
    }

    private void loadCategories() {
        List<KilimallCategory> allCategories = categoryRepository.findAll();
        
        if (allCategories.isEmpty()) {
            log.warn("数据库中没有Kilimall分类数据，请先同步分类");
            return;
        }

        log.info("数据库中共 {} 个分类", allCategories.size());
        
        Set<String> parentIds = allCategories.stream()
                .map(KilimallCategory::getParentId)
                .filter(pid -> pid != null && !pid.isEmpty())
                .collect(Collectors.toSet());
        
        categories = allCategories.stream()
                .filter(c -> !parentIds.contains(c.getCategoryId()))
                .collect(Collectors.toList());
        
        // 建立ID到分类的映射
        for (KilimallCategory cat : categories) {
            categoryMap.put(cat.getCategoryId(), cat);
        }
        
        log.info("过滤后 {} 个叶子分类用于匹配", categories.size());
    }
    
    public void reload() {
        log.info("重新加载分类数据...");
        initialized = false;
        categories.clear();
        categoryMap.clear();
        loadCategories();
        initialized = true;
    }

    public List<ClassifyResult> classify(String productTitle) {
        if (categories.isEmpty()) {
            log.warn("没有分类数据");
            return Collections.emptyList();
        }
        
        // 优先使用大模型分类
        if (apiKey != null && !apiKey.isEmpty()) {
            try {
                ClassifyResult result = classifyByLLM(productTitle);
                if (result != null) {
                    return Collections.singletonList(result);
                }
            } catch (Exception e) {
                log.warn("大模型分类失败，使用关键词匹配: {}", e.getMessage());
            }
        }
        
        // 备用：关键词匹配
        return classifyByKeyword(productTitle);
    }

    /**
     * 使用通义千问大模型进行分类
     */
    private ClassifyResult classifyByLLM(String productTitle) throws Exception {
        // 先用关键词预筛选，减少候选分类数量
        List<KilimallCategory> candidates = preFilterCategories(productTitle);
        if (candidates.isEmpty()) {
            candidates = categories.subList(0, Math.min(100, categories.size()));
        }
        
        // 构建分类选项（最多50个）
        StringBuilder categoryOptions = new StringBuilder();
        List<KilimallCategory> finalCandidates = candidates.subList(0, Math.min(50, candidates.size()));
        for (int i = 0; i < finalCandidates.size(); i++) {
            KilimallCategory cat = finalCandidates.get(i);
            categoryOptions.append(String.format("%d. [%s] %s\n", i + 1, cat.getCategoryId(), cat.getFullPath()));
        }
        
        // 构建prompt
        String prompt = String.format(
            "你是一个电商商品分类专家。请根据商品标题，从下面的分类列表中选择最合适的一个分类。\n\n" +
            "商品标题：%s\n\n" +
            "分类列表：\n%s\n" +
            "重要：你必须从上面的列表中选择一个最接近的分类，即使不是完全匹配也要选择最相关的。\n" +
            "只返回分类ID数字，不要返回任何其他内容。例如：3596",
            productTitle,
            categoryOptions.toString()
        );
        
        // 调用API
        ObjectNode requestBody = objectMapper.createObjectNode();
        requestBody.put("model", "qwen-turbo");
        
        ObjectNode input = objectMapper.createObjectNode();
        ArrayNode messages = objectMapper.createArrayNode();
        ObjectNode userMsg = objectMapper.createObjectNode();
        userMsg.put("role", "user");
        userMsg.put("content", prompt);
        messages.add(userMsg);
        input.set("messages", messages);
        requestBody.set("input", input);
        
        ObjectNode parameters = objectMapper.createObjectNode();
        parameters.put("max_tokens", 20);
        parameters.put("temperature", 0.1f);
        requestBody.set("parameters", parameters);

        Request request = new Request.Builder()
                .url(QWEN_API_URL)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .post(RequestBody.create(objectMapper.writeValueAsString(requestBody), 
                        MediaType.parse("application/json")))
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            String respBody = response.body() != null ? response.body().string() : "";
            
            if (!response.isSuccessful()) {
                log.error("通义千问API错误: {} - {}", response.code(), respBody);
                return null;
            }

            JsonNode json = objectMapper.readTree(respBody);
            JsonNode output = json.get("output");
            if (output != null && output.has("text")) {
                String resultText = output.get("text").asText().trim();
                // 提取分类ID
                String categoryId = extractCategoryId(resultText);
                
                if (categoryId != null && categoryMap.containsKey(categoryId)) {
                    KilimallCategory cat = categoryMap.get(categoryId);
                    log.info("大模型分类: {} -> {} (ID: {})", 
                            productTitle.substring(0, Math.min(40, productTitle.length())),
                            cat.getFullPath(), categoryId);
                    return new ClassifyResult(cat.getCategoryId(), cat.getName(), 
                            cat.getFullPath(), cat.getLevel(), 0.95);
                }
            }
            
            log.warn("大模型返回结果无法解析: {}", respBody);
            return null;
        }
    }
    
    /**
     * 预筛选分类（基于关键词）
     */
    private List<KilimallCategory> preFilterCategories(String productTitle) {
        String titleLower = productTitle.toLowerCase();
        List<KilimallCategory> filtered = new ArrayList<>();
        
        // 定义关键词到分类路径的映射
        Map<String, List<String>> keywordMap = new HashMap<>();
        // 内衣
        keywordMap.put("bra", Arrays.asList("underwear", "lingerie", "bra", "intimates", "women"));
        keywordMap.put("underwear", Arrays.asList("underwear", "lingerie", "intimates"));
        keywordMap.put("panties", Arrays.asList("underwear", "lingerie", "intimates", "panties"));
        keywordMap.put("briefs", Arrays.asList("underwear", "lingerie", "intimates", "men"));
        // 服装
        keywordMap.put("dress", Arrays.asList("dress", "women", "clothing", "dresses"));
        keywordMap.put("shirt", Arrays.asList("shirt", "top", "clothing", "blouse"));
        keywordMap.put("blouse", Arrays.asList("blouse", "top", "women", "clothing"));
        keywordMap.put("pants", Arrays.asList("pants", "trousers", "jeans", "bottoms"));
        keywordMap.put("jeans", Arrays.asList("jeans", "pants", "denim"));
        keywordMap.put("skirt", Arrays.asList("skirt", "women", "clothing", "bottoms"));
        keywordMap.put("jacket", Arrays.asList("jacket", "coat", "outerwear"));
        keywordMap.put("coat", Arrays.asList("coat", "jacket", "outerwear"));
        keywordMap.put("sweater", Arrays.asList("sweater", "knitwear", "top"));
        keywordMap.put("hoodie", Arrays.asList("hoodie", "sweatshirt", "top"));
        keywordMap.put("t-shirt", Arrays.asList("t-shirt", "tshirt", "top", "clothing"));
        keywordMap.put("suit", Arrays.asList("suit", "blazer", "formal"));
        // 鞋包
        keywordMap.put("shoes", Arrays.asList("shoes", "footwear", "sneaker", "boots"));
        keywordMap.put("sneaker", Arrays.asList("sneaker", "shoes", "sports"));
        keywordMap.put("boots", Arrays.asList("boots", "shoes", "footwear"));
        keywordMap.put("sandal", Arrays.asList("sandal", "shoes", "footwear"));
        keywordMap.put("heel", Arrays.asList("heel", "shoes", "women", "pumps"));
        keywordMap.put("bag", Arrays.asList("bag", "handbag", "backpack", "bags"));
        keywordMap.put("backpack", Arrays.asList("backpack", "bag", "bags"));
        keywordMap.put("wallet", Arrays.asList("wallet", "purse", "bags"));
        // 配饰
        keywordMap.put("watch", Arrays.asList("watch", "watches", "accessories"));
        keywordMap.put("jewelry", Arrays.asList("jewelry", "necklace", "bracelet", "earring", "ring"));
        keywordMap.put("necklace", Arrays.asList("necklace", "jewelry", "accessories"));
        keywordMap.put("bracelet", Arrays.asList("bracelet", "jewelry", "accessories"));
        keywordMap.put("earring", Arrays.asList("earring", "jewelry", "accessories"));
        keywordMap.put("ring", Arrays.asList("ring", "jewelry", "accessories"));
        keywordMap.put("sunglasses", Arrays.asList("sunglasses", "glasses", "eyewear"));
        keywordMap.put("hat", Arrays.asList("hat", "cap", "accessories"));
        keywordMap.put("scarf", Arrays.asList("scarf", "accessories"));
        keywordMap.put("belt", Arrays.asList("belt", "accessories"));
        // 电子产品
        keywordMap.put("phone", Arrays.asList("phone", "mobile", "smartphone", "electronics"));
        keywordMap.put("earphone", Arrays.asList("earphone", "headphone", "audio", "electronics"));
        keywordMap.put("headphone", Arrays.asList("headphone", "earphone", "audio"));
        keywordMap.put("speaker", Arrays.asList("speaker", "audio", "electronics"));
        keywordMap.put("charger", Arrays.asList("charger", "cable", "accessories", "electronics"));
        keywordMap.put("cable", Arrays.asList("cable", "charger", "accessories"));
        keywordMap.put("case", Arrays.asList("case", "cover", "phone", "accessories"));
        keywordMap.put("laptop", Arrays.asList("laptop", "computer", "electronics"));
        keywordMap.put("tablet", Arrays.asList("tablet", "electronics"));
        keywordMap.put("camera", Arrays.asList("camera", "photography", "electronics"));
        // 美妆
        keywordMap.put("beauty", Arrays.asList("beauty", "makeup", "cosmetic", "skincare"));
        keywordMap.put("makeup", Arrays.asList("makeup", "cosmetic", "beauty"));
        keywordMap.put("lipstick", Arrays.asList("lipstick", "makeup", "cosmetic", "lips"));
        keywordMap.put("foundation", Arrays.asList("foundation", "makeup", "face"));
        keywordMap.put("mascara", Arrays.asList("mascara", "makeup", "eye"));
        keywordMap.put("perfume", Arrays.asList("perfume", "fragrance", "beauty"));
        keywordMap.put("skincare", Arrays.asList("skincare", "beauty", "face", "cream"));
        keywordMap.put("cream", Arrays.asList("cream", "skincare", "lotion"));
        keywordMap.put("serum", Arrays.asList("serum", "skincare", "beauty"));
        // 假发
        keywordMap.put("wig", Arrays.asList("wig", "hair", "extension"));
        keywordMap.put("hair", Arrays.asList("hair", "wig", "extension"));
        // 家居
        keywordMap.put("bedding", Arrays.asList("bedding", "bed", "home", "sheet"));
        keywordMap.put("pillow", Arrays.asList("pillow", "bedding", "home"));
        keywordMap.put("curtain", Arrays.asList("curtain", "home", "decor"));
        keywordMap.put("towel", Arrays.asList("towel", "bath", "home"));
        keywordMap.put("lamp", Arrays.asList("lamp", "light", "home", "lighting"));
        keywordMap.put("kitchen", Arrays.asList("kitchen", "home", "cookware"));
        // 运动
        keywordMap.put("sports", Arrays.asList("sports", "fitness", "gym", "athletic"));
        keywordMap.put("yoga", Arrays.asList("yoga", "sports", "fitness"));
        keywordMap.put("gym", Arrays.asList("gym", "fitness", "sports"));
        // 玩具
        keywordMap.put("toy", Arrays.asList("toy", "toys", "kids", "children"));
        keywordMap.put("game", Arrays.asList("game", "gaming", "toys"));
        
        // 找出匹配的关键词
        Set<String> matchedPaths = new HashSet<>();
        for (Map.Entry<String, List<String>> entry : keywordMap.entrySet()) {
            if (titleLower.contains(entry.getKey())) {
                matchedPaths.addAll(entry.getValue());
            }
        }
        
        // 筛选分类
        for (KilimallCategory cat : categories) {
            String pathLower = cat.getFullPath().toLowerCase();
            for (String path : matchedPaths) {
                if (pathLower.contains(path)) {
                    filtered.add(cat);
                    break;
                }
            }
        }
        
        log.debug("预筛选: {} -> {} 个候选分类", productTitle.substring(0, Math.min(30, productTitle.length())), filtered.size());
        return filtered;
    }
    
    /**
     * 从返回文本中提取分类ID
     */
    private String extractCategoryId(String text) {
        // 尝试直接匹配数字
        String cleaned = text.replaceAll("[^0-9]", "");
        if (!cleaned.isEmpty() && categoryMap.containsKey(cleaned)) {
            return cleaned;
        }
        
        // 尝试匹配方括号中的内容
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("\\[?(\\d+)\\]?");
        java.util.regex.Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            String id = matcher.group(1);
            if (categoryMap.containsKey(id)) {
                return id;
            }
        }
        
        return null;
    }

    private List<ClassifyResult> classifyByKeyword(String productTitle) {
        String titleLower = productTitle.toLowerCase();
        
        String[] words = titleLower.split("[\\s,./\\-_'\"]+");
        Set<String> keywords = new HashSet<>();
        for (String word : words) {
            if (word.length() > 2) {
                keywords.add(word);
            }
        }

        List<ClassifyResult> results = new ArrayList<>();
        for (KilimallCategory category : categories) {
            double score = 0;
            String fullPathLower = category.getFullPath().toLowerCase();
            String nameLower = category.getName().toLowerCase();

            for (String keyword : keywords) {
                if (nameLower.equals(keyword)) score += 10.0;
                else if (nameLower.contains(keyword)) score += 5.0;
                if (fullPathLower.contains(keyword)) score += 2.0;
            }

            if (score > 0) {
                results.add(new ClassifyResult(
                        category.getCategoryId(),
                        category.getName(),
                        category.getFullPath(),
                        category.getLevel(),
                        Math.min(score / 20.0, 0.99)
                ));
            }
        }

        results.sort((a, b) -> {
            int cmp = Double.compare(b.getSimilarity(), a.getSimilarity());
            if (cmp == 0) {
                return Integer.compare(b.getLevel(), a.getLevel());
            }
            return cmp;
        });
        
        List<ClassifyResult> topResults = results.stream().limit(topK).collect(Collectors.toList());
        if (!topResults.isEmpty()) {
            log.info("关键词匹配: {} -> {}", 
                productTitle.substring(0, Math.min(40, productTitle.length())), 
                topResults.get(0).getFullPath());
        }
        return topResults;
    }

    @Data
    public static class ClassifyResult {
        private final String categoryId;
        private final String name;
        private final String fullPath;
        private final Integer level;
        private final double similarity;
    }
}