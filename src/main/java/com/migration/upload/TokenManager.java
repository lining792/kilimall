package com.migration.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Token管理器 - 处理Kilimall登录和Token刷新
 */
@Slf4j
@Component
public class TokenManager {

    private String token;
    private String storeToken;
    private String refreshToken;
    private LocalDateTime tokenExpireTime;
    private String currentStoreId;
    private UserInfo userInfo;
    private List<StoreInfo> storeList = new ArrayList<>();
    
    // 验证码信息
    private String captchaSn;
    private String captchaBase64;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();

    private static final String BASE_URL = "https://seller-api.kilimall.ke";
    private static final MediaType JSON_TYPE = MediaType.parse("application/json");

    /**
     * 构建请求头
     */
    private Headers.Builder buildHeaders() {
        return new Headers.Builder()
                .add("Accept", "application/json, text/plain, */*")
                .add("Accept-Language", "zh-CN,zh;q=0.9")
                .add("Connection", "keep-alive")
                .add("Content-Type", "application/json")
                .add("Host", "seller-api.kilimall.ke")
                .add("Origin", "https://seller.kilimall.ke")
                .add("Referer", "https://seller.kilimall.ke/")
                .add("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36")
                .add("kili-language", "zh")
                .add("Request-Nonce", String.valueOf(System.currentTimeMillis()));
    }

