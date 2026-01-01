package com.migration.repository;

import com.migration.entity.KilimallCategory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface KilimallCategoryRepository extends JpaRepository<KilimallCategory, String> {

    Optional<KilimallCategory> findByCategoryId(String categoryId);

    List<KilimallCategory> findByLevel(Integer level);

    List<KilimallCategory> findByParentId(String parentId);

    @Query("SELECT k FROM KilimallCategory k WHERE k.embedding IS NOT NULL")
    List<KilimallCategory> findAllWithEmbedding();

    List<KilimallCategory> findByNameContainingIgnoreCase(String name);

    List<KilimallCategory> findByFullPathContainingIgnoreCase(String keyword);
    
    // 查找level >= 3的分类（通常是叶子分类）
    List<KilimallCategory> findByLevelGreaterThanEqual(Integer level);
}
