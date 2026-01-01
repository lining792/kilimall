package com.migration.entity;

import jakarta.persistence.*;
import lombok.Data;

/**
 * Manjaro分类实体
 */
@Data
@Entity
@Table(name = "categories")
public class Category {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 200, nullable = false)
    private String name;

    @Column(length = 500)
    private String url;

    /**
     * 状态: 0=未处理, 1=处理中, 2=已完成
     */
    @Column(nullable = false)
    private Integer status = 0;
}