    /**
     * 获取验证码
     */
    public CaptchaResult getCaptcha() {
        try {
            Request request = new Request.Builder()
                    .url(BASE_URL + "/captcha")
                    .headers(buildHeaders().build())
                    .post(RequestBody.create("", JSON_TYPE))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (response.isSuccessful() && response.body() != null) {
                    JsonNode json = objectMapper.readTree(response.body().string());
                    if (json.has("code") && json.get("code").asInt() == 0 && json.has("data")) {
                        JsonNode data = json.get("data");
                        this.captchaSn = data.get("sn").asText();
                        this.captchaBase64 = data.get("captchaBase64").asText();
                        
                        log.info("验证码获取成功, SN: {}", captchaSn);
                        return new CaptchaResult(true, captchaSn, captchaBase64);
                    }
                }
            }
        } catch (IOException e) {
            log.error("获取验证码失败", e);
        }
        return new CaptchaResult(false, null, null);
    }

    /**
     * 账号登录
     */
    public LoginResult login(String username, String password, String captcha) {
        try {
            if (captchaSn == null) {
                return new LoginResult(false, "请先获取验证码", null);
            }

            ObjectNode loginData = objectMapper.createObjectNode();
            loginData.put("captchaSn", captchaSn);
            loginData.put("captcha", captcha);
            loginData.put("account", username);
            loginData.put("loginType", 1);
            loginData.put("password", password);

            RequestBody body = RequestBody.create(objectMapper.writeValueAsString(loginData), JSON_TYPE);

            Request request = new Request.Builder()
                    .url(BASE_URL + "/login")
                    .headers(buildHeaders().build())
                    .post(body)
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                String responseBody = response.body() != null ? response.body().string() : "";
                log.debug("登录响应: {}", responseBody);

                if (response.isSuccessful()) {
                    JsonNode json = objectMapper.readTree(responseBody);
                    
                    if (json.has("code") && json.get("code").asInt() == 0 && json.has("data")) {
                        JsonNode data = json.get("data");
                        
                        // 提取token
                        this.token = data.get("token").asText();
                        this.tokenExpireTime = LocalDateTime.now().plusHours(2);
                        
                        // 提取用户信息
                        this.userInfo = new UserInfo();
                        userInfo.setUserId(data.get("userId").asLong());
                        userInfo.setAccount(data.get("account").asText());
                        
                        if (data.has("seller")) {
                            JsonNode seller = data.get("seller");
                            userInfo.setSellerId(seller.get("sellerId").asLong());
                            userInfo.setSellerName(seller.has("sellerName") ? seller.get("sellerName").asText() : "");
                        }
                        
                        // 提取店铺列表
                        this.storeList.clear();
                        if (data.has("stores") && data.get("stores").isArray()) {
                            for (JsonNode store : data.get("stores")) {
                                StoreInfo storeInfo = new StoreInfo();
                                storeInfo.setStoreId(store.get("storeId").asText());
                                storeInfo.setStoreName(store.has("storeName") ? store.get("storeName").asText() : "");
                                storeInfo.setStatus(store.has("status") ? store.get("status").asInt() : 0);
                                storeList.add(storeInfo);
                            }
                        }
                        
                        log.info("登录成功! 用户: {}, 店铺数量: {}", userInfo.getAccount(), storeList.size());
                        return new LoginResult(true, "登录成功", storeList);
                    } else {
                        String msg = json.has("msg") ? json.get("msg").asText() : "登录失败";
                        log.error("登录失败: {}", msg);
                        return new LoginResult(false, msg, null);
                    }
                }
            }
        } catch (IOException e) {
            log.error("登录异常", e);
            return new LoginResult(false, "登录异常: " + e.getMessage(), null);
        }
        return new LoginResult(false, "登录失败", null);
    }

    /**
     * 店铺登录
     */
    public boolean loginStore(String storeId) {
        if (token == null) {
            log.error("请先登录账号");
            return false;
        }

        try {
            Headers headers = buildHeaders()
                    .add("AccessToken", token)
                    .build();

            Request request = new Request.Builder()
                    .url(BASE_URL + "/store/" + storeId + "/login")
                    .headers(headers)
                    .get()
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                String responseBody = response.body() != null ? response.body().string() : "";
                log.debug("店铺登录响应: {}", responseBody);

                if (response.isSuccessful()) {
                    JsonNode json = objectMapper.readTree(responseBody);
                    
                    if (json.has("code") && json.get("code").asInt() == 0 && json.has("data")) {
                        JsonNode data = json.get("data");
                        
                        this.storeToken = data.has("token") ? data.get("token").asText() : null;
                        this.refreshToken = data.has("refreshToken") ? data.get("refreshToken").asText() : null;
                        this.currentStoreId = storeId;
                        
                        // 更新主token为店铺token
                        if (storeToken != null) {
                            this.token = storeToken;
                        }
                        
                        log.info("店铺登录成功: {}", storeId);
                        return true;
                    } else {
                        String msg = json.has("msg") ? json.get("msg").asText() : "店铺登录失败";
                        log.error("店铺登录失败: {}", msg);
                    }
                }
            }
        } catch (IOException e) {
            log.error("店铺登录异常", e);
        }
        return false;
    }

    /**
     * 获取有效Token
     */
    public String getToken() {
        if (token == null) {
            return null;
        }

        // 检查是否需要刷新
        if (tokenExpireTime != null && LocalDateTime.now().isAfter(tokenExpireTime.minusMinutes(10))) {
            refreshAccessToken();
        }

        return storeToken != null ? storeToken : token;
    }

    /**
     * 刷新Token
     */
    private void refreshAccessToken() {
        if (refreshToken == null) {
            return;
        }

        try {
            ObjectNode refreshData = objectMapper.createObjectNode();
            refreshData.put("refreshToken", refreshToken);

            RequestBody body = RequestBody.create(objectMapper.writeValueAsString(refreshData), JSON_TYPE);

            Request request = new Request.Builder()
                    .url(BASE_URL + "/refresh")
                    .headers(buildHeaders().build())
                    .post(body)
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (response.isSuccessful() && response.body() != null) {
                    JsonNode json = objectMapper.readTree(response.body().string());
                    if (json.has("data")) {
                        JsonNode data = json.get("data");
                        if (data.has("token")) {
                            this.token = data.get("token").asText();
                            this.storeToken = this.token;
                            this.tokenExpireTime = LocalDateTime.now().plusHours(2);
                            log.debug("Token刷新成功");
                        }
                    }
                }
            }
        } catch (IOException e) {
            log.error("Token刷新失败", e);
        }
    }

    /**
     * 登出
     */
    public void logout() {
        this.token = null;
        this.storeToken = null;
        this.refreshToken = null;
        this.tokenExpireTime = null;
        this.currentStoreId = null;
        this.userInfo = null;
        this.storeList.clear();
        this.captchaSn = null;
        this.captchaBase64 = null;
        log.info("已登出");
    }

    public boolean isLoggedIn() {
        return token != null;
    }

    public String getCurrentStoreId() {
        return currentStoreId;
    }

    public List<StoreInfo> getStoreList() {
        return storeList;
    }

    public UserInfo getUserInfo() {
        return userInfo;
    }

    public String getCaptchaBase64() {
        return captchaBase64;
    }

    // ==================== 内部类 ====================

    @Data
    public static class CaptchaResult {
        private final boolean success;
        private final String sn;
        private final String base64Image;
    }

    @Data
    public static class LoginResult {
        private final boolean success;
        private final String message;
        private final List<StoreInfo> stores;
    }

    @Data
    public static class UserInfo {
        private Long userId;
        private String account;
        private Long sellerId;
        private String sellerName;
    }

    @Data
    public static class StoreInfo {
        private String storeId;
        private String storeName;
        private Integer status;
    }
}
