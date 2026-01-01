package com.migration.crawler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.migration.entity.Category;
import com.migration.entity.Product;
import com.migration.repository.CategoryRepository;
import com.migration.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 爬虫服务 - 从Manjaro爬取商品数据
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CrawlerService {

    private final CategoryRepository categoryRepository;
    private final ProductRepository productRepository;

    private static final String BASE_URL = "https://www.manjarosupply.com";
    private static final String SHOP_URL = BASE_URL + "/shop/";

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build();

    /**
     * 初始化分类 - 从Manjaro网站爬取所有分类
     */
    public int initializeCategories() {
        log.info("开始爬取Manjaro分类...");

        // 检查是否已有分类
        long existingCount = categoryRepository.count();
        if (existingCount > 0) {
            log.info("分类数据已存在（{} 个），跳过重复初始化", existingCount);
            return (int) existingCount;
        }

        try {
            Document doc = fetchDocument(SHOP_URL);
            if (doc == null) {
                log.error("无法获取主页");
                return 0;
            }

            List<Category> categories = extractCategories(doc);
            if (categories.isEmpty()) {
                log.warn("未提取到任何分类");
                return 0;
            }

            // 保存到数据库
            categoryRepository.saveAll(categories);
            log.info("成功保存 {} 个分类", categories.size());

            return categories.size();

        } catch (Exception e) {
            log.error("爬取分类失败", e);
            return 0;
        }
    }

    /**
     * 从页面提取分类
     */
    private List<Category> extractCategories(Document doc) {
        List<Category> categories = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();

        Pattern cateIdPattern = Pattern.compile("cate_id=(\\d+)");

        // 提取所有包含 cate_id 的链接
        Elements links = doc.select("a[href*=cate_id]");
        log.info("找到 {} 个分类链接", links.size());

        for (Element link : links) {
            String href = link.attr("href");
            String name = link.text().trim();

            if (name.isEmpty() || href.isEmpty()) continue;

            Matcher matcher = cateIdPattern.matcher(href);
            if (matcher.find()) {
                String cateId = matcher.group(1);

                // 去重
                if (seenIds.contains(cateId)) continue;
                seenIds.add(cateId);

                // 构建完整URL
                String fullUrl = href.startsWith("http") ? href :
                        BASE_URL + "/shop/index.php?act=search&op=index&cate_id=" + cateId;

                Category category = new Category();
                category.setName(name);
                category.setUrl(fullUrl);
                category.setStatus(0);

                categories.add(category);
            }
        }

        log.info("去重后共 {} 个分类", categories.size());
        return categories;
    }

    /**
     * 搜索Manjaro并爬取商品
     * @param keyword 搜索关键词
     * @param maxResults 最大结果数
     * @return 爬取到的商品列表
     */
    public List<Product> searchAndCrawl(String keyword, int maxResults) {
        List<Product> products = new ArrayList<>();
        
        try {
            // Manjaro搜索URL - 正确格式
            String searchUrl = BASE_URL + "/shop/?act=search&keyword=" + java.net.URLEncoder.encode(keyword, "UTF-8");
            log.info("搜索Manjaro: {}", searchUrl);
            
            Document doc = fetchDocument(searchUrl);
            if (doc == null) {
                log.warn("搜索页面获取失败");
                return products;
            }
            
            // 提取商品URL
            List<String> productUrls = extractProductUrls(doc);
            log.info("搜索到 {} 个商品", productUrls.size());
            
            // 爬取前N个商品
            int count = 0;
            for (String productUrl : productUrls) {
                if (count >= maxResults) break;
                
                try {
                    Product product = crawlProductDetailForSearch(productUrl);
                    if (product != null) {
                        products.add(product);
                        count++;
                    }
                    Thread.sleep(300);
                } catch (Exception e) {
                    log.warn("爬取商品失败: {}", productUrl);
                }
            }
            
        } catch (Exception e) {
            log.error("搜索Manjaro失败: {}", e.getMessage());
        }
        
        return products;
    }
    
    /**
     * 爬取商品详情 - 用于搜索结果（不需要分类信息，不验证必填字段）
     */
    private Product crawlProductDetailForSearch(String url) {
        try {
            Document doc = fetchDocument(url);
            if (doc == null) return null;

            String html = doc.html();
            Product product = new Product();
            product.setUrl(url);
            product.setStatus(0);

            // 标题
            Element summaryDiv = doc.selectFirst("div.ncs-goods-summary");
            if (summaryDiv != null) {
                Element h1 = summaryDiv.selectFirst("h1");
                if (h1 != null) {
                    product.setTitle(h1.text().trim());
                }
            }
            if (product.getTitle() == null || product.getTitle().isEmpty()) {
                Element titleTag = doc.selectFirst("title");
                if (titleTag != null) {
                    String title = titleTag.text();
                    title = title.replaceAll("\\s*-\\s*Manjaro.*$", "").trim();
                    product.setTitle(title);
                }
            }

            // 价格
            Element priceInput = doc.selectFirst("input#price, input[name=price]");
            if (priceInput != null) {
                product.setPrice(priceInput.attr("value"));
            }

            // 图片
            List<String> images = new ArrayList<>();
            Pattern imageListPattern = Pattern.compile("const imageList = \\{([^}]+)\\}", Pattern.DOTALL);
            Matcher imageListMatcher = imageListPattern.matcher(html);
            if (imageListMatcher.find()) {
                String imageListContent = imageListMatcher.group(1);
                Pattern urlPattern = Pattern.compile("\"[^\"]+\":\"(https?://[^\"]+\\.(?:jpeg|jpg|png))");
                Matcher urlMatcher = urlPattern.matcher(imageListContent);
                while (urlMatcher.find()) {
                    String imgUrl = urlMatcher.group(1);
                    imgUrl = imgUrl.split("\\?")[0].split("@")[0];
                    if (!images.contains(imgUrl)) {
                        images.add(imgUrl);
                    }
                }
            }
            if (images.isEmpty()) {
                Pattern imgPattern = Pattern.compile("src=\"(https://image\\.manjarosupply\\.com/[^\"]+\\.(?:jpeg|jpg|png))\"");
                Matcher imgMatcher = imgPattern.matcher(html);
                while (imgMatcher.find()) {
                    String imgUrl = imgMatcher.group(1).split("\\?")[0].split("@")[0];
                    if (!images.contains(imgUrl)) {
                        images.add(imgUrl);
                    }
                }
            }
            product.setImages(String.join(",", images));

            // 尺寸
            Pattern dimPattern = Pattern.compile("Package Dimensions[：:]\\s*([^<\\n]+)", Pattern.CASE_INSENSITIVE);
            Matcher dimMatcher = dimPattern.matcher(html);
            if (dimMatcher.find()) {
                product.setDimensions(dimMatcher.group(1).trim());
            }

            // 重量
            Pattern weightPattern = Pattern.compile("Item Weight[：:]\\s*([^<\\n]+)", Pattern.CASE_INSENSITIVE);
            Matcher weightMatcher = weightPattern.matcher(html);
            if (weightMatcher.find()) {
                product.setWeight(weightMatcher.group(1).trim());
            }

            // 包装清单
            Pattern packingPattern = Pattern.compile("Packing Includes[：:]\\s*([^<\\n]+)", Pattern.CASE_INSENSITIVE);
            Matcher packingMatcher = packingPattern.matcher(html);
            if (packingMatcher.find()) {
                product.setPackingList(packingMatcher.group(1).trim());
            }

            // 描述 - 提取结构化属性（按Python版本完整提取）
            StringBuilder desc = new StringBuilder();
            String[][] attrPatterns = {
                {"Brand", "Brand[：:]\\s*([^<\\n]+)"},
                {"Material", "Material[：:]\\s*([^<\\n]+)"},
                {"Use of Commodity", "Use of Commodity[：:]\\s*([^<\\n]+)"},
                {"Package Dimensions", "Package Dimensions[：:]\\s*([^<\\n]+)"},
                {"Item Weight", "Item Weight[：:]\\s*([^<\\n]+)"},
                {"Packing Includes", "Packing Includes[：:]\\s*([^<\\n]+)"},
                {"International Logistics Product Type", "International Logistics Product Type[：:]\\s*([^<\\n]+)"}
            };
            for (String[] attr : attrPatterns) {
                Pattern p = Pattern.compile(attr[1], Pattern.CASE_INSENSITIVE);
                Matcher m = p.matcher(html);
                if (m.find()) {
                    if (desc.length() > 0) desc.append(", ");
                    desc.append(attr[0]).append(": ").append(m.group(1).trim());
                }
            }
            product.setDescription(desc.toString());
            log.info("提取到描述: {}", desc.toString());

            // 规格 - 从dl[nctype=nc-spec]提取
            Map<String, String> specifications = extractSpecifications(doc);
            if (!specifications.isEmpty()) {
                try {
                    ObjectMapper mapper = new ObjectMapper();
                    product.setSpecifications(mapper.writeValueAsString(specifications));
                    log.info("提取到规格: {}", specifications);
                } catch (Exception e) {
                    log.warn("规格序列化失败: {}", e.getMessage());
                }
            }

            if (product.getTitle() == null || product.getTitle().isEmpty()) {
                log.warn("商品标题为空，跳过: {}", url);
                return null;
            }

            log.info("搜索商品解析成功: {}", product.getTitle().substring(0, Math.min(50, product.getTitle().length())));
            return product;

        } catch (Exception e) {
            log.error("解析商品详情失败: {}", url, e);
            return null;
        }
    }

    /**
     * 从页面提取商品规格 - 参考Python的_extract_specifications方法
     * 从dl[nctype=nc-spec]元素中提取规格名称和值
     */
    private Map<String, String> extractSpecifications(Document doc) {
        Map<String, String> specs = new LinkedHashMap<>();
        
        try {
            // 查找所有规格dl元素
            Elements specDls = doc.select("dl[nctype=nc-spec]");
            log.info("找到 {} 个规格元素", specDls.size());
            
            for (Element dl : specDls) {
                // 获取规格名称
                Element dt = dl.selectFirst("dt");
                if (dt == null) continue;
                
                String specName = dt.text().trim().replaceAll("[：:]$", "");
                if (specName.isEmpty()) continue;
                
                // 过滤掉发货仓库相关的规格
                String specNameLower = specName.toLowerCase();
                if (specNameLower.contains("发货仓库") || specNameLower.contains("warehouse") || 
                    specNameLower.contains("仓库") || specNameLower.contains("发货")) {
                    log.debug("跳过仓库规格: {}", specName);
                    continue;
                }
                
                // 获取规格选项
                Element dd = dl.selectFirst("dd");
                if (dd == null) continue;
                
                List<String> options = new ArrayList<>();
                
                // 处理图片类型规格 (sp-img)
                Elements imgOptions = dd.select("li.sp-img a[title]");
                for (Element a : imgOptions) {
                    String title = a.attr("title").trim();
                    if (!title.isEmpty() && !options.contains(title)) {
                        options.add(title);
                    }
                }
                
                // 处理文字类型规格 (sp-txt)
                Elements txtOptions = dd.select("li.sp-txt a");
                for (Element a : txtOptions) {
                    String text = a.text().trim();
                    // 过滤掉空的或只有i标签的
                    if (!text.isEmpty() && !text.equals("i") && !options.contains(text)) {
                        options.add(text);
                    }
                }
                
                // 保存规格信息
                if (!options.isEmpty()) {
                    String optionsStr = String.join(",", options);
                    specs.put(specName, optionsStr);
                    log.info("规格 '{}' 提取到 {} 个值: {}", specName, options.size(), optionsStr);
                }
            }
            
        } catch (Exception e) {
            log.error("提取规格失败: {}", e.getMessage());
        }
        
        return specs;
    }

    /**
     * 爬取分类下的商品
     */
    public int crawlCategoryProducts(Category category) {
        log.info("开始爬取分类商品: {}", category.getName());

        int totalProducts = 0;
        int page = 1;

        try {
            // 更新分类状态为处理中
            category.setStatus(1);
            categoryRepository.save(category);

            String baseUrl = category.getUrl();
            if (!baseUrl.contains("?")) {
                baseUrl += "?";
            }
            baseUrl += "&key=1&order=2";

            while (true) {
                String pageUrl = baseUrl + "&curpage=" + page;
                log.info("爬取第 {} 页: {}", page, pageUrl);

                Document doc = fetchDocument(pageUrl);
                if (doc == null) {
                    log.warn("获取第 {} 页失败", page);
                    break;
                }

                // 提取商品URL
                List<String> productUrls = extractProductUrls(doc);
                if (productUrls.isEmpty()) {
                    log.info("第 {} 页没有商品，结束", page);
                    break;
                }

                log.info("第 {} 页找到 {} 个商品", page, productUrls.size());

                // 逐个爬取商品详情
                for (String productUrl : productUrls) {
                    try {
                        Product product = crawlProductDetail(productUrl, category);
                        if (product != null) {
                            // 检查是否重复（根据标题去重）
                            if (!productRepository.existsByTitle(product.getTitle())) {
                                productRepository.save(product);
                                totalProducts++;
                                log.info("保存商品成功: {}", product.getTitle().substring(0, Math.min(30, product.getTitle().length())));
                            } else {
                                log.debug("商品已存在，跳过: {}", product.getTitle().substring(0, Math.min(30, product.getTitle().length())));
                            }
                        }
                        // 延时避免请求过快
                        Thread.sleep(500);
                    } catch (Exception e) {
                        log.warn("爬取商品失败: {}", productUrl, e);
                    }
                }

                // 检查是否有下一页
                if (!hasNextPage(doc)) {
                    log.info("没有更多页面");
                    break;
                }

                page++;
                Thread.sleep(1000);
            }

            // 更新分类状态为完成
            category.setStatus(2);
            categoryRepository.save(category);

            log.info("分类 {} 爬取完成，共 {} 个商品", category.getName(), totalProducts);

        } catch (Exception e) {
            log.error("爬取分类商品失败: {}", category.getName(), e);
            category.setStatus(-1);
            categoryRepository.save(category);
        }

        return totalProducts;
    }

    /**
     * 从页面提取商品URL
     */
    private List<String> extractProductUrls(Document doc) {
        List<String> urls = new ArrayList<>();
        Map<String, String> productMap = new HashMap<>();

        Pattern goodsIdPattern = Pattern.compile("goods_id=(\\d+)");

        Elements links = doc.select("a[href*=goods_id]");
        for (Element link : links) {
            String href = link.attr("href");
            Matcher matcher = goodsIdPattern.matcher(href);
            if (matcher.find()) {
                String goodsId = matcher.group(1);

                // 优先选择有图片的链接（商品卡片）
                boolean hasImage = link.selectFirst("img") != null;
                if (!productMap.containsKey(goodsId) || hasImage) {
                    String fullUrl = href.startsWith("http") ? href : BASE_URL + href;
                    productMap.put(goodsId, fullUrl);
                }
            }
        }

        urls.addAll(productMap.values());
        return urls;
    }

    /**
     * 爬取商品详情 - 针对 Manjaro 网站优化
     */
    private Product crawlProductDetail(String url, Category category) {
        try {
            Document doc = fetchDocument(url);
            if (doc == null) return null;

            String html = doc.html();
            Product product = new Product();
            product.setUrl(url);
            product.setCategoryId(String.valueOf(category.getId()));
            product.setCategoryName(category.getName());
            product.setStatus(0);

            // 标题 - 从 ncs-goods-summary 区域的 h1 提取
            Element summaryDiv = doc.selectFirst("div.ncs-goods-summary");
            if (summaryDiv != null) {
                Element h1 = summaryDiv.selectFirst("h1");
                if (h1 != null) {
                    product.setTitle(h1.text().trim());
                }
            }
            // 备用：从 title 标签提取
            if (product.getTitle() == null || product.getTitle().isEmpty()) {
                Element titleTag = doc.selectFirst("title");
                if (titleTag != null) {
                    String title = titleTag.text();
                    // 移除网站后缀
                    title = title.replaceAll("\\s*-\\s*Manjaro.*$", "").trim();
                    product.setTitle(title);
                }
            }

            // 价格 - 从 input#price 或 input[name=price] 提取
            Element priceInput = doc.selectFirst("input#price, input[name=price]");
            if (priceInput != null) {
                product.setPrice(priceInput.attr("value"));
            } else {
                // 备用：正则匹配
                Pattern pricePattern = Pattern.compile("&yen;([\\d.]+)");
                Matcher priceMatcher = pricePattern.matcher(html);
                if (priceMatcher.find()) {
                    product.setPrice(priceMatcher.group(1));
                }
            }

            // 图片 - 从 JavaScript imageList 对象提取
            List<String> images = new ArrayList<>();
            Pattern imageListPattern = Pattern.compile("const imageList = \\{([^}]+)\\}", Pattern.DOTALL);
            Matcher imageListMatcher = imageListPattern.matcher(html);
            if (imageListMatcher.find()) {
                String imageListContent = imageListMatcher.group(1);
                // 提取所有图片URL
                Pattern urlPattern = Pattern.compile("\"[^\"]+\":\"(https?://[^\"]+\\.(?:jpeg|jpg|png))");
                Matcher urlMatcher = urlPattern.matcher(imageListContent);
                while (urlMatcher.find()) {
                    String imgUrl = urlMatcher.group(1);
                    // 清理URL，移除参数
                    imgUrl = imgUrl.split("\\?")[0].split("@")[0];
                    if (!images.contains(imgUrl)) {
                        images.add(imgUrl);
                    }
                }
            }
            // 备用：从 img 标签提取
            if (images.isEmpty()) {
                Pattern imgPattern = Pattern.compile("src=\"(https://image\\.manjarosupply\\.com/[^\"]+\\.(?:jpeg|jpg|png))\"");
                Matcher imgMatcher = imgPattern.matcher(html);
                while (imgMatcher.find()) {
                    String imgUrl = imgMatcher.group(1).split("\\?")[0].split("@")[0];
                    if (!images.contains(imgUrl)) {
                        images.add(imgUrl);
                    }
                }
            }
            product.setImages(String.join(",", images));

            // 尺寸 - Package Dimensions
            Pattern dimPattern = Pattern.compile("Package Dimensions[：:]\\s*([^<\\n]+)", Pattern.CASE_INSENSITIVE);
            Matcher dimMatcher = dimPattern.matcher(html);
            if (dimMatcher.find()) {
                product.setDimensions(dimMatcher.group(1).trim());
            }

            // 重量 - Item Weight
            Pattern weightPattern = Pattern.compile("Item Weight[：:]\\s*([^<\\n]+)", Pattern.CASE_INSENSITIVE);
            Matcher weightMatcher = weightPattern.matcher(html);
            if (weightMatcher.find()) {
                product.setWeight(weightMatcher.group(1).trim());
            }

            // 包装清单 - Packing Includes
            Pattern packingPattern = Pattern.compile("Packing Includes[：:]\\s*([^<\\n]+)", Pattern.CASE_INSENSITIVE);
            Matcher packingMatcher = packingPattern.matcher(html);
            if (packingMatcher.find()) {
                product.setPackingList(packingMatcher.group(1).trim());
            }

            // 描述 - 提取结构化属性
            StringBuilder desc = new StringBuilder();
            String[][] attrPatterns = {
                {"Brand", "Brand[：:]\\s*([^<\\n]+)"},
                {"Material", "Material[：:]\\s*([^<\\n]+)"},
                {"Use of Commodity", "Use of Commodity[：:]\\s*([^<\\n]+)"}
            };
            for (String[] attr : attrPatterns) {
                Pattern p = Pattern.compile(attr[1], Pattern.CASE_INSENSITIVE);
                Matcher m = p.matcher(html);
                if (m.find()) {
                    if (desc.length() > 0) desc.append(", ");
                    desc.append(attr[0]).append(": ").append(m.group(1).trim());
                }
            }
            product.setDescription(desc.toString());

            // 验证必要字段
            if (product.getTitle() == null || product.getTitle().isEmpty()) {
                log.warn("商品标题为空，跳过: {}", url);
                return null;
            }

            // 验证重量、尺寸、清单 - Python版本要求这三个字段都有
            List<String> missingFields = new ArrayList<>();
            if (product.getWeight() == null || product.getWeight().isEmpty()) {
                missingFields.add("重量");
            }
            if (product.getDimensions() == null || product.getDimensions().isEmpty()) {
                missingFields.add("尺寸");
            }
            if (product.getPackingList() == null || product.getPackingList().isEmpty()) {
                missingFields.add("清单");
            }
            if (!missingFields.isEmpty()) {
                log.warn("商品 '{}' 缺失必要字段: {}，跳过", 
                    product.getTitle().substring(0, Math.min(30, product.getTitle().length())),
                    String.join(", ", missingFields));
                return null;
            }

            log.info("商品解析成功: {} | 重量:{} | 尺寸:{}", 
                product.getTitle().substring(0, Math.min(30, product.getTitle().length())),
                product.getWeight(), product.getDimensions());

            return product;

        } catch (Exception e) {
            log.error("解析商品详情失败: {}", url, e);
            return null;
        }
    }

    /**
     * 检查是否有下一页
     */
    private boolean hasNextPage(Document doc) {
        Elements nextLinks = doc.select("a:contains(下一页), a:contains(Next), a:contains(»)");
        return !nextLinks.isEmpty();
    }

    /**
     * 获取网页文档
     */
    private Document fetchDocument(String url) {
        try {
            Request request = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (response.isSuccessful() && response.body() != null) {
                    return Jsoup.parse(response.body().string(), url);
                }
            }
        } catch (IOException e) {
            log.error("请求失败: {}", url, e);
        }
        return null;
    }

    /**
     * 获取待处理的分类
     */
    public List<Category> getPendingCategories() {
        return categoryRepository.findByStatus(0);
    }

    /**
     * 按名称搜索分类
     */
    public List<Category> searchCategories(String keyword) {
        return categoryRepository.findByNameContainingIgnoreCase(keyword);
    }
}
