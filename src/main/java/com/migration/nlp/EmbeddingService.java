package com.migration.nlp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 文本向量化服务 - 阿里云DashScope API
 */
@Slf4j
@Service
public class EmbeddingService {

    @Value("${dashscope.api-key:}")
    private String apiKey;

    private static final String API_URL = "https://dashscope.aliyuncs.com/api/v1/services/embeddings/text-embedding/text-embedding";
    private static final String MODEL = "text-embedding-v3";
    private static final int VECTOR_DIM = 1024;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build();

    private boolean initialized = false;

    @PostConstruct
    public void init() {
        if (apiKey == null || apiKey.isEmpty()) {
            log.warn("DashScope API Key未配置，将使用简单向量化");
            initialized = false;
        } else {
            log.info("DashScope API已配置，使用阿里云文本向量服务");
            initialized = true;
        }
    }

    /**
     * 将文本编码为向量
     */
    public float[] encode(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        
        if (!initialized || apiKey == null || apiKey.isEmpty()) {
            return simpleEncode(text);
        }

        try {
            return callDashScopeApi(text);
        } catch (Exception e) {
            log.warn("DashScope API调用失败，使用简单向量化: {}", e.getMessage());
            return simpleEncode(text);
        }
    }

    /**
     * 批量编码文本
     */
    public List<float[]> encodeBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return new ArrayList<>();
        }

        if (!initialized || apiKey == null || apiKey.isEmpty()) {
            List<float[]> results = new ArrayList<>();
            for (String text : texts) {
                results.add(simpleEncode(text));
            }
            return results;
        }

        try {
            return callDashScopeApiBatch(texts);
        } catch (Exception e) {
            log.warn("DashScope批量API调用失败: {}", e.getMessage());
            List<float[]> results = new ArrayList<>();
            for (String text : texts) {
                results.add(simpleEncode(text));
            }
            return results;
        }
    }

    /**
     * 调用DashScope API获取单个文本向量
     */
    private float[] callDashScopeApi(String text) throws Exception {
        ObjectNode requestBody = objectMapper.createObjectNode();
        requestBody.put("model", MODEL);
        
        ObjectNode input = objectMapper.createObjectNode();
        ArrayNode texts = objectMapper.createArrayNode();
        texts.add(text);
        input.set("texts", texts);
        requestBody.set("input", input);
        
        ObjectNode parameters = objectMapper.createObjectNode();
        parameters.put("dimension", VECTOR_DIM);
        requestBody.set("parameters", parameters);

        Request request = new Request.Builder()
                .url(API_URL)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .post(RequestBody.create(objectMapper.writeValueAsString(requestBody), 
                        MediaType.parse("application/json")))
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            String respBody = response.body() != null ? response.body().string() : "";
            
            if (!response.isSuccessful()) {
                log.error("DashScope API错误: {} - {}", response.code(), respBody);
                return null;
            }

            JsonNode json = objectMapper.readTree(respBody);
            JsonNode output = json.get("output");
            if (output != null && output.has("embeddings")) {
                JsonNode embeddings = output.get("embeddings");
                if (embeddings.isArray() && embeddings.size() > 0) {
                    JsonNode embedding = embeddings.get(0).get("embedding");
                    return parseEmbedding(embedding);
                }
            }
            
            log.warn("DashScope API响应格式异常: {}", respBody);
            return null;
        }
    }

    /**
     * 批量调用DashScope API
     */
    private List<float[]> callDashScopeApiBatch(List<String> textList) throws Exception {
        List<float[]> results = new ArrayList<>();
        
        // DashScope批量限制为10个，分批处理
        int batchSize = 10;
        for (int i = 0; i < textList.size(); i += batchSize) {
            List<String> batch = textList.subList(i, Math.min(i + batchSize, textList.size()));
            
            ObjectNode requestBody = objectMapper.createObjectNode();
            requestBody.put("model", MODEL);
            
            ObjectNode input = objectMapper.createObjectNode();
            ArrayNode texts = objectMapper.createArrayNode();
            for (String text : batch) {
                texts.add(text);
            }
            input.set("texts", texts);
            requestBody.set("input", input);
            
            ObjectNode parameters = objectMapper.createObjectNode();
            parameters.put("dimension", VECTOR_DIM);
            requestBody.set("parameters", parameters);

            Request request = new Request.Builder()
                    .url(API_URL)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .post(RequestBody.create(objectMapper.writeValueAsString(requestBody), 
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                String respBody = response.body() != null ? response.body().string() : "";
                
                if (!response.isSuccessful()) {
                    log.error("DashScope批量API错误: {} - {}", response.code(), respBody);
                    // 失败时用简单编码填充
                    for (String text : batch) {
                        results.add(simpleEncode(text));
                    }
                    continue;
                }

                JsonNode json = objectMapper.readTree(respBody);
                JsonNode output = json.get("output");
                if (output != null && output.has("embeddings")) {
                    JsonNode embeddings = output.get("embeddings");
                    for (JsonNode emb : embeddings) {
                        JsonNode embedding = emb.get("embedding");
                        results.add(parseEmbedding(embedding));
                    }
                }
            }
            
            // 避免请求过快
            if (i + batchSize < textList.size()) {
                Thread.sleep(100);
            }
        }
        
        return results;
    }

    /**
     * 解析embedding数组
     */
    private float[] parseEmbedding(JsonNode embeddingNode) {
        if (embeddingNode == null || !embeddingNode.isArray()) {
            return null;
        }
        
        float[] vector = new float[embeddingNode.size()];
        for (int i = 0; i < embeddingNode.size(); i++) {
            vector[i] = (float) embeddingNode.get(i).asDouble();
        }
        return vector;
    }

    /**
     * 简单编码 - 备用方案
     */
    private float[] simpleEncode(String text) {
        int dim = VECTOR_DIM;
        float[] vector = new float[dim];

        String normalized = text.toLowerCase();
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            int idx = Math.abs(c * 31 + i) % dim;
            vector[idx] += 1.0f;
        }

        // 归一化
        float norm = 0;
        for (float v : vector) norm += v * v;
        norm = (float) Math.sqrt(norm);
        if (norm > 0) {
            for (int i = 0; i < vector.length; i++) {
                vector[i] /= norm;
            }
        }

        return vector;
    }

    public boolean isInitialized() {
        return initialized;
    }
    
    public int getVectorDimension() {
        return VECTOR_DIM;
    }
}
