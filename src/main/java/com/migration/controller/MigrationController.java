package com.migration.controller;

import com.migration.crawler.CrawlerService;
import com.migration.entity.Category;
import com.migration.entity.Product;
import com.migration.nlp.SemanticClassifier;
import com.migration.processor.ConcurrentProcessor;
import com.migration.repository.CategoryRepository;
import com.migration.repository.KilimallCategoryRepository;
import com.migration.repository.ProductRepository;
import com.migration.service.CategorySyncService;
import com.migration.service.ExcelImportService;
import com.migration.service.KilimallCrawlerService;
import com.migration.upload.TokenManager;
import com.migration.upload.UploadService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 迁移控制器 - REST API
 */
@Slf4j
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
public class MigrationController {

    private final TokenManager tokenManager;
    private final CategoryRepository categoryRepository;
    private final ProductRepository productRepository;
    private final KilimallCategoryRepository kilimallCategoryRepository;
    private final ConcurrentProcessor concurrentProcessor;
    private final SemanticClassifier semanticClassifier;
    private final CrawlerService crawlerService;
    private final UploadService uploadService;
    private final CategorySyncService categorySyncService;
    private final ExcelImportService excelImportService;
    private final KilimallCrawlerService kilimallCrawlerService;

    // ==================== 登录相关 ====================

