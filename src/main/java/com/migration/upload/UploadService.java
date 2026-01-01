package com.migration.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.migration.entity.KilimallCategory;
import com.migration.entity.Product;
import com.migration.nlp.SemanticClassifier;
import com.migration.repository.KilimallCategoryRepository;
import com.migration.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 上传服务 - 处理图片上传、视频上传和商品创建
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UploadService {

    private final ProductRepository productRepository;
    private final KilimallCategoryRepository kilimallCategoryRepository;
    private final SemanticClassifier semanticClassifier;
    private final TokenManager tokenManager;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${migration.uploader.retry-times:3}")
    private int retryTimes;

    // 默认素材路径
    private String whiteBgPath;
    private String videoPath;
    private String whatsappImgPath;
    private String defaultPropValue = "Other";
    
    // 上传后的WhatsApp图片URL（服务器路径）
    private String uploadedWhatsappImgUrl;

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build();

    private static final String KILIMALL_API_BASE = "https://seller-api.kilimall.ke";
    private static final Path TEMP_DIR = Path.of(System.getProperty("java.io.tmpdir"), "migration_images");

    // ==================== 配置设置 ====================

    public void setWhiteBgPath(String path) {
        this.whiteBgPath = path;
    }

    public void setVideoPath(String path) {
        this.videoPath = path;
    }

    public void setWhatsappImgPath(String path) {
        this.whatsappImgPath = path;
        // 重置已上传的URL，下次使用时重新上传
        this.uploadedWhatsappImgUrl = null;
    }

    public void setDefaultPropValue(String value) {
        this.defaultPropValue = value;
    }

    // ==================== 主处理流程 ====================

    /**
     * 处理单个商品的完整上传流程
     */
    public boolean processProduct(Product product) {
        try {
            log.info(">>> 开始处理商品: {} (ID: {})", product.getTitle(), product.getId());

            // 1. 更新状态为处理中
            product.setStatus(1);
            productRepository.save(product);

            // 2. 下载图片
            List<String> localImages = downloadImages(product);
            if (localImages.isEmpty()) {
                throw new RuntimeException("图片下载失败");
            }

            // 3. 上传图片到Kilimall
            List<String> uploadedUrls = uploadImages(localImages);
            if (uploadedUrls.isEmpty()) {
                throw new RuntimeException("图片上传失败");
            }
            product.setUploadedImages(String.join(",", uploadedUrls));

            // 4. 上传白底图
            String whiteBgUrl = uploadWhiteBackgroundImage();

            // 5. 上传视频
            String videoUrl = uploadVideo();

            // 6. 上传WhatsApp图片
            String whatsappImgUrl = uploadWhatsappImage();
            // 如果上传成功，添加到图片列表末尾
            if (whatsappImgUrl != null && !whatsappImgUrl.isEmpty()) {
                uploadedUrls.add(whatsappImgUrl);
                log.info("WhatsApp图片已添加到图片列表: {}", whatsappImgUrl);
            }

            // 7. 智能分类匹配
            var classifyResults = semanticClassifier.classify(product.getTitle());
            if (!classifyResults.isEmpty()) {
                product.setKilimallCategoryId(classifyResults.get(0).getCategoryId());
            }

            // 7. 检查并添加属性默认值
            if (product.getKilimallCategoryId() != null && defaultPropValue != null) {
                ensureCategoryPropertyValues(product.getKilimallCategoryId());
            }

            // 8. 计算价格 - 始终使用Manjaro价格计算
            double price = calculatePrice(product.getPrice());

            // 9. 创建商品草稿
            boolean success = createProductDraft(product, uploadedUrls, whiteBgUrl, videoUrl, price);

            if (success) {
                product.setStatus(2); // 已完成
                log.info(">>> 商品上传成功: {}", product.getTitle());
            } else {
                throw new RuntimeException("创建草稿失败");
            }

            productRepository.save(product);
            return true;

        } catch (Exception e) {
            log.error(">>> 商品上传失败: {} - {}", product.getId(), e.getMessage());
            product.setStatus(-1); // 失败
            product.setErrorMessage(e.getMessage());
            productRepository.save(product);
            return false;
        } finally {
            // 清理临时文件
            cleanupTempFiles(product.getId());
        }
    }

    // ==================== 图片处理 ====================

    /**
     * 下载商品图片到本地
     */
    private List<String> downloadImages(Product product) {
        List<String> localPaths = new ArrayList<>();

        if (product.getImages() == null || product.getImages().isEmpty()) {
            return localPaths;
        }

        String[] imageUrls = product.getImages().split(",");
        Path productDir = TEMP_DIR.resolve(String.valueOf(product.getId()));

        try {
            Files.createDirectories(productDir);

            for (int i = 0; i < Math.min(imageUrls.length, 9); i++) { // 最多9张图
                String imageUrl = imageUrls[i].trim();
                if (imageUrl.isEmpty()) continue;

                Path localPath = productDir.resolve("image_" + i + getExtension(imageUrl));

                for (int retry = 0; retry < retryTimes; retry++) {
                    try {
                        downloadFile(imageUrl, localPath);
                        localPaths.add(localPath.toString());
                        break;
                    } catch (Exception e) {
                        if (retry == retryTimes - 1) {
                            log.warn("图片下载失败: {}", imageUrl);
                        }
                    }
                }
            }
        } catch (IOException e) {
            log.error("创建临时目录失败", e);
        }

        return localPaths;
    }

    /**
     * 上传图片到Kilimall
     */
    private List<String> uploadImages(List<String> localPaths) {
        List<String> uploadedUrls = new ArrayList<>();

        for (String localPath : localPaths) {
            for (int retry = 0; retry < retryTimes; retry++) {
                try {
                    String url = uploadSingleImage(new File(localPath));
                    if (url != null) {
                        uploadedUrls.add(url);
                        break;
                    }
                } catch (Exception e) {
                    if (retry == retryTimes - 1) {
                        log.warn("图片上传失败: {}", localPath);
                    }
                }
            }
        }

        return uploadedUrls;
    }

    /**
     * 上传单张图片 - 两步上传流程
     */
    private String uploadSingleImage(File imageFile) throws IOException {
        String token = tokenManager.getToken();
        if (token == null) {
            log.error("上传图片失败: Token为空，请先登录");
            throw new RuntimeException("未登录或Token无效");
        }

        byte[] imageData = Files.readAllBytes(imageFile.toPath());
        double fileSizeMb = imageData.length / (1024.0 * 1024.0);
        String nonce = String.valueOf(System.currentTimeMillis());
        String filename = imageFile.getName();

        // 第1步：获取上传URL
        MultipartBody body = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("service_name", "goods-image")
                .addFormDataPart("nonce", nonce)
                .addFormDataPart("file_path", "goods-image")
                .addFormDataPart("file_type", "1")
                .addFormDataPart("file_size", String.format("%.4f", fileSizeMb))
                .addFormDataPart("filename", nonce + ".jpg")
                .addFormDataPart("file", filename, 
                        RequestBody.create(imageData, MediaType.parse("image/jpeg")))
                .build();

        Request step1Request = new Request.Builder()
                .url(KILIMALL_API_BASE + "/upload-file-service")
                .header("AccessToken", token)
                .header("Request-Nonce", nonce)
                .header("kili-language", "zh")
                .header("Origin", "https://seller.kilimall.ke")
                .header("Referer", "https://seller.kilimall.ke/")
                .post(body)
                .build();

        String uploadUrl = null;
        String uploadedFilename = null;

        try (Response response = httpClient.newCall(step1Request).execute()) {
            String respBody = response.body() != null ? response.body().string() : "";

            if (response.isSuccessful()) {
                JsonNode json = objectMapper.readTree(respBody);
                if (json.has("code") && json.get("code").asInt() == 200) {
                    JsonNode data = json.get("data");
                    uploadUrl = data.get("url").asText();
                    uploadedFilename = data.get("filename").asText();
                }
            }
            
            if (uploadUrl == null) {
                log.error("获取图片上传URL失败: {}", respBody);
                return null;
            }
        }

        // 第2步：PUT图片到OBS
        Request step2Request = new Request.Builder()
                .url(uploadUrl)
                .header("Content-Type", "image/jpeg")
                .put(RequestBody.create(imageData, MediaType.parse("image/jpeg")))
                .build();

        try (Response response = httpClient.newCall(step2Request).execute()) {
            if (response.isSuccessful()) {
                return uploadedFilename;
            } else {
                log.error("OBS上传失败: {}", response.code());
            }
        }

        return null;
    }

    // ==================== 白底图上传 ====================

    /**
     * 上传白底图
     */
    public String uploadWhiteBackgroundImage() {
        try {
            File file = null;
            
            // 优先使用用户选择的
            if (whiteBgPath != null && !whiteBgPath.isEmpty()) {
                file = new File(whiteBgPath);
            }
            
            // 否则尝试从classpath读取
            if (file == null || !file.exists()) {
                file = extractResourceToTemp("85e9e2d400cf6768dbf5489fa9320db1.jpg");
                if (file == null) {
                    file = extractResourceToTemp("85e9e2d400cf6768dbf5489fa9320db1.png");
                }
            }
            
            // 最后尝试本地文件
            if (file == null || !file.exists()) {
                file = new File("../新建位图图像.jpg");
                if (!file.exists()) {
                    file = new File("../85e9e2d400cf6768dbf5489fa9320db1.jpg");
                }
                if (!file.exists()) {
                    file = new File("../85e9e2d400cf6768dbf5489fa9320db1.png");
                }
            }

            if (file == null || !file.exists()) {
                return null;
            }

            return uploadSingleImage(file);
        } catch (Exception e) {
            log.error("上传白底图失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 上传WhatsApp图片 - 用于图文详情
     * @return 服务器路径（如 c/obs/seller/.../xxx.jpg）
     */
    public String uploadWhatsappImage() {
        try {
            // 如果已经上传过，直接返回缓存的URL
            if (uploadedWhatsappImgUrl != null && !uploadedWhatsappImgUrl.isEmpty()) {
                log.info("使用已上传的WhatsApp图片: {}", uploadedWhatsappImgUrl);
                return uploadedWhatsappImgUrl;
            }
            
            File file = null;
            
            // 优先使用用户选择的
            if (whatsappImgPath != null && !whatsappImgPath.isEmpty()) {
                file = new File(whatsappImgPath);
            }
            
            // 否则尝试从classpath读取
            if (file == null || !file.exists()) {
                file = extractResourceToTemp("85e9e2d400cf6768dbf5489fa9320db1.jpg");
                if (file == null) {
                    file = extractResourceToTemp("85e9e2d400cf6768dbf5489fa9320db1.png");
                }
            }
            
            // 最后尝试本地文件
            if (file == null || !file.exists()) {
                file = new File("../85e9e2d400cf6768dbf5489fa9320db1.jpg");
                if (!file.exists()) {
                    file = new File("../85e9e2d400cf6768dbf5489fa9320db1.png");
                }
            }

            if (file == null || !file.exists()) {
                log.info("WhatsApp图片文件不存在，跳过上传");
                return null;
            }

            log.info("上传WhatsApp图片: {}", file.getName());
            String serverPath = uploadSingleImage(file);
            
            if (serverPath != null) {
                // 缓存上传结果，避免重复上传
                uploadedWhatsappImgUrl = serverPath;
                log.info("WhatsApp图片上传成功: {}", serverPath);
            }
            
            return serverPath;
        } catch (Exception e) {
            log.error("上传WhatsApp图片失败: {}", e.getMessage());
            return null;
        }
    }

    // ==================== 视频上传 ====================

    /**
     * 上传视频 - 两步上传流程
     * @return 完整的CDN URL（如 https://img.kilimall.com/c/obs/seller/.../xxx.mp4）
     */
    public String uploadVideo() {
        try {
            File file = null;
            
            // 优先使用用户选择的
            if (videoPath != null && !videoPath.isEmpty()) {
                file = new File(videoPath);
            }
            
            // 否则尝试从classpath读取
            if (file == null || !file.exists()) {
                file = extractResourceToTemp("515f24c48dbbcffb66ad5a5a28dbabb3.mp4");
            }
            
            // 最后尝试本地文件
            if (file == null || !file.exists()) {
                file = new File("../515f24c48dbbcffb66ad5a5a28dbabb3.mp4");
            }

            if (file == null || !file.exists()) {
                log.info("视频文件不存在，跳过视频上传");
                return null;
            }

            String token = tokenManager.getToken();
            if (token == null) {
                log.warn("未登录，无法上传视频");
                return null;
            }

            byte[] videoData = Files.readAllBytes(file.toPath());
            double fileSizeMb = videoData.length / (1024.0 * 1024.0);
            String nonce = String.valueOf(System.currentTimeMillis());

            log.info("准备上传视频: {} ({} MB)", file.getName(), String.format("%.2f", fileSizeMb));

            // 第1步：获取上传URL
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("service_name", "goods-video");
            payload.put("file_type", "2");
            payload.put("file_size", String.format("%.4f", fileSizeMb));
            payload.put("filename", nonce + ".mp4");

            Request step1Request = new Request.Builder()
                    .url(KILIMALL_API_BASE + "/upload-file-service")
                    .header("AccessToken", token)
                    .header("Request-Nonce", nonce)
                    .header("kili-language", "zh")
                    .header("Content-Type", "application/json")
                    .header("Origin", "https://seller.kilimall.ke")
                    .header("Referer", "https://seller.kilimall.ke/")
                    .post(RequestBody.create(objectMapper.writeValueAsString(payload), 
                            MediaType.parse("application/json")))
                    .build();

            String uploadUrl = null;
            String uploadedFilename = null;

            try (Response response = httpClient.newCall(step1Request).execute()) {
                String respBody = response.body() != null ? response.body().string() : "";
                log.info("视频上传第1步响应: {} - {}", response.code(), respBody);
                
                if (response.isSuccessful() && !respBody.isEmpty()) {
                    JsonNode json = objectMapper.readTree(respBody);
                    if (json.has("code") && json.get("code").asInt() == 200) {
                        JsonNode data = json.get("data");
                        uploadUrl = data.get("url").asText();
                        uploadedFilename = data.get("filename").asText();
                        log.info("视频上传第1步成功，获得上传URL: {}", uploadedFilename);
                    } else {
                        log.error("视频上传第1步API返回错误: {}", respBody);
                    }
                }
            }

            if (uploadUrl == null) {
                log.warn("获取视频上传URL失败");
                return null;
            }

            // 第2步：PUT视频到OBS
            log.info("视频上传第2步 - PUT到OBS...");
            Request step2Request = new Request.Builder()
                    .url(uploadUrl)
                    .header("Content-Type", "video/mp4")
                    .header("Content-Length", String.valueOf(videoData.length))
                    .put(RequestBody.create(videoData, MediaType.parse("video/mp4")))
                    .build();

            try (Response response = httpClient.newCall(step2Request).execute()) {
                log.info("视频上传第2步响应: {}", response.code());
                if (response.isSuccessful() || response.code() == 204) {
                    // 返回完整的CDN URL
                    String cdnUrl = "https://img.kilimall.com/" + uploadedFilename;
                    log.info("视频上传成功: {}", cdnUrl);
                    return cdnUrl;
                } else {
                    log.error("视频OBS上传失败: {}", response.code());
                }
            }

            return null;
        } catch (Exception e) {
            log.error("上传视频失败: {}", e.getMessage(), e);
            return null;
        }
    }

    // ==================== 属性值管理 ====================

    /**
     * 确保分类的所有属性都有默认值
     */
    public void ensureCategoryPropertyValues(String categoryId) {
        if (defaultPropValue == null || defaultPropValue.isEmpty()) {
            return;
        }

        try {
            // 获取分类属性
            JsonNode categoryInfo = getCategoryAttributes(categoryId);
            if (categoryInfo == null) {
                return;
            }

            JsonNode props = categoryInfo.get("props");
            if (props == null || !props.isArray()) {
                return;
            }

            log.info("检查分类 {} 的属性默认值: {}", categoryId, defaultPropValue);

            for (JsonNode prop : props) {
                int propId = prop.get("id").asInt();
                String propName = prop.get("name").asText();
                boolean isCustom = prop.has("isCustom") && prop.get("isCustom").asBoolean();

                // 只处理支持自定义的属性
                if (!isCustom) {
                    continue;
                }

                // 检查是否已有该值
                JsonNode values = prop.get("values");
                boolean hasValue = false;
                if (values != null && values.isArray()) {
                    for (JsonNode v : values) {
                        if (defaultPropValue.equalsIgnoreCase(v.get("value").asText())) {
                            hasValue = true;
                            break;
                        }
                    }
                }

                if (!hasValue) {
                    log.info("属性 {} ({}) 没有值 '{}'，正在添加...", propName, propId, defaultPropValue);
                    addPropertyValue(propId, defaultPropValue);
                }
            }
        } catch (Exception e) {
            log.warn("检查属性值失败: {}", e.getMessage());
        }
    }

    /**
     * 获取分类属性 - API直接返回分类信息，不包装在data字段
     */
    private JsonNode getCategoryAttributes(String categoryId) {
        try {
            String token = tokenManager.getToken();
            if (token == null) return null;

            String nonce = String.valueOf(System.currentTimeMillis());
            Request request = new Request.Builder()
                    .url(KILIMALL_API_BASE + "/category/" + categoryId + "?regionId=6")
                    .header("AccessToken", token)
                    .header("Request-Nonce", nonce)
                    .header("kili-language", "zh")
                    .header("Origin", "https://seller.kilimall.ke")
                    .header("Referer", "https://seller.kilimall.ke/")
                    .get()
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (response.isSuccessful() && response.body() != null) {
                    String respBody = response.body().string();
                    JsonNode json = objectMapper.readTree(respBody);
                    
                    // API直接返回分类信息，检查是否有id和name字段
                    if (json.has("id") && json.has("name")) {
                        int propsCount = json.has("props") && json.get("props").isArray() ? json.get("props").size() : 0;
                        log.info("获取分类 {} 属性成功: {} 个属性", categoryId, propsCount);
                        return json;
                    } else {
                        log.warn("获取分类属性响应格式异常: {}", respBody.substring(0, Math.min(200, respBody.length())));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("获取分类属性失败: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 给属性添加值
     * @return 新添加值的ID，失败返回null
     */
    private Integer addPropertyValue(int propId, String value) {
        try {
            String token = tokenManager.getToken();
            if (token == null) return null;

            // 获取seller_id和store_id
            var userInfo = tokenManager.getUserInfo();
            if (userInfo == null) return null;

            Long sellerId = userInfo.getSellerId();
            String storeId = tokenManager.getCurrentStoreId();

            if (sellerId == null || storeId == null) {
                log.warn("缺少seller_id或store_id");
                return null;
            }

            String nonce = String.valueOf(System.currentTimeMillis());
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("value", value);
            payload.put("seller_id", sellerId);
            payload.put("store_id", Integer.parseInt(storeId));

            Request request = new Request.Builder()
                    .url(KILIMALL_API_BASE + "/basegoods/v1/property/" + propId + "/value")
                    .header("AccessToken", token)
                    .header("Request-Nonce", nonce)
                    .header("kili-language", "zh")
                    .header("Content-Type", "application/json")
                    .header("Origin", "https://seller.kilimall.ke")
                    .header("Referer", "https://seller.kilimall.ke/")
                    .post(RequestBody.create(objectMapper.writeValueAsString(payload),
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                String respBody = response.body() != null ? response.body().string() : "";
                log.info("添加属性值响应: {}", respBody);
                
                if (response.isSuccessful() && !respBody.isEmpty()) {
                    JsonNode json = objectMapper.readTree(respBody);
                    if (json.has("code") && json.get("code").asInt() == 0) {
                        JsonNode data = json.get("data");
                        if (data != null && data.has("id")) {
                            int newValueId = data.get("id").asInt();
                            log.info("成功添加属性值: {} -> {} (ID: {})", propId, value, newValueId);
                            return newValueId;
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("添加属性值失败: {}", e.getMessage());
        }
        return null;
    }

    // ==================== 价格计算 ====================

    /**
     * 计算价格 (人民币 -> KSH)
     */
    private double calculatePrice(String priceStr) {
        try {
            if (priceStr == null || priceStr.isEmpty()) {
                return 0;
            }
            // 提取数字
            String numStr = priceStr.replaceAll("[^0-9.]", "");
            double cnyPrice = Double.parseDouble(numStr);
            
            // 汇率转换 (1 CNY ≈ 19 KSH) + 利润加成
            double kshPrice = cnyPrice * 19 * 1.5; // 50%利润
            
            // 取整到10
            return Math.ceil(kshPrice / 10) * 10;
        } catch (Exception e) {
            return 0;
        }
    }

    // ==================== 创建商品草稿 ====================

    /**
     * 创建商品草稿 - 完全按照Python实现的格式
     */
    private boolean createProductDraft(Product product, List<String> imageUrls, 
            String whiteBgUrl, String videoUrl, double price) throws IOException {
        String token = tokenManager.getToken();
        if (token == null) {
            throw new RuntimeException("未登录或Token无效");
        }

        // 检查分类ID
        String categoryId = product.getKilimallCategoryId();
        if (categoryId == null || categoryId.isEmpty()) {
            log.warn("商品没有匹配到分类，使用默认分类");
            categoryId = "8035"; // 默认分类
        }

        // ========== 获取分类规格信息 ==========
        JsonNode categoryInfo = getCategoryAttributes(categoryId);
        JsonNode specs = categoryInfo != null ? categoryInfo.get("specs") : null;
        
        // 解析商品的Manjaro规格
        Map<String, List<String>> manjaroSpecs = parseManjaroSpecifications(product.getSpecifications());
        log.info("Manjaro规格: {}", manjaroSpecs);
        
        // 映射规格到Kilimall
        List<SpecMapping> mappedSpecs = mapSpecificationsToKilimall(manjaroSpecs, specs, categoryId);
        log.info("映射后规格: {} 个", mappedSpecs.size());
        
        // 如果没有映射到规格，使用默认Color规格
        if (mappedSpecs.isEmpty()) {
            log.info("没有映射到规格，使用默认Color规格");
            SpecMapping defaultSpec = new SpecMapping();
            defaultSpec.specId = 1379;
            defaultSpec.specName = "Color";
            defaultSpec.values = new ArrayList<>();
            defaultSpec.values.add(new SpecValueMapping(1000218072, "Basic colors"));
            mappedSpecs.add(defaultSpec);
        }

        // ========== 构建内部draftData对象 ==========
        ObjectNode draftData = objectMapper.createObjectNode();
        draftData.put("version", "v2");
        
        // 规格ID列表 - 动态生成
        ArrayNode specIds = objectMapper.createArrayNode();
        for (SpecMapping spec : mappedSpecs) {
            specIds.add(spec.specId);
        }
        draftData.set("spec", specIds);
        
        // 选中的规格列表 - 动态生成
        ArrayNode selectedSpecList = objectMapper.createArrayNode();
        for (SpecMapping spec : mappedSpecs) {
            ObjectNode specItem = objectMapper.createObjectNode();
            specItem.put("id", spec.specId);
            specItem.put("name", spec.specName);
            ArrayNode chooseList = objectMapper.createArrayNode();
            for (SpecValueMapping val : spec.values) {
                ObjectNode chooseItem = objectMapper.createObjectNode();
                chooseItem.put("id", val.valueId);
                chooseItem.put("value", val.valueName);
                chooseList.add(chooseItem);
            }
            specItem.set("chooseList", chooseList);
            selectedSpecList.add(specItem);
        }
        draftData.set("selectedSpecList", selectedSpecList);
        
        // 分类 - 使用完整路径
        ObjectNode selectCategory = objectMapper.createObjectNode();
        selectCategory.put("id", Integer.parseInt(categoryId));
        String categoryFullPath = getCategoryFullPath(categoryId);
        selectCategory.put("name", categoryFullPath != null ? categoryFullPath : "Default");
        draftData.set("selectCategory", selectCategory);

        // ========== 商品表单 draftForm ==========
        ObjectNode draftForm = objectMapper.createObjectNode();
        draftForm.put("title", product.getTitle());
        draftForm.put("brandId", 1207);
        
        // 视频URL
        draftForm.put("videoSrc", videoUrl != null ? videoUrl : "");
        
        // 规格属性 specification - 按Python格式，填充分类属性
        ArrayNode specificationArray = buildCategorySpecification(categoryId);
        draftForm.set("specification", specificationArray);
        if (specificationArray.size() > 0) {
            log.info("已设置 {} 个分类属性到specification", specificationArray.size());
        }

        // 商品图片
        ArrayNode productImages = objectMapper.createArrayNode();
        for (int i = 0; i < imageUrls.size(); i++) {
            String serverPath = imageUrls.get(i);
            ObjectNode imgObj = objectMapper.createObjectNode();
            imgObj.put("url", serverPath);
            imgObj.put("name", "image_" + (i + 1) + ".jpg");
            imgObj.put("status", "finished");
            imgObj.put("fullUrl", "https://img.kilimall.com/" + serverPath);
            imgObj.put("index", i);
            productImages.add(imgObj);
        }
        draftForm.set("productImages", productImages);

        // 白底图
        ArrayNode whiteBgImages = objectMapper.createArrayNode();
        if (whiteBgUrl != null && !whiteBgUrl.isEmpty()) {
            ObjectNode wbImg = objectMapper.createObjectNode();
            wbImg.put("filename", whiteBgUrl);
            wbImg.put("url", whiteBgUrl);
            wbImg.put("fileUrl", "https://img.kilimall.com/" + whiteBgUrl);
            whiteBgImages.add(wbImg);
        }
        draftForm.set("whiteProductImage", whiteBgImages);
        draftForm.set("sizeChartImage", objectMapper.createArrayNode());
        
        // 支付方式
        ArrayNode payMethod = objectMapper.createArrayNode();
        payMethod.add(1);
        draftForm.set("payMethodGoods", payMethod);
        
        // 详情内容 detailContent - 按Python格式构建
        log.info("商品描述: {}", product.getDescription());
        draftForm.set("detailContent", buildDetailContent(product.getDescription(), imageUrls));
        draftForm.put("_detailContent", "");

        // 主图URL
        String mainImage = "";
        if (!imageUrls.isEmpty()) {
            mainImage = "https://img.kilimall.com/" + imageUrls.get(0);
        }

        // SKU数据 - 动态生成笛卡尔积组合
        ArrayNode dataSku = generateSkuCombinations(mappedSpecs, price, mainImage);
        draftForm.set("dataSku", dataSku);
        log.info("生成 {} 个SKU", dataSku.size());
        
        // 其他必要字段 - 使用商品实际数据
        draftForm.put("liquid", 0);
        draftForm.put("taxType", "");
        
        // 包装清单 box
        String packingList = product.getPackingList();
        draftForm.put("box", packingList != null && !packingList.isEmpty() ? packingList : "1 * Product");
        
        // 重量 roughweight - 从weight字符串提取数字
        draftForm.put("roughweight", extractWeightNumber(product.getWeight()));
        
        draftForm.put("tocharge", 0);
        draftForm.put("magnetic", 0);
        draftForm.put("special", 0);
        draftForm.put("compress", 0);
        draftForm.put("storeClass", 100015867);
        draftForm.put("saveput", 1);
        draftForm.put("areatitle", "商品简介");
        draftForm.put("warehouse", 1003);
        draftForm.put("productType", 1);
        draftForm.put("shape", 4);
        
        // 尺寸 - 从dimensions解析
        String[] dims = parseDimensions(product.getDimensions());
        draftForm.put("length", dims[0]);
        draftForm.put("width", dims[1]);
        draftForm.put("height", dims[2]);
        
        draftForm.put("isFragile", 0);
        draftForm.put("shippingType", 10);
        draftForm.put("hsCode", "");
        draftForm.put("hsTradeName", "");
        draftForm.put("hsAttribute", "");
        draftForm.put("chineseName", "");
        draftForm.put("declaredValue", "");
        draftForm.put("prepaymentState", -1);

        draftData.set("draftForm", draftForm);

        // ========== 构建外层product_data ==========
        ObjectNode productData = objectMapper.createObjectNode();
        productData.put("regionId", 6);
        productData.put("categoryId", Integer.parseInt(categoryId));
        productData.put("title", product.getTitle());
        productData.put("draftData", objectMapper.writeValueAsString(draftData));
        productData.put("image", mainImage);

        String nonce = String.valueOf(System.currentTimeMillis());
        String requestBody = objectMapper.writeValueAsString(productData);
        log.info("创建草稿请求: {}", requestBody.substring(0, Math.min(500, requestBody.length())));
        
        Request request = new Request.Builder()
                .url(KILIMALL_API_BASE + "/drafts")
                .header("AccessToken", token)
                .header("Request-Nonce", nonce)
                .header("kili-language", "zh")
                .header("Content-Type", "application/json")
                .header("Origin", "https://seller.kilimall.ke")
                .header("Referer", "https://seller.kilimall.ke/")
                .post(RequestBody.create(requestBody, MediaType.parse("application/json")))
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            String respBody = response.body() != null ? response.body().string() : "";
            log.info("创建草稿响应: {} - {}", response.code(), respBody.substring(0, Math.min(500, respBody.length())));
            
            if (response.isSuccessful() && !respBody.isEmpty()) {
                JsonNode json = objectMapper.readTree(respBody);
                if (json.has("code") && json.get("code").asInt() == 0) {
                    return true;
                }
                log.error("创建草稿API返回错误: {}", respBody);
            }
        }

        return false;
    }

    // ==================== 工具方法 ====================

    /**
     * 构建默认规格属性 specification - 按Python格式
     */
    private ArrayNode buildDefaultSpecifications() {
        ArrayNode specs = objectMapper.createArrayNode();
        
        // 按Python版本的格式
        int[][] specDefs = {
            {84, 0}, // Warranty
            {150, 0}, // Gender
            {299, 0}, // Metal Stamp
            {300, 0}, // Gem Type
            {1380, 0}, // Type
            {1381, 0}, // Material
            {1382, 0}, // Style
            {1383, 0}, // Shape
            {1384, 0}, // Length
            {1385, 0}, // Width
            {1386, 0}, // Diameter
            {1387, 0}  // Weight(g)
        };
        String[] specNames = {"Warranty", "Gender", "Metal Stamp", "Gem Type", "Type", 
                              "Material", "Style", "Shape", "Length", "Width", "Diameter", "Weight(g)"};
        
        for (int i = 0; i < specDefs.length; i++) {
            ObjectNode spec = objectMapper.createObjectNode();
            ObjectNode parent = objectMapper.createObjectNode();
            parent.put("label", specNames[i]);
            parent.put("value", specDefs[i][0]);
            spec.set("parent", parent);
            spec.put("label", "");
            spec.put("value", "");
            specs.add(spec);
        }
        
        return specs;
    }
    
    /**
     * 构建分类属性 specification - 从API获取属性并填充Other值
     * 只处理 isCustom=true 的属性（按Python逻辑）
     * 格式: {"parent": {"label": "Warranty", "value": 84}, "label": "Other", "value": 12345}
     */
    private ArrayNode buildCategorySpecification(String categoryId) {
        ArrayNode specificationList = objectMapper.createArrayNode();
        
        try {
            JsonNode categoryInfo = getCategoryAttributes(categoryId);
            if (categoryInfo == null) {
                log.warn("无法获取分类 {} 的属性信息，使用默认规格", categoryId);
                return buildDefaultSpecifications();
            }
            
            JsonNode props = categoryInfo.get("props");
            if (props == null || !props.isArray()) {
                log.warn("分类 {} 没有props属性", categoryId);
                return buildDefaultSpecifications();
            }
            
            String otherValue = defaultPropValue != null ? defaultPropValue : "Other";
            int filledCount = 0;
            
            for (JsonNode prop : props) {
                int propId = prop.get("id").asInt();
                String propName = prop.get("name").asText();
                boolean isCustom = prop.has("isCustom") && prop.get("isCustom").asBoolean();
                
                // 只处理支持自定义的属性（isCustom=true）- 按Python逻辑
                if (!isCustom) {
                    continue;
                }
                
                // 查找"Other"值的ID
                JsonNode values = prop.get("values");
                Integer otherValueId = null;
                
                if (values != null && values.isArray()) {
                    for (JsonNode v : values) {
                        String val = v.has("value") ? v.get("value").asText() : "";
                        if (otherValue.equalsIgnoreCase(val)) {
                            otherValueId = v.get("id").asInt();
                            log.debug("属性 {} 已有 {} 值，ID: {}", propName, otherValue, otherValueId);
                            break;
                        }
                    }
                }
                
                // 如果没有找到Other值，尝试添加
                if (otherValueId == null) {
                    log.info("属性 {} 没有'{}'值，正在添加...", propName, otherValue);
                    Integer newValueId = addPropertyValue(propId, otherValue);
                    if (newValueId != null) {
                        otherValueId = newValueId;
                        log.info("成功添加属性 {} = {} (ID: {})", propName, otherValue, otherValueId);
                    } else {
                        log.warn("无法添加属性 {} 的'{}'值", propName, otherValue);
                    }
                }
                
                // 如果有Other值ID，添加到specification
                if (otherValueId != null) {
                    ObjectNode spec = objectMapper.createObjectNode();
                    ObjectNode parent = objectMapper.createObjectNode();
                    parent.put("label", propName);
                    parent.put("value", propId);
                    spec.set("parent", parent);
                    spec.put("label", otherValue);
                    spec.put("value", otherValueId);
                    specificationList.add(spec);
                    filledCount++;
                    log.info("已设置 {} = {} (ID: {})", propName, otherValue, otherValueId);
                }
            }
            
            log.info("分类 {} 共填充 {} 个属性到specification", categoryId, filledCount);
            
        } catch (Exception e) {
            log.warn("构建分类specification失败: {}", e.getMessage());
            return buildDefaultSpecifications();
        }
        
        return specificationList;
    }
    
    /**
     * 构建详情内容 detailContent - 按Python格式
     */
    private ArrayNode buildDetailContent(String description, List<String> imageUrls) {
        ArrayNode detailContent = objectMapper.createArrayNode();
        
        // WhatsApp图片 - 使用已上传的URL
        String whatsappImageUrl = null;
        if (uploadedWhatsappImgUrl != null && !uploadedWhatsappImgUrl.isEmpty()) {
            whatsappImageUrl = "https://img.kilimall.com/" + uploadedWhatsappImgUrl;
        }
        
        // 1. WhatsApp联系信息
        ObjectNode whatsappText = objectMapper.createObjectNode();
        whatsappText.put("type", "text");
        whatsappText.put("content", "Hello, this is our official WhatsApp +86 16680531357\n" +
                "If you have any questions, please contact our WhatsApp. Additionally, we will share more exclusive discounts and new arrival products with you on WhatsApp.");
        detailContent.add(whatsappText);
        
        // 2. 商品图片（至少10张，不包括WhatsApp图片）
        if (imageUrls != null && !imageUrls.isEmpty()) {
            // 分离WhatsApp图片和商品图片
            List<String> productImages = new ArrayList<>();
            for (String serverPath : imageUrls) {
                // 排除WhatsApp图片（通过比较已上传的路径）
                if (uploadedWhatsappImgUrl != null && serverPath.equals(uploadedWhatsappImgUrl)) {
                    continue;
                }
                productImages.add(serverPath);
            }
            
            // 确保至少10张商品图片（如果不够，重复填充）
            int minImages = 10;
            if (!productImages.isEmpty()) {
                List<String> originalImages = new ArrayList<>(productImages);
                while (productImages.size() < minImages) {
                    int needed = minImages - productImages.size();
                    for (int i = 0; i < Math.min(needed, originalImages.size()); i++) {
                        productImages.add(originalImages.get(i));
                    }
                }
                
                // 添加所有商品图片到详情
                for (String serverPath : productImages) {
                    ObjectNode imgContent = objectMapper.createObjectNode();
                    imgContent.put("type", "image");
                    imgContent.put("content", "https://img.kilimall.com/" + serverPath);
                    detailContent.add(imgContent);
                }
            }
        }
        
        // 3. 添加WhatsApp图片（放在商品图片之后，描述之前）
        if (whatsappImageUrl != null) {
            ObjectNode whatsappImg = objectMapper.createObjectNode();
            whatsappImg.put("type", "image");
            whatsappImg.put("content", whatsappImageUrl);
            detailContent.add(whatsappImg);
            log.info("图文详情添加WhatsApp图片: {}", whatsappImageUrl);
        }
        
        // 4. 商品描述
        if (description != null && !description.isEmpty()) {
            String[] parts = description.split(",");
            for (String part : parts) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    ObjectNode textContent = objectMapper.createObjectNode();
                    textContent.put("type", "text");
                    textContent.put("content", trimmed);
                    detailContent.add(textContent);
                }
            }
        }
        
        // 如果没有内容，添加默认
        if (detailContent.size() == 0) {
            ObjectNode defaultText = objectMapper.createObjectNode();
            defaultText.put("type", "text");
            defaultText.put("content", "商品详情");
            detailContent.add(defaultText);
        }
        
        return detailContent;
    }
    
    /**
     * 从重量字符串提取数字
     */
    private String extractWeightNumber(String weightStr) {
        if (weightStr == null || weightStr.isEmpty()) {
            return "100"; // 默认重量
        }
        
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)");
        java.util.regex.Matcher matcher = pattern.matcher(weightStr);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return "100";
    }
    
    /**
     * 解析尺寸字符串，返回 [长, 宽, 高]
     */
    private String[] parseDimensions(String dimensions) {
        if (dimensions == null || dimensions.isEmpty()) {
            return new String[]{"10", "8", "3"}; // 默认尺寸
        }
        
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)");
        java.util.regex.Matcher matcher = pattern.matcher(dimensions);
        
        List<String> numbers = new ArrayList<>();
        while (matcher.find()) {
            numbers.add(matcher.group(1));
        }
        
        if (numbers.size() >= 3) {
            return new String[]{numbers.get(0), numbers.get(1), numbers.get(2)};
        } else if (numbers.size() == 2) {
            return new String[]{numbers.get(0), numbers.get(1), "3"};
        } else if (numbers.size() == 1) {
            return new String[]{numbers.get(0), numbers.get(0), "3"};
        }
        return new String[]{"10", "8", "3"};
    }

    /**
     * 获取分类的完整路径名称
     */
    private String getCategoryFullPath(String categoryId) {
        try {
            Optional<KilimallCategory> categoryOpt = kilimallCategoryRepository.findByCategoryId(categoryId);
            if (categoryOpt.isPresent()) {
                KilimallCategory category = categoryOpt.get();
                String fullPath = category.getFullPath();
                if (fullPath != null && !fullPath.isEmpty()) {
                    return fullPath;
                }
                return category.getName();
            }
        } catch (Exception e) {
            log.warn("获取分类路径失败: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 构建分类属性数组 - 为所有必填属性设置默认值"Other"
     */
    private ArrayNode buildCategoryProps(String categoryId) {
        ArrayNode propsArray = objectMapper.createArrayNode();
        
        try {
            JsonNode categoryInfo = getCategoryAttributes(categoryId);
            if (categoryInfo == null) {
                log.warn("无法获取分类 {} 的属性信息", categoryId);
                return propsArray;
            }
            
            JsonNode props = categoryInfo.get("props");
            if (props == null || !props.isArray()) {
                return propsArray;
            }
            
            for (JsonNode prop : props) {
                int propId = prop.get("id").asInt();
                String propName = prop.get("name").asText();
                boolean isRequired = prop.has("isRequired") && prop.get("isRequired").asBoolean();
                boolean isCustom = prop.has("isCustom") && prop.get("isCustom").asBoolean();
                
                // 查找"Other"值的ID，如果没有则使用自定义值
                JsonNode values = prop.get("values");
                Integer otherValueId = null;
                String otherValue = defaultPropValue != null ? defaultPropValue : "Other";
                
                if (values != null && values.isArray()) {
                    for (JsonNode v : values) {
                        String val = v.has("value") ? v.get("value").asText() : "";
                        if (otherValue.equalsIgnoreCase(val)) {
                            otherValueId = v.get("id").asInt();
                            break;
                        }
                    }
                }
                
                // 构建属性对象
                ObjectNode propObj = objectMapper.createObjectNode();
                propObj.put("id", propId);
                propObj.put("name", propName);
                
                ArrayNode chooseList = objectMapper.createArrayNode();
                ObjectNode chooseItem = objectMapper.createObjectNode();
                
                if (otherValueId != null) {
                    // 使用已有的值ID
                    chooseItem.put("id", otherValueId);
                    chooseItem.put("value", otherValue);
                } else if (isCustom) {
                    // 支持自定义，使用自定义值
                    chooseItem.put("id", 0);
                    chooseItem.put("value", otherValue);
                    chooseItem.put("isCustom", true);
                } else {
                    // 不支持自定义，尝试使用第一个可用值
                    if (values != null && values.isArray() && values.size() > 0) {
                        JsonNode firstVal = values.get(0);
                        chooseItem.put("id", firstVal.get("id").asInt());
                        chooseItem.put("value", firstVal.get("value").asText());
                    } else {
                        // 没有可用值，跳过
                        continue;
                    }
                }
                
                chooseList.add(chooseItem);
                propObj.set("chooseList", chooseList);
                propsArray.add(propObj);
                
                log.debug("属性 {} ({}) 设置为: {}", propName, propId, 
                    chooseItem.has("value") ? chooseItem.get("value").asText() : "N/A");
            }
            
            log.info("分类 {} 共设置 {} 个属性", categoryId, propsArray.size());
            
        } catch (Exception e) {
            log.warn("构建分类属性失败: {}", e.getMessage());
        }
        
        return propsArray;
    }

    private void downloadFile(String url, Path target) throws IOException {
        try (InputStream in = new URL(url).openStream()) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private String getExtension(String url) {
        int idx = url.lastIndexOf('.');
        if (idx > 0 && idx < url.length() - 1) {
            String ext = url.substring(idx);
            int queryIdx = ext.indexOf('?');
            if (queryIdx > 0) ext = ext.substring(0, queryIdx);
            if (ext.length() <= 5) return ext;
        }
        return ".jpg";
    }

    private void cleanupTempFiles(Long productId) {
        try {
            Path productDir = TEMP_DIR.resolve(String.valueOf(productId));
            if (Files.exists(productDir)) {
                Files.walk(productDir)
                        .sorted((a, b) -> -a.compareTo(b))
                        .forEach(path -> {
                            try {
                                Files.delete(path);
                            } catch (IOException ignored) {
                            }
                        });
            }
        } catch (IOException ignored) {
        }
    }

    // ==================== 规格映射相关 ====================

    /**
     * 规格映射内部类
     */
    private static class SpecMapping {
        int specId;
        String specName;
        List<SpecValueMapping> values = new ArrayList<>();
    }

    /**
     * 规格值映射内部类
     */
    private static class SpecValueMapping {
        int valueId;
        String valueName;

        SpecValueMapping(int id, String name) {
            this.valueId = id;
            this.valueName = name;
        }
    }

    /**
     * 解析Manjaro规格JSON字符串
     * @param specificationsJson JSON格式的规格，如 {"颜色": "黑色,白色", "尺寸": "S,M,L"}
     * @return 规格名到值列表的映射
     */
    private Map<String, List<String>> parseManjaroSpecifications(String specificationsJson) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        
        if (specificationsJson == null || specificationsJson.isEmpty()) {
            return result;
        }
        
        try {
            JsonNode specsNode = objectMapper.readTree(specificationsJson);
            Iterator<Map.Entry<String, JsonNode>> fields = specsNode.fields();
            
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String specName = entry.getKey();
                String specValue = entry.getValue().asText();
                
                // 过滤掉发货仓库相关的规格
                String specNameLower = specName.toLowerCase();
                if (specNameLower.contains("发货仓库") || specNameLower.contains("warehouse") || 
                    specNameLower.contains("仓库") || specNameLower.contains("发货")) {
                    continue;
                }
                
                // 拆分多个值
                List<String> values = new ArrayList<>();
                for (String v : specValue.split(",")) {
                    String trimmed = v.trim();
                    if (!trimmed.isEmpty()) {
                        values.add(trimmed);
                    }
                }
                
                if (!values.isEmpty()) {
                    result.put(specName, values);
                }
            }
        } catch (Exception e) {
            log.warn("解析规格JSON失败: {}", e.getMessage());
        }
        
        return result;
    }

    /**
     * 将Manjaro规格映射到Kilimall规格
     * 如果分类只有一个规格，则将所有Manjaro规格组合成一个
     * 例如: Color=黑,白 + Size=L,XL -> Color=黑-L, 黑-XL, 白-L, 白-XL
     */
    private List<SpecMapping> mapSpecificationsToKilimall(Map<String, List<String>> manjaroSpecs, 
            JsonNode kilimallSpecs, String categoryId) {
        List<SpecMapping> result = new ArrayList<>();
        
        if (manjaroSpecs.isEmpty() || kilimallSpecs == null || !kilimallSpecs.isArray()) {
            return result;
        }
        
        // 规格名称映射规则 - 支持中英文双向映射
        Map<String, List<String>> nameMapping = new HashMap<>();
        nameMapping.put("颜色", Arrays.asList("color", "colour"));
        nameMapping.put("color", Arrays.asList("颜色", "colour"));
        nameMapping.put("colour", Arrays.asList("颜色", "color"));
        nameMapping.put("尺寸", Arrays.asList("size", "尺码"));
        nameMapping.put("size", Arrays.asList("尺寸", "尺码"));
        nameMapping.put("尺码", Arrays.asList("size", "尺寸"));
        nameMapping.put("材质", Arrays.asList("material"));
        nameMapping.put("material", Arrays.asList("材质"));
        nameMapping.put("型号", Arrays.asList("model", "type"));
        nameMapping.put("model", Arrays.asList("型号", "type"));
        nameMapping.put("type", Arrays.asList("型号", "model"));
        
        // 统计Kilimall分类有多少个规格
        int kilimallSpecCount = kilimallSpecs.size();
        log.info("Kilimall分类 {} 有 {} 个规格", categoryId, kilimallSpecCount);
        
        // 如果Kilimall只有1个规格，但Manjaro有多个规格，需要合并
        if (kilimallSpecCount == 1 && manjaroSpecs.size() > 1) {
            log.info("Kilimall只有1个规格，Manjaro有{}个规格，进行合并", manjaroSpecs.size());
            return mergeSpecsIntoOne(manjaroSpecs, kilimallSpecs.get(0));
        }
        
        // 正常映射流程
        for (Map.Entry<String, List<String>> entry : manjaroSpecs.entrySet()) {
            String manjaroSpecName = entry.getKey();
            List<String> manjaroValues = entry.getValue();
            
            // 查找匹配的Kilimall规格
            JsonNode matchedSpec = findMatchingKilimallSpec(manjaroSpecName, kilimallSpecs, nameMapping);
            
            if (matchedSpec != null) {
                SpecMapping mapping = new SpecMapping();
                mapping.specId = matchedSpec.get("id").asInt();
                mapping.specName = matchedSpec.has("name") ? matchedSpec.get("name").asText() : "Unknown";
                
                JsonNode existingValues = matchedSpec.get("values");
                
                // 为每个Manjaro值找到或创建Kilimall值
                for (String manjaroValue : manjaroValues) {
                    SpecValueMapping valueMapping = findOrCreateSpecValue(
                        mapping.specId, manjaroValue, existingValues);
                    if (valueMapping != null) {
                        mapping.values.add(valueMapping);
                    }
                }
                
                if (!mapping.values.isEmpty()) {
                    result.add(mapping);
                    log.info("规格映射成功: {} -> {} (ID: {}), {} 个值", 
                        manjaroSpecName, mapping.specName, mapping.specId, mapping.values.size());
                }
            } else {
                log.warn("未找到匹配的Kilimall规格: {}", manjaroSpecName);
            }
        }
        
        // 如果没有任何规格映射成功，但Kilimall有规格，尝试合并所有Manjaro规格到第一个Kilimall规格
        if (result.isEmpty() && kilimallSpecCount > 0 && !manjaroSpecs.isEmpty()) {
            log.info("没有规格映射成功，尝试合并所有Manjaro规格到Kilimall第一个规格");
            return mergeSpecsIntoOne(manjaroSpecs, kilimallSpecs.get(0));
        }
        
        return result;
    }
    
    /**
     * 将多个Manjaro规格合并到一个Kilimall规格
     * 例如: Color=[黑,白], Size=[L,XL] -> [黑-L, 黑-XL, 白-L, 白-XL]
     */
    private List<SpecMapping> mergeSpecsIntoOne(Map<String, List<String>> manjaroSpecs, JsonNode kilimallSpec) {
        List<SpecMapping> result = new ArrayList<>();
        
        int specId = kilimallSpec.get("id").asInt();
        String specName = kilimallSpec.has("name") ? kilimallSpec.get("name").asText() : "Color";
        JsonNode existingValues = kilimallSpec.get("values");
        
        log.info("合并规格到: {} (ID: {})", specName, specId);
        
        // 收集所有规格的值列表
        List<List<String>> allValueLists = new ArrayList<>();
        List<String> specNames = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : manjaroSpecs.entrySet()) {
            specNames.add(entry.getKey());
            allValueLists.add(entry.getValue());
        }
        
        // 生成笛卡尔积组合
        List<String> combinedValues = new ArrayList<>();
        generateCombinations(allValueLists, 0, new ArrayList<>(), combinedValues);
        
        log.info("生成 {} 个组合值", combinedValues.size());
        
        // 限制组合数量，避免太多
        int maxCombinations = 50;
        if (combinedValues.size() > maxCombinations) {
            log.warn("组合数量 {} 超过限制 {}，截取前 {} 个", combinedValues.size(), maxCombinations, maxCombinations);
            combinedValues = combinedValues.subList(0, maxCombinations);
        }
        
        SpecMapping mapping = new SpecMapping();
        mapping.specId = specId;
        mapping.specName = specName;
        
        // 为每个组合值创建规格值
        for (String combinedValue : combinedValues) {
            SpecValueMapping valueMapping = findOrCreateSpecValue(specId, combinedValue, existingValues);
            if (valueMapping != null) {
                mapping.values.add(valueMapping);
            }
        }
        
        if (!mapping.values.isEmpty()) {
            result.add(mapping);
            log.info("合并规格成功: {} 个组合值", mapping.values.size());
        }
        
        return result;
    }
    
    /**
     * 递归生成组合
     */
    private void generateCombinations(List<List<String>> lists, int depth, 
            List<String> current, List<String> result) {
        if (depth == lists.size()) {
            // 用 "-" 连接各个值
            result.add(String.join("-", current));
            return;
        }
        
        for (String value : lists.get(depth)) {
            // 简化值名称（去掉括号内容，限制长度）
            String simplified = simplifyValue(value);
            current.add(simplified);
            generateCombinations(lists, depth + 1, current, result);
            current.remove(current.size() - 1);
        }
    }
    
    /**
     * 简化规格值（去掉括号内容，限制长度）
     */
    private String simplifyValue(String value) {
        // 去掉括号及其内容
        String simplified = value.replaceAll("\\s*\\([^)]*\\)", "").trim();
        // 限制长度
        if (simplified.length() > 20) {
            simplified = simplified.substring(0, 20);
        }
        return simplified.isEmpty() ? value.substring(0, Math.min(20, value.length())) : simplified;
    }

    /**
     * 查找匹配的Kilimall规格
     */
    private JsonNode findMatchingKilimallSpec(String manjaroSpecName, JsonNode kilimallSpecs, 
            Map<String, List<String>> nameMapping) {
        String manjaroLower = manjaroSpecName.toLowerCase().replaceAll("[：:]", "").trim();
        
        // 获取可能的匹配关键词
        List<String> searchKeywords = new ArrayList<>();
        searchKeywords.add(manjaroLower);
        
        // 从映射表获取同义词
        if (nameMapping.containsKey(manjaroLower)) {
            searchKeywords.addAll(nameMapping.get(manjaroLower));
        }
        // 也检查原始名称（可能是中文）
        if (nameMapping.containsKey(manjaroSpecName)) {
            searchKeywords.addAll(nameMapping.get(manjaroSpecName));
        }
        
        log.info("规格 '{}' 搜索关键词: {}", manjaroSpecName, searchKeywords);
        
        // 在Kilimall规格中查找
        for (JsonNode spec : kilimallSpecs) {
            String specName = spec.has("name") ? spec.get("name").asText().toLowerCase() : "";
            String displayName = spec.has("displayName") ? spec.get("displayName").asText().toLowerCase() : "";
            
            for (String keyword : searchKeywords) {
                String keywordLower = keyword.toLowerCase();
                // 精确匹配或包含匹配
                if (specName.equals(keywordLower) || displayName.equals(keywordLower) ||
                    specName.contains(keywordLower) || keywordLower.contains(specName) ||
                    displayName.contains(keywordLower) || keywordLower.contains(displayName)) {
                    log.info("规格匹配成功: {} -> {} (Kilimall: {})", manjaroSpecName, keyword, specName);
                    return spec;
                }
            }
        }
        
        log.warn("未找到匹配的Kilimall规格: {}, 可用规格: {}", manjaroSpecName, getSpecNames(kilimallSpecs));
        return null;
    }
    
    /**
     * 获取规格名称列表（用于日志）
     */
    private String getSpecNames(JsonNode specs) {
        if (specs == null || !specs.isArray()) return "[]";
        List<String> names = new ArrayList<>();
        for (JsonNode spec : specs) {
            if (spec.has("name")) {
                names.add(spec.get("name").asText());
            }
        }
        return names.toString();
    }

    /**
     * 查找或创建规格值
     */
    private SpecValueMapping findOrCreateSpecValue(int specId, String valueName, JsonNode existingValues) {
        // 先在现有值中查找精确匹配
        if (existingValues != null && existingValues.isArray()) {
            for (JsonNode v : existingValues) {
                String existingValue = v.has("value") ? v.get("value").asText() : "";
                if (existingValue.equalsIgnoreCase(valueName)) {
                    return new SpecValueMapping(v.get("id").asInt(), existingValue);
                }
            }
        }
        
        // 没找到，尝试创建新值
        Integer newValueId = createSpecValue(specId, valueName);
        if (newValueId != null) {
            return new SpecValueMapping(newValueId, valueName);
        }
        
        return null;
    }

    /**
     * 创建新的规格值
     * @return 新值的ID，失败返回null
     */
    private Integer createSpecValue(int specId, String value) {
        try {
            String token = tokenManager.getToken();
            if (token == null) return null;

            var userInfo = tokenManager.getUserInfo();
            if (userInfo == null) return null;

            Long sellerId = userInfo.getSellerId();
            String storeId = tokenManager.getCurrentStoreId();

            if (sellerId == null || storeId == null) {
                log.warn("缺少seller_id或store_id，无法创建规格值");
                return null;
            }

            String nonce = String.valueOf(System.currentTimeMillis());
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("value", value);
            payload.put("seller_id", sellerId);
            payload.put("store_id", Integer.parseInt(storeId));

            Request request = new Request.Builder()
                    .url(KILIMALL_API_BASE + "/basegoods/v1/spec/" + specId + "/value")
                    .header("AccessToken", token)
                    .header("Request-Nonce", nonce)
                    .header("kili-language", "zh")
                    .header("Content-Type", "application/json")
                    .header("Origin", "https://seller.kilimall.ke")
                    .header("Referer", "https://seller.kilimall.ke/")
                    .post(RequestBody.create(objectMapper.writeValueAsString(payload),
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                String respBody = response.body() != null ? response.body().string() : "";
                log.info("创建规格值响应: {}", respBody);
                
                if (response.isSuccessful() && !respBody.isEmpty()) {
                    JsonNode json = objectMapper.readTree(respBody);
                    if (json.has("code") && json.get("code").asInt() == 0) {
                        JsonNode data = json.get("data");
                        if (data != null && data.has("id")) {
                            int newValueId = data.get("id").asInt();
                            log.info("成功创建规格值: {} -> {} (ID: {})", specId, value, newValueId);
                            return newValueId;
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("创建规格值失败: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 生成SKU笛卡尔积组合
     * @param mappedSpecs 映射后的规格列表
     * @param price 售价
     * @param mainImage 主图URL
     * @return SKU数组
     */
    private ArrayNode generateSkuCombinations(List<SpecMapping> mappedSpecs, double price, String mainImage) {
        ArrayNode dataSku = objectMapper.createArrayNode();
        
        if (mappedSpecs.isEmpty()) {
            // 没有规格，创建默认SKU
            ObjectNode sku = createSingleSku("1379:1000218072", 1379, "Color", 
                1000218072, "Basic colors", price, mainImage);
            dataSku.add(sku);
            return dataSku;
        }
        
        // 收集所有规格的值列表
        List<List<SpecValueMapping>> allValueLists = new ArrayList<>();
        for (SpecMapping spec : mappedSpecs) {
            allValueLists.add(spec.values);
        }
        
        // 生成笛卡尔积
        List<List<SpecValueMapping>> combinations = cartesianProduct(allValueLists);
        log.info("生成 {} 个SKU组合", combinations.size());
        
        int skuIndex = 0;
        for (List<SpecValueMapping> combination : combinations) {
            // 构建SKU key
            StringBuilder keyBuilder = new StringBuilder();
            ArrayNode skuSpecs = objectMapper.createArrayNode();
            ObjectNode dynamicFields = objectMapper.createObjectNode();
            
            for (int i = 0; i < combination.size(); i++) {
                SpecMapping spec = mappedSpecs.get(i);
                SpecValueMapping value = combination.get(i);
                
                if (keyBuilder.length() > 0) {
                    keyBuilder.append(";");
                }
                keyBuilder.append(spec.specId).append(":").append(value.valueId);
                
                // 构建specs数组
                ObjectNode skuSpec = objectMapper.createObjectNode();
                skuSpec.put("id", spec.specId);
                skuSpec.put("name", spec.specName);
                ArrayNode specValues = objectMapper.createArrayNode();
                ObjectNode specValue = objectMapper.createObjectNode();
                specValue.put("id", value.valueId);
                specValue.put("value", value.valueName);
                specValues.add(specValue);
                skuSpec.set("values", specValues);
                skuSpec.put("withImage", false);
                skuSpecs.add(skuSpec);
                
                // 动态字段
                dynamicFields.put("dynamic_" + spec.specId, value.valueName);
            }
            
            // 创建SKU对象
            ObjectNode sku = objectMapper.createObjectNode();
            sku.put("key", keyBuilder.toString());
            sku.put("salePrice", String.valueOf((int) price));
            sku.put("pCost", String.valueOf((int) (price * 0.5)));
            sku.put("idByVendor", "SKU-" + (skuIndex + 1));
            sku.put("listPrice", String.valueOf((int) (price * 2)));
            sku.set("specs", skuSpecs);
            sku.put("picture", "");
            sku.put("stock", "1000");
            sku.put("alertStock", "");
            sku.put("mainImage", mainImage);
            
            // 添加动态字段
            Iterator<Map.Entry<String, JsonNode>> fields = dynamicFields.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                sku.put(field.getKey(), field.getValue().asText());
            }
            
            dataSku.add(sku);
            skuIndex++;
        }
        
        return dataSku;
    }

    /**
     * 创建单个SKU
     */
    private ObjectNode createSingleSku(String key, int specId, String specName, 
            int valueId, String valueName, double price, String mainImage) {
        ObjectNode sku = objectMapper.createObjectNode();
        sku.put("key", key);
        sku.put("salePrice", String.valueOf((int) price));
        sku.put("pCost", String.valueOf((int) (price * 0.5)));
        sku.put("idByVendor", "");
        sku.put("listPrice", String.valueOf((int) (price * 2)));
        
        ArrayNode skuSpecs = objectMapper.createArrayNode();
        ObjectNode skuSpec = objectMapper.createObjectNode();
        skuSpec.put("id", specId);
        skuSpec.put("name", specName);
        ArrayNode specValues = objectMapper.createArrayNode();
        ObjectNode specValue = objectMapper.createObjectNode();
        specValue.put("id", valueId);
        specValue.put("value", valueName);
        specValues.add(specValue);
        skuSpec.set("values", specValues);
        skuSpec.put("withImage", false);
        skuSpecs.add(skuSpec);
        sku.set("specs", skuSpecs);
        
        sku.put("picture", "");
        sku.put("stock", "1000");
        sku.put("alertStock", "");
        sku.put("mainImage", mainImage);
        sku.put("dynamic_" + specId, valueName);
        
        return sku;
    }

    /**
     * 计算笛卡尔积
     */
    private <T> List<List<T>> cartesianProduct(List<List<T>> lists) {
        List<List<T>> result = new ArrayList<>();
        if (lists.isEmpty()) {
            result.add(new ArrayList<>());
            return result;
        }
        
        List<T> firstList = lists.get(0);
        List<List<T>> remainingProduct = cartesianProduct(lists.subList(1, lists.size()));
        
        for (T item : firstList) {
            for (List<T> remaining : remainingProduct) {
                List<T> combination = new ArrayList<>();
                combination.add(item);
                combination.addAll(remaining);
                result.add(combination);
            }
        }
        
        return result;
    }
    
    /**
     * 从classpath提取资源文件到临时目录
     */
    private File extractResourceToTemp(String resourceName) {
        try {
            org.springframework.core.io.ClassPathResource resource = 
                new org.springframework.core.io.ClassPathResource(resourceName);
            if (!resource.exists()) {
                return null;
            }
            
            Path tempFile = Files.createTempFile("resource_", "_" + resourceName);
            try (InputStream is = resource.getInputStream()) {
                Files.copy(is, tempFile, StandardCopyOption.REPLACE_EXISTING);
            }
            
            File file = tempFile.toFile();
            file.deleteOnExit(); // JVM退出时删除
            return file;
        } catch (Exception e) {
            log.warn("提取资源文件失败: {} - {}", resourceName, e.getMessage());
            return null;
        }
    }
}
