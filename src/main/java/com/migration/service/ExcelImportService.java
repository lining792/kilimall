package com.migration.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Excel导入服务 - 解析Kilimall商品ID列表
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExcelImportService {

    /**
     * 从Excel文件解析商品ID列表
     * 支持.xlsx和.xls格式
     * 假设第一列是商品ID
     */
    public List<String> parseProductIds(MultipartFile file) {
        List<String> productIds = new ArrayList<>();
        
        try (InputStream is = file.getInputStream();
             Workbook workbook = new XSSFWorkbook(is)) {
            
            Sheet sheet = workbook.getSheetAt(0);
            
            for (Row row : sheet) {
                // 跳过标题行
                if (row.getRowNum() == 0) continue;
                
                Cell cell = row.getCell(0); // 第一列
                if (cell == null) continue;
                
                String productId = getCellValueAsString(cell);
                if (productId != null && !productId.isEmpty() && productId.matches("\\d+")) {
                    productIds.add(productId);
                }
            }
            
            log.info("从Excel解析到 {} 个商品ID", productIds.size());
            
        } catch (Exception e) {
            log.error("解析Excel失败: {}", e.getMessage());
        }
        
        return productIds;
    }

    private String getCellValueAsString(Cell cell) {
        if (cell == null) return null;
        
        switch (cell.getCellType()) {
            case STRING:
                return cell.getStringCellValue().trim();
            case NUMERIC:
                // 避免科学计数法
                double num = cell.getNumericCellValue();
                if (num == Math.floor(num)) {
                    return String.valueOf((long) num);
                }
                return String.valueOf(num);
            case BOOLEAN:
                return String.valueOf(cell.getBooleanCellValue());
            default:
                return null;
        }
    }
}