    @GetMapping("/captcha")
    public ResponseEntity<?> getCaptcha() {
        var result = tokenManager.getCaptcha();
        if (result.isSuccess()) {
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "sn", result.getSn(),
                    "captchaBase64", result.getBase64Image()
            ));
        }
        return ResponseEntity.ok(Map.of("success", false, "message", "获取验证码失败"));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest request) {
        var result = tokenManager.login(
                request.getUsername(),
                request.getPassword(),
                request.getCaptcha()
        );

        if (result.isSuccess()) {
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "message", result.getMessage(),
                    "stores", result.getStores() != null ? result.getStores() : List.of(),
                    "userInfo", tokenManager.getUserInfo()
            ));
        }
        return ResponseEntity.ok(Map.of("success", false, "message", result.getMessage()));
    }

    @PostMapping("/login/store")
    public ResponseEntity<?> loginStore(@RequestBody StoreLoginRequest request) {
        boolean success = tokenManager.loginStore(request.getStoreId());

        Map<String, Object> result = new HashMap<>();
        result.put("success", success);
        result.put("message", success ? "店铺登录成功" : "店铺登录失败");

        return ResponseEntity.ok(result);
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout() {
        tokenManager.logout();
        return ResponseEntity.ok(Map.of("success", true, "message", "已登出"));
    }

    @GetMapping("/login/status")
    public ResponseEntity<?> loginStatus() {
        return ResponseEntity.ok(Map.of(
                "loggedIn", tokenManager.isLoggedIn(),
                "storeId", tokenManager.getCurrentStoreId(),
                "stores", tokenManager.getStoreList(),
                "userInfo", tokenManager.getUserInfo()
        ));
    }

    // ==================== 分类相关 ====================

    @PostMapping("/categories/crawl")
    public ResponseEntity<?> crawlCategories() {
        int count = crawlerService.initializeCategories();
        return ResponseEntity.ok(Map.of(
                "success", count > 0,
                "message", count > 0 ? "分类爬取成功" : "分类爬取失败",
                "count", count
        ));
    }

    @GetMapping("/categories/manjaro")
    public ResponseEntity<?> getManjaroCategories() {
        List<Category> categories = categoryRepository.findAll();
        return ResponseEntity.ok(Map.of(
                "success", true,
                "data", categories,
                "total", categories.size()
        ));
    }

    @GetMapping("/categories/kilimall")
    public ResponseEntity<?> getKilimallCategories() {
        long count = kilimallCategoryRepository.count();
        return ResponseEntity.ok(Map.of(
                "success", true,
                "total", count
        ));
    }

    @PostMapping("/categories/kilimall/sync")
    public ResponseEntity<?> syncKilimallCategories() {
        var result = categorySyncService.syncCategories();
        
        // 同步成功后重新加载分类器
        if (result.success()) {
            semanticClassifier.reload();
        }
        
        return ResponseEntity.ok(Map.of(
                "success", result.success(),
                "message", result.message(),
                "count", result.count()
        ));
    }

    // ==================== 商品相关 ====================

    @GetMapping("/products")
    public ResponseEntity<?> getProducts(
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {

        try {
            List<Product> products;
            if (status != null) {
                products = productRepository.findByStatusOrderByIdAsc(status);
            } else {
                products = productRepository.findAll();
            }

            if (products.size() > limit) {
                products = products.subList(0, limit);
            }

            // 转换为简单Map避免序列化问题
            List<Map<String, Object>> result = new java.util.ArrayList<>();
            for (Product p : products) {
                Map<String, Object> map = new HashMap<>();
                map.put("id", p.getId());
                map.put("title", p.getTitle());
                map.put("status", p.getStatus());
                map.put("price", p.getPrice());
                map.put("categoryName", p.getCategoryName());
                result.add(map);
            }

            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "data", result,
                    "total", result.size()
            ));
        } catch (Exception e) {
            System.err.println(">>> 商品列表API错误: " + e.getClass().getSimpleName() + " - " + e.getMessage());
            e.printStackTrace();
            return ResponseEntity.ok(Map.of(
                    "success", false,
                    "message", e.getMessage(),
                    "data", List.of(),
                    "total", 0
            ));
        }
    }

    @GetMapping("/products/stats")
    public ResponseEntity<?> getProductStats() {
        var stats = productRepository.countByStatus();
        Map<String, Long> statusMap = new HashMap<>();
        statusMap.put("pending", 0L);
        statusMap.put("processing", 0L);
        statusMap.put("completed", 0L);
        statusMap.put("failed", 0L);

        for (Object[] row : stats) {
            Integer status = (Integer) row[0];
            Long count = (Long) row[1];
            switch (status) {
                case 0 -> statusMap.put("pending", count);
                case 1 -> statusMap.put("processing", count);
                case 2 -> statusMap.put("completed", count);
                case -1 -> statusMap.put("failed", count);
            }
        }

        return ResponseEntity.ok(Map.of("success", true, "data", statusMap));
    }

    // ==================== 任务控制 ====================

    @PostMapping("/task/start")
    public ResponseEntity<?> startTask(@RequestBody TaskRequest request) {
        // 爬取不需要登录，上传才需要
        // if (!tokenManager.isLoggedIn()) {
        //     return ResponseEntity.badRequest().body(Map.of(
        //             "success", false,
        //             "message", "请先登录"
        //     ));
        // }

        if (concurrentProcessor.isRunning()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "任务已在运行中"
            ));
        }

        // 获取要处理的分类
        List<Category> categories;
        if ("all".equals(request.getMode())) {
            categories = categoryRepository.findByStatus(0);
        } else if ("search".equals(request.getMode()) && request.getKeyword() != null) {
            categories = categoryRepository.findByNameContainingIgnoreCase(request.getKeyword());
        } else {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "无效的任务模式"
            ));
        }

        if (categories.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "没有找到要处理的分类"
            ));
        }

        // 启动处理（这里简化为处理第一个分类）
        concurrentProcessor.start(categories.get(0));

        return ResponseEntity.ok(Map.of(
                "success", true,
                "message", "任务已启动",
                "categoriesCount", categories.size()
        ));
    }

    @PostMapping("/task/stop")
    public ResponseEntity<?> stopTask() {
        concurrentProcessor.stop();
        return ResponseEntity.ok(Map.of("success", true, "message", "任务已停止"));
    }

    @GetMapping("/task/status")
    public ResponseEntity<?> getTaskStatus() {
        var stats = concurrentProcessor.getStats();
        return ResponseEntity.ok(Map.of(
                "success", true,
                "running", concurrentProcessor.isRunning(),
                "uploaded", stats.uploaded(),
                "failed", stats.failed(),
                "pending", stats.pending(),
                "processing", stats.processing()
        ));
    }

    // ==================== NLP测试 ====================

    @PostMapping("/nlp/classify")
    public ResponseEntity<?> testClassify(@RequestBody ClassifyRequest request) {
        var results = semanticClassifier.classify(request.getTitle());
        return ResponseEntity.ok(Map.of(
                "success", true,
                "title", request.getTitle(),
                "results", results
        ));
    }

    // ==================== 数据清理 ====================

    @DeleteMapping("/data/products")
    public ResponseEntity<?> clearProducts() {
        productRepository.deleteAll();
        return ResponseEntity.ok(Map.of("success", true, "message", "商品数据已清空"));
    }

    @DeleteMapping("/data/all")
    public ResponseEntity<?> clearAllData() {
        productRepository.deleteAll();
        categoryRepository.deleteAll();
        return ResponseEntity.ok(Map.of("success", true, "message", "所有数据已清空"));
    }

    // ==================== 请求对象 ====================

    @Data
    public static class LoginRequest {
        private String username;
        private String password;
        private String captcha;
    }

    @Data
    public static class StoreLoginRequest {
        private String storeId;
    }

    @Data
    public static class TaskRequest {
        private String mode; // "all" or "search"
        private String keyword;
    }

    @Data
    public static class ClassifyRequest {
        private String title;
    }

    // ==================== 素材设置 ====================

    @PostMapping("/settings/whitebg")
    public ResponseEntity<?> uploadWhiteBg(@RequestParam("file") MultipartFile file) {
        try {
            Path tempDir = Path.of(System.getProperty("java.io.tmpdir"), "migration_assets");
            Files.createDirectories(tempDir);
            Path filePath = tempDir.resolve("whitebg_" + System.currentTimeMillis() + "_" + file.getOriginalFilename());
            file.transferTo(filePath.toFile());
            uploadService.setWhiteBgPath(filePath.toString());
            return ResponseEntity.ok(Map.of("success", true, "message", "白底图已设置", "path", filePath.toString()));
        } catch (Exception e) {
            log.error("白底图上传失败: {}", e.getMessage());
            return ResponseEntity.ok(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/settings/video")
    public ResponseEntity<?> uploadVideo(@RequestParam("file") MultipartFile file) {
        try {
            Path tempDir = Path.of(System.getProperty("java.io.tmpdir"), "migration_assets");
            Files.createDirectories(tempDir);
            Path filePath = tempDir.resolve("video_" + System.currentTimeMillis() + "_" + file.getOriginalFilename());
            file.transferTo(filePath.toFile());
            uploadService.setVideoPath(filePath.toString());
            return ResponseEntity.ok(Map.of("success", true, "message", "视频已设置", "path", filePath.toString()));
        } catch (Exception e) {
            return ResponseEntity.ok(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/settings/whatsappimg")
    public ResponseEntity<?> uploadWhatsappImg(@RequestParam("file") MultipartFile file) {
        try {
            Path tempDir = Path.of(System.getProperty("java.io.tmpdir"), "migration_assets");
            Files.createDirectories(tempDir);
            Path filePath = tempDir.resolve("whatsapp_" + System.currentTimeMillis() + "_" + file.getOriginalFilename());
            file.transferTo(filePath.toFile());
            uploadService.setWhatsappImgPath(filePath.toString());
            return ResponseEntity.ok(Map.of("success", true, "message", "WhatsApp图片已设置", "path", filePath.toString()));
        } catch (Exception e) {
            return ResponseEntity.ok(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/settings/propvalue")
    public ResponseEntity<?> setPropValue(@RequestBody Map<String, String> body) {
        String value = body.get("value");
        if (value != null && !value.isEmpty()) {
            uploadService.setDefaultPropValue(value);
            return ResponseEntity.ok(Map.of("success", true, "message", "属性默认值已设置: " + value));
        }
        return ResponseEntity.ok(Map.of("success", false, "message", "值不能为空"));
    }

    // ==================== Kilimall商品导入 ====================
    
    // 导入任务状态
    private volatile boolean kilimallImportRunning = false;
    private volatile int kilimallImportTotal = 0;
    private volatile int kilimallImportProcessed = 0;
    private volatile int kilimallImportSuccess = 0;
    private volatile int kilimallImportFail = 0;
    private volatile String kilimallImportCurrentId = "";
    private List<String> kilimallProductIds = new ArrayList<>();

    /**
     * 上传Excel文件，只解析ID列表，不立即处理
     */
    @PostMapping("/kilimall/import")
    public ResponseEntity<?> importKilimallProducts(@RequestParam("file") MultipartFile file) {
        try {
            // 解析Excel获取商品ID列表
            List<String> productIds = excelImportService.parseProductIds(file);
            if (productIds.isEmpty()) {
                return ResponseEntity.ok(Map.of("success", false, "message", "未找到有效的商品ID"));
            }

            // 保存ID列表，等待开始处理
            this.kilimallProductIds = productIds;
            this.kilimallImportTotal = productIds.size();
            this.kilimallImportProcessed = 0;
            this.kilimallImportSuccess = 0;
            this.kilimallImportFail = 0;

            return ResponseEntity.ok(Map.of(
                "success", true,
                "message", "Excel解析成功，点击开始处理",
                "total", productIds.size(),
                "productIds", productIds.subList(0, Math.min(10, productIds.size())) // 只返回前10个预览
            ));

        } catch (Exception e) {
            log.error("解析Excel失败: {}", e.getMessage());
            return ResponseEntity.ok(Map.of("success", false, "message", e.getMessage()));
        }
    }
    
    /**
     * 开始处理Kilimall商品导入
     */
    @PostMapping("/kilimall/start")
    public ResponseEntity<?> startKilimallImport() {
        if (kilimallProductIds.isEmpty()) {
            return ResponseEntity.ok(Map.of("success", false, "message", "请先上传Excel文件"));
        }
        
        if (kilimallImportRunning) {
            return ResponseEntity.ok(Map.of("success", false, "message", "导入任务正在运行中"));
        }
        
        // 异步处理
        kilimallImportRunning = true;
        new Thread(() -> {
            try {
                for (String productId : kilimallProductIds) {
                    if (!kilimallImportRunning) break; // 支持停止
                    
                    kilimallImportCurrentId = productId;
                    
                    try {
                        // 获取Kilimall商品信息
                        var kilimallInfo = kilimallCrawlerService.getProductInfo(productId);
                        if (kilimallInfo == null || kilimallInfo.getTitle() == null) {
                            kilimallImportFail++;
                            kilimallImportProcessed++;
                            continue;
                        }

                        // 用标题去Manjaro搜索
                        String searchTitle = kilimallInfo.getTitle();
                        if (searchTitle.length() > 50) {
                            searchTitle = searchTitle.substring(0, 50);
                        }
                        
                        List<Product> products = crawlerService.searchAndCrawl(searchTitle, 1);
                        
                        if (!products.isEmpty()) {
                            Product product = products.get(0);
                            product.setKilimallPrice(kilimallInfo.getPrice());
                            product.setKilimallProductId(productId);
                            productRepository.save(product);
                            kilimallImportSuccess++;
                        } else {
                            kilimallImportFail++;
                        }

                        Thread.sleep(500);

                    } catch (Exception e) {
                        kilimallImportFail++;
                    }
                    
                    kilimallImportProcessed++;
                }
            } finally {
                kilimallImportRunning = false;
                kilimallImportCurrentId = "";
            }
        }).start();
        
        return ResponseEntity.ok(Map.of("success", true, "message", "导入任务已启动"));
    }
    
    /**
     * 停止Kilimall导入
     */
    @PostMapping("/kilimall/stop")
    public ResponseEntity<?> stopKilimallImport() {
        kilimallImportRunning = false;
        return ResponseEntity.ok(Map.of("success", true, "message", "导入任务已停止"));
    }
    
    /**
     * 获取Kilimall导入进度
     */
    @GetMapping("/kilimall/progress")
    public ResponseEntity<?> getKilimallImportProgress() {
        return ResponseEntity.ok(Map.of(
            "running", kilimallImportRunning,
            "total", kilimallImportTotal,
            "processed", kilimallImportProcessed,
            "success", kilimallImportSuccess,
            "fail", kilimallImportFail,
            "currentId", kilimallImportCurrentId
        ));
    }

    /**
     * 测试单个Kilimall商品ID
     */
    @GetMapping("/kilimall/test/{productId}")
    public ResponseEntity<?> testKilimallProduct(@PathVariable String productId) {
        var info = kilimallCrawlerService.getProductInfo(productId);
        if (info != null) {
            return ResponseEntity.ok(Map.of(
                "success", true,
                "productId", info.getProductId(),
                "title", info.getTitle(),
                "price", info.getPrice(),
                "detailUrl", info.getDetailUrl() != null ? info.getDetailUrl() : ""
            ));
        }
        return ResponseEntity.ok(Map.of("success", false, "message", "未找到商品"));
    }
    
    // ==================== Excel任务模式（爬取+上传一条龙）====================
    
    private volatile boolean excelTaskRunning = false;
    
    /**
     * 开始Excel任务 - 爬取Manjaro商品并直接上传到Kilimall
     */
    @PostMapping("/task/excel/start")
    public ResponseEntity<?> startExcelTask() {
        if (kilimallProductIds.isEmpty()) {
            return ResponseEntity.ok(Map.of("success", false, "message", "请先上传Excel文件"));
        }
        
        if (!tokenManager.isLoggedIn()) {
            return ResponseEntity.ok(Map.of("success", false, "message", "请先登录Kilimall"));
        }
        
        if (excelTaskRunning) {
            return ResponseEntity.ok(Map.of("success", false, "message", "任务正在运行中"));
        }
        
        // 异步处理
        excelTaskRunning = true;
        kilimallImportRunning = true;
        kilimallImportProcessed = 0;
        kilimallImportSuccess = 0;
        kilimallImportFail = 0;
        
        new Thread(() -> {
            try {
                for (String productId : kilimallProductIds) {
                    if (!excelTaskRunning) break;
                    
                    kilimallImportCurrentId = productId;
                    
                    try {
                        // 1. 获取Kilimall商品标题
                        var kilimallInfo = kilimallCrawlerService.getProductInfo(productId);
                        if (kilimallInfo == null || kilimallInfo.getTitle() == null) {
                            log.warn("Kilimall商品 {} 信息获取失败", productId);
                            kilimallImportFail++;
                            kilimallImportProcessed++;
                            continue;
                        }

                        // 2. 用标题去Manjaro搜索
                        String searchTitle = kilimallInfo.getTitle();
                        if (searchTitle.length() > 50) {
                            searchTitle = searchTitle.substring(0, 50);
                        }
                        
                        List<Product> products = crawlerService.searchAndCrawl(searchTitle, 1);
                        
                        if (products.isEmpty()) {
                            log.warn("Manjaro未找到商品: {}", searchTitle);
                            kilimallImportFail++;
                            kilimallImportProcessed++;
                            continue;
                        }
                        
                        // 3. 保存商品到数据库
                        Product product = products.get(0);
                        product.setKilimallProductId(productId);
                        product.setStatus(0);
                        productRepository.save(product);
                        
                        // 4. 直接上传到Kilimall
                        try {
                            boolean success = uploadService.processProduct(product);
                            if (success) {
                                kilimallImportSuccess++;
                                log.info("商品上传成功: {}", product.getTitle().substring(0, Math.min(30, product.getTitle().length())));
                            } else {
                                kilimallImportFail++;
                            }
                        } catch (Exception e) {
                            log.error("商品上传失败: {}", e.getMessage());
                            product.setStatus(-1);
                            productRepository.save(product);
                            kilimallImportFail++;
                        }

                        Thread.sleep(1000); // 上传间隔

                    } catch (Exception e) {
                        log.error("处理商品 {} 失败: {}", productId, e.getMessage());
                        kilimallImportFail++;
                    }
                    
                    kilimallImportProcessed++;
                }
            } finally {
                excelTaskRunning = false;
                kilimallImportRunning = false;
                kilimallImportCurrentId = "";
                log.info("Excel任务完成: 成功{}, 失败{}", kilimallImportSuccess, kilimallImportFail);
            }
        }).start();
        
        return ResponseEntity.ok(Map.of("success", true, "message", "Excel任务已启动"));
    }
    
    /**
     * 停止Excel任务
     */
    @PostMapping("/task/excel/stop")
    public ResponseEntity<?> stopExcelTask() {
        excelTaskRunning = false;
        kilimallImportRunning = false;
        return ResponseEntity.ok(Map.of("success", true, "message", "任务已停止"));
    }
}
