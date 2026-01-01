package com.migration.service;

import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Kilimall商品信息爬取服务
 */
@Slf4j
@Service
public class KilimallCrawlerService {

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();

    /**
     * 根据商品ID获取Kilimall商品信息
     */
    public KilimallProductInfo getProductInfo(String productId) {
        try {
            String searchUrl = "https://www.kilimall.co.ke/search?q=" + productId + "&page=1";
            
            Request request = new Request.Builder()
                    .url(searchUrl)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .header("Accept", "text/html,application/xhtml+xml")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .get()
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) {
                    log.warn("Kilimall搜索失败: {}", productId);
                    return null;
                }

                String html = response.body().string();
                return parseSearchResult(html, productId);
            }
        } catch (Exception e) {
            log.error("获取Kilimall商品信息失败: {} - {}", productId, e.getMessage());
            return null;
        }
    }

    /**
     * 解析搜索结果HTML
     */
    private KilimallProductInfo parseSearchResult(String html, String productId) {
        KilimallProductInfo info = new KilimallProductInfo();
        info.setProductId(productId);

        // 提取商品标题 - 从product-title class
        // <p class="product-title" ...>标题内容</p>
        Pattern titlePattern = Pattern.compile("<p class=\"product-title\"[^>]*>([^<]+)</p>");
        Matcher titleMatcher = titlePattern.matcher(html);
        if (titleMatcher.find()) {
            String title = titleMatcher.group(1).trim();
            // HTML实体解码
            title = title.replace("&#39;", "'")
                        .replace("&amp;", "&")
                        .replace("&quot;", "\"")
                        .replace("&lt;", "<")
                        .replace("&gt;", ">");
            info.setTitle(title);
        }

        // 提取价格 - KSh 2,326 格式
        // <div class="product-price"...>KSh 2,326</div>
        Pattern pricePattern = Pattern.compile("KSh\\s*([\\d,]+)");
        Matcher priceMatcher = pricePattern.matcher(html);
        if (priceMatcher.find()) {
            String priceStr = priceMatcher.group(1).replace(",", "");
            try {
                info.setPrice(Double.parseDouble(priceStr));
            } catch (NumberFormatException e) {
                log.warn("价格解析失败: {}", priceMatcher.group(1));
            }
        }

        // 提取商品链接
        // href="/listing/1001542570-Generic-Womens-..."
        Pattern linkPattern = Pattern.compile("href=\"(/listing/" + productId + "[^\"]+)\"");
        Matcher linkMatcher = linkPattern.matcher(html);
        if (linkMatcher.find()) {
            info.setDetailUrl("https://www.kilimall.co.ke" + linkMatcher.group(1));
        }

        if (info.getTitle() != null && !info.getTitle().isEmpty()) {
            log.info("Kilimall商品: {} - {} - KSh {}", productId, 
                    info.getTitle().substring(0, Math.min(50, info.getTitle().length())), 
                    info.getPrice());
            return info;
        }

        log.warn("未找到Kilimall商品: {}", productId);
        return null;
    }

    /**
     * Kilimall商品信息
     */
    public static class KilimallProductInfo {
        private String productId;
        private String title;
        private double price;
        private String detailUrl;

        public String getProductId() { return productId; }
        public void setProductId(String productId) { this.productId = productId; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public double getPrice() { return price; }
        public void setPrice(double price) { this.price = price; }
        public String getDetailUrl() { return detailUrl; }
        public void setDetailUrl(String detailUrl) { this.detailUrl = detailUrl; }
    }
}
