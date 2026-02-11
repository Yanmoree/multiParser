package com.parser.test;

import com.parser.model.Product;
import com.parser.parser.MercariCdpParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * Тестер для Mercari парсера с CDP
 */
public class MercariTester {
    private static final Logger logger = LoggerFactory.getLogger(MercariTester.class);

    public static void main(String[] args) {
        System.out.println("🧪 Тестирование Mercari парсера с Performance Logs...");
        System.out.println("=".repeat(60));
        
        try {
            MercariCdpParser parser = new MercariCdpParser();
            
            // Тестовый поиск
            String query = "stone island";
            System.out.println("🔍 Поиск: '" + query + "'");
            System.out.println();
            
            List<Product> products = parser.search(query, 1, 30, 0);
            
            System.out.println();
            System.out.println("=".repeat(60));
            System.out.println("📦 Результаты:");
            System.out.println("   Найдено товаров: " + products.size());
            
            if (!products.isEmpty()) {
                System.out.println();
                System.out.println("📝 Первые 5 товаров:");
                for (int i = 0; i < Math.min(5, products.size()); i++) {
                    Product p = products.get(i);
                    System.out.println("   " + (i + 1) + ". " + p.getShortTitle());
                    System.out.println("      Цена: ¥" + (int) p.getPrice());
                    System.out.println("      URL: " + p.getUrl());
                    System.out.println();
                }
            }
            
            // Показываем кэшированные заголовки
            Map<String, String> headers = MercariCdpParser.getCachedHeaders();
            if (headers != null && !headers.isEmpty()) {
                System.out.println("📋 Кэшированные заголовки (" + headers.size() + "):");
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    String value = entry.getValue();
                    if (value.length() > 50) {
                        value = value.substring(0, 47) + "...";
                    }
                    System.out.println("   " + entry.getKey() + ": " + value);
                }
            }
            
            System.out.println();
            System.out.println("✅ Тест завершён!");
            
        } catch (Exception e) {
            System.err.println("❌ Ошибка: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
