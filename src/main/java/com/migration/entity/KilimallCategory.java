package com.migration.entity;

import jakarta.persistence.*;
import lombok.Data;

/**
 * Kilimall分类实体
 */
@Data
@Entity
@Table(name = "kilimall_categories")
public class KilimallCategory {

    @Id
    @Column(name = "category_id", length = 100)
    private String categoryId;

    @Column(length = 200, nullable = false)
    private String name;

    @Column(name = "full_path", length = 500)
    private String fullPath;

    @Column(nullable = false)
    private Integer level = 1;

    @Column(name = "parent_id", length = 100)
    private String parentId;

    /**
     * 预计算的语义向量 (JSON格式存储)
     */
    @Column(columnDefinition = "TEXT")
    private String embedding;
}
