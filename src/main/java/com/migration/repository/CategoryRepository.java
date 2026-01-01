package com.migration.repository;

import com.migration.entity.Category;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CategoryRepository extends JpaRepository<Category, Long> {

    List<Category> findByStatus(Integer status);

    List<Category> findByNameContainingIgnoreCase(String name);
}
