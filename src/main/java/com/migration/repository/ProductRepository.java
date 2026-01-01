package com.migration.repository;

import com.migration.entity.Product;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProductRepository extends JpaRepository<Product, Long> {

    List<Product> findByStatus(Integer status);

    List<Product> findByStatusOrderByIdAsc(Integer status);

    /**
     * 获取并锁定一个待处理的商品 (用于并发消费)
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Product p WHERE p.status = 0 ORDER BY p.id ASC LIMIT 1")
    Optional<Product> findAndLockFirstPending();

    /**
     * 批量更新状态
     */
    @Modifying
    @Query("UPDATE Product p SET p.status = :status WHERE p.id IN :ids")
    int updateStatusByIds(@Param("ids") List<Long> ids, @Param("status") Integer status);

    /**
     * 统计各状态数量
     */
    @Query("SELECT p.status, COUNT(p) FROM Product p GROUP BY p.status")
    List<Object[]> countByStatus();

    long countByStatus(Integer status);

    /**
     * 查询待处理商品（带限制）
     */
    @Query(value = "SELECT * FROM products WHERE status = 0 ORDER BY id ASC LIMIT :limit FOR UPDATE", nativeQuery = true)
    List<Product> findPendingWithLimit(@Param("limit") int limit);

    /**
     * 检查标题是否已存在
     */
    boolean existsByTitle(String title);
}
