package com.migration.processor;

import com.migration.crawler.CrawlerService;
import com.migration.entity.Category;
import com.migration.entity.Product;
import com.migration.repository.ProductRepository;
import com.migration.upload.UploadService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 并发处理器 - 生产者消费者模式
 * 
 * 生产者：爬虫线程，爬取商品保存到数据库（status=0）
 * 消费者：上传线程池，从数据库取商品处理上传（status=0→1→2）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConcurrentProcessor {

    private final CrawlerService crawlerService;
    private final UploadService uploadService;
    private final ProductRepository productRepository;

    @PersistenceContext
    private EntityManager entityManager;

    @Value("${migration.uploader.thread-pool-size:3}")
    private int consumerThreads;

    @Value("${migration.consumer.poll-interval:2000}")
    private long pollInterval;

    private ExecutorService producerExecutor;
    private ExecutorService consumerExecutor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean producerDone = new AtomicBoolean(false);
    private final AtomicInteger crawledCount = new AtomicInteger(0);
    private final AtomicInteger uploadedCount = new AtomicInteger(0);
    private final AtomicInteger failedCount = new AtomicInteger(0);
    private final AtomicInteger inProgressCount = new AtomicInteger(0);

    /**
     * 启动并发处理
     */
    public void start(Category category) {
        if (running.get()) {
            log.warn("处理器已在运行中");
            return;
        }

        running.set(true);
        producerDone.set(false);
        crawledCount.set(0);
        uploadedCount.set(0);
        failedCount.set(0);
        inProgressCount.set(0);

        producerExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Producer-Thread");
            t.setDaemon(true);
            return t;
        });
        
        consumerExecutor = Executors.newFixedThreadPool(consumerThreads, r -> {
            Thread t = new Thread(r, "Consumer-Thread");
            t.setDaemon(true);
            return t;
        });

        log.info("启动并发处理: 1个爬虫线程 + {}个上传线程", consumerThreads);

        // 启动生产者（爬虫）
        producerExecutor.submit(() -> runProducer(category));

        // 等待3秒让生产者先爬取一些商品
        try {
            Thread.sleep(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // 启动消费者（上传）
        for (int i = 0; i < consumerThreads; i++) {
            final int workerId = i + 1;
            consumerExecutor.submit(() -> runConsumer(workerId));
        }

        // 启动监控线程
        Thread monitorThread = new Thread(this::runMonitor, "Monitor-Thread");
        monitorThread.setDaemon(true);
        monitorThread.start();
    }

    /**
     * 生产者：爬取商品
     */
    private void runProducer(Category category) {
        try {
            log.info("【生产者】开始爬取分类: {}", category.getName());
            int count = crawlerService.crawlCategoryProducts(category);
            crawledCount.set(count);
            log.info("【生产者】爬取完成，共 {} 个商品", count);
        } catch (Exception e) {
            log.error("【生产者】异常", e);
        } finally {
            producerDone.set(true);
        }
    }

    /**
     * 消费者：处理上传
     */
    private void runConsumer(int workerId) {
        log.info("【消费者{}】开始工作", workerId);
        int consecutiveFailures = 0;
        final int MAX_CONSECUTIVE_FAILURES = 8;

        while (running.get()) {
            try {
                // 获取待处理商品
                Product product = fetchAndLockProduct();

                if (product == null) {
                    // 没有待处理商品
                    if (producerDone.get()) {
                        // 生产者已完成，检查是否还有待处理
                        long pending = productRepository.countByStatus(0);
                        if (pending == 0 && inProgressCount.get() == 0) {
                            log.info("【消费者{}】无更多商品，退出", workerId);
                            break;
                        }
                    }
                    // 等待新商品
                    Thread.sleep(pollInterval);
                    consecutiveFailures = 0;
                    continue;
                }

                log.info("【消费者{}】处理商品 {}: {}", workerId, product.getId(), 
                        product.getTitle() != null ? product.getTitle().substring(0, Math.min(30, product.getTitle().length())) : "N/A");
                
                inProgressCount.incrementAndGet();

                // 处理上传
                boolean success = false;
                try {
                    success = uploadService.processProduct(product);
                } catch (Exception e) {
                    log.error("【消费者{}】上传异常: {}", workerId, e.getMessage());
                }

                inProgressCount.decrementAndGet();

                if (success) {
                    uploadedCount.incrementAndGet();
                    consecutiveFailures = 0;
                    log.info("【消费者{}】商品 {} 上传成功", workerId, product.getId());
                } else {
                    failedCount.incrementAndGet();
                    consecutiveFailures++;
                    markProductFailed(product.getId());
                    log.error("【消费者{}】商品 {} 上传失败", workerId, product.getId());
                }

                // 熔断：连续失败过多，暂停该消费者
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    log.error("【消费者{}】连续失败{}次，暂停工作", workerId, consecutiveFailures);
                    break;
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("【消费者{}】异常: {}", workerId, e.getMessage());
                inProgressCount.decrementAndGet();
                consecutiveFailures++;
                try {
                    Thread.sleep(pollInterval * 2);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        log.info("【消费者{}】停止工作", workerId);
    }

    /**
     * 监控线程
     */
    private void runMonitor() {
        while (running.get()) {
            try {
                Thread.sleep(10000); // 每10秒打印一次
                long pending = productRepository.countByStatus(0);
                log.info("📊 统计：已爬取={}, 已上传={}, 处理中={}, 待处理={}, 失败={}",
                        crawledCount.get(), uploadedCount.get(), inProgressCount.get(), pending, failedCount.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                // 忽略监控异常
            }
        }
    }

    /**
     * 获取并锁定一个待处理商品
     */
    @Transactional
    public Product fetchAndLockProduct() {
        try {
            // 使用原生SQL查询并锁定
            List<Product> products = productRepository.findPendingWithLimit(1);
            if (products.isEmpty()) {
                return null;
            }
            
            Product product = products.get(0);
            product.setStatus(1); // 标记为处理中
            return productRepository.save(product);
        } catch (Exception e) {
            log.debug("获取待处理商品失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 标记商品失败
     */
    @Transactional
    public void markProductFailed(Long productId) {
        try {
            productRepository.findById(productId).ifPresent(product -> {
                product.setStatus(-1);
                productRepository.save(product);
            });
        } catch (Exception e) {
            log.error("标记商品失败状态异常: {}", e.getMessage());
        }
    }

    /**
     * 停止处理
     */
    public void stop() {
        log.info("停止并发处理...");
        running.set(false);

        if (producerExecutor != null) {
            producerExecutor.shutdownNow();
        }
        if (consumerExecutor != null) {
            consumerExecutor.shutdownNow();
        }

        printFinalStats();
    }

    /**
     * 打印最终统计
     */
    private void printFinalStats() {
        log.info("========================================");
        log.info("📊 并发处理完成 - 最终统计");
        log.info("========================================");
        log.info("✅ 已爬取商品: {}", crawledCount.get());
        log.info("✅ 成功上传: {}", uploadedCount.get());
        log.info("❌ 失败: {}", failedCount.get());
        if (crawledCount.get() > 0) {
            log.info("📈 成功率: {:.1f}%", (uploadedCount.get() * 100.0 / crawledCount.get()));
        }
        log.info("========================================");
    }

    /**
     * 获取统计信息
     */
    public ProcessStats getStats() {
        return new ProcessStats(
                crawledCount.get(),
                uploadedCount.get(),
                failedCount.get(),
                productRepository.countByStatus(0),
                inProgressCount.get()
        );
    }

    public boolean isRunning() {
        return running.get();
    }

    public record ProcessStats(int crawled, int uploaded, int failed, long pending, int processing) {}
}
