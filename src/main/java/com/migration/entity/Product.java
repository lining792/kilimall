package com.migration.entity;

import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * 商品实体
 */
@Data
@Entity
@Table(name = "products")
public class Product {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 500)
    private String title;

    @Column(length = 100)
    private String price;

    @Column(length = 200)
    private String dimensions;

    @Column(length = 100)
    private String weight;

    @Column(columnDefinition = "TEXT")
    private String images;

    @Column(name = "packing_list", columnDefinition = "TEXT")
    private String packingList;

    @Column(columnDefinition = "TEXT")
    private String description;

    /**
     * 商品规格 - JSON格式存储，如 {"颜色": "黑色,白色", "尺寸": "S,M,L"}
     */
    @Column(columnDefinition = "TEXT")
    private String specifications;

    @Column(length = 500)
    private String url;

    @Column(name = "category_id", length = 100)
    private String categoryId;

    @Column(name = "category_name", length = 200)
    private String categoryName;

    /**
     * 状态: 0=已爬取, 1=处理中, 2=已完成, -1=失败
     */
    @Column(nullable = false)
    private Integer status = 0;

    @Column(name = "kilimall_category_id", length = 100)
    private String kilimallCategoryId;

    @Column(name = "uploaded_images", columnDefinition = "TEXT")
    private String uploadedImages;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    @Column(name = "kilimall_price")
    private Double kilimallPrice;

    @Column(name = "kilimall_product_id", length = 50)
    private String kilimallProductId;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
