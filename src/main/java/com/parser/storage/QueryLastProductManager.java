package com.parser.storage;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Менеджер для хранения времени публикации последнего товара по каждому запросу пользователя.
 * Используется для фильтрации товаров - показываем только товары новее сохраненного времени.
 * 
 * Формат хранения: userId -> (query -> lastPublishTime)
 * 
 * При первом запуске парсера для запроса:
 * 1. Получаем самый свежий товар
 * 2. Сохраняем его publishTime как исходную точку
 * 3. В следующих циклах выводим только товары с publishTime > сохраненного
 */
public class QueryLastProductManager {
    private static final Logger logger = LoggerFactory.getLogger(QueryLastProductManager.class);
    private static final ObjectMapper objectMapper = new ObjectMapper();
    
    // Кэш в памяти: userId -> (query -> lastPublishTime)
    private static final Map<Long, Map<String, Long>> cache = new ConcurrentHashMap<>();
    
    // Имя файла для хранения данных
    private static final String STORAGE_DIR = "query_timestamps";
    
    /**
     * Получить время публикации последнего товара для запроса пользователя
     * @param userId ID пользователя
     * @param query Поисковый запрос
     * @param site Сайт (mercari, goofish)
     * @return Время публикации в миллисекундах или 0 если не найдено
     */
    public static long getLastPublishTime(long userId, String query, String site) {
        String key = normalizeKey(query, site);
        
        // Сначала проверяем кэш
        Map<String, Long> userCache = cache.get(userId);
        if (userCache != null && userCache.containsKey(key)) {
            long time = userCache.get(key);
            logger.debug("Got lastPublishTime from cache for user {} query '{}': {}", userId, key, time);
            return time;
        }
        
        // Загружаем из файла
        Map<String, Long> userData = loadUserData(userId);
        if (userData.containsKey(key)) {
            long time = userData.get(key);
            // Сохраняем в кэш
            cache.computeIfAbsent(userId, k -> new ConcurrentHashMap<>()).put(key, time);
            logger.debug("Got lastPublishTime from file for user {} query '{}': {}", userId, key, time);
            return time;
        }
        
        logger.debug("No lastPublishTime found for user {} query '{}'", userId, key);
        return 0;
    }
    
    /**
     * Установить время публикации последнего товара для запроса пользователя
     * @param userId ID пользователя
     * @param query Поисковый запрос
     * @param site Сайт (mercari, goofish)
     * @param publishTime Время публикации в миллисекундах
     */
    public static void setLastPublishTime(long userId, String query, String site, long publishTime) {
        String key = normalizeKey(query, site);
        
        // Обновляем кэш
        cache.computeIfAbsent(userId, k -> new ConcurrentHashMap<>()).put(key, publishTime);
        
        // Сохраняем в файл
        Map<String, Long> userData = loadUserData(userId);
        userData.put(key, publishTime);
        saveUserData(userId, userData);
        
        logger.info("Set lastPublishTime for user {} query '{}': {}", userId, key, publishTime);
    }
    
    /**
     * Обновить время публикации если новое время больше текущего
     * @param userId ID пользователя
     * @param query Поисковый запрос
     * @param site Сайт (mercari, goofish)
     * @param publishTime Новое время публикации
     * @return true если время было обновлено
     */
    public static boolean updateIfNewer(long userId, String query, String site, long publishTime) {
        long currentTime = getLastPublishTime(userId, query, site);
        
        if (publishTime > currentTime) {
            setLastPublishTime(userId, query, site, publishTime);
            logger.info("Updated lastPublishTime for user {} query '{}': {} -> {}", 
                    userId, normalizeKey(query, site), currentTime, publishTime);
            return true;
        }
        
        return false;
    }
    
    /**
     * Очистить время для конкретного запроса
     * @param userId ID пользователя
     * @param query Поисковый запрос
     * @param site Сайт (mercari, goofish)
     */
    public static void clearForQuery(long userId, String query, String site) {
        String key = normalizeKey(query, site);
        
        // Удаляем из кэша
        Map<String, Long> userCache = cache.get(userId);
        if (userCache != null) {
            userCache.remove(key);
        }
        
        // Удаляем из файла
        Map<String, Long> userData = loadUserData(userId);
        userData.remove(key);
        saveUserData(userId, userData);
        
        logger.info("Cleared lastPublishTime for user {} query '{}'", userId, key);
    }
    
    /**
     * Очистить все данные пользователя
     * @param userId ID пользователя
     */
    public static void clearAllForUser(long userId) {
        // Удаляем из кэша
        cache.remove(userId);
        
        // Удаляем файл
        String filename = getFilename(userId);
        FileStorage.deleteFile(filename);
        
        logger.info("Cleared all lastPublishTime data for user {}", userId);
    }
    
    /**
     * Получить все сохраненные времена для пользователя
     * @param userId ID пользователя
     * @return Map: query -> lastPublishTime
     */
    public static Map<String, Long> getAllForUser(long userId) {
        return new HashMap<>(loadUserData(userId));
    }
    
    /**
     * Проверить, есть ли сохраненное время для запроса (первый ли это запуск)
     * @param userId ID пользователя
     * @param query Поисковый запрос
     * @param site Сайт
     * @return true если это первый запуск для данного запроса
     */
    public static boolean isFirstRun(long userId, String query, String site) {
        return getLastPublishTime(userId, query, site) == 0;
    }
    
    /**
     * Нормализация ключа (query + site)
     */
    private static String normalizeKey(String query, String site) {
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase();
        String normalizedSite = site == null ? "unknown" : site.trim().toLowerCase();
        return normalizedSite + ":" + normalizedQuery;
    }
    
    /**
     * Получить имя файла для пользователя
     */
    private static String getFilename(long userId) {
        return STORAGE_DIR + "/user_" + userId + "_timestamps.json";
    }
    
    /**
     * Загрузить данные пользователя из файла
     */
    private static Map<String, Long> loadUserData(long userId) {
        String filename = getFilename(userId);
        String json = FileStorage.readJson(filename);
        
        if (json == null || json.isEmpty() || json.equals("{}")) {
            return new HashMap<>();
        }
        
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Long>>() {});
        } catch (Exception e) {
            logger.error("Error loading timestamp data for user {}: {}", userId, e.getMessage());
            return new HashMap<>();
        }
    }
    
    /**
     * Сохранить данные пользователя в файл
     */
    private static void saveUserData(long userId, Map<String, Long> data) {
        String filename = getFilename(userId);
        
        try {
            String json = objectMapper.writeValueAsString(data);
            FileStorage.writeJson(filename, json);
            logger.debug("Saved timestamp data for user {}: {} entries", userId, data.size());
        } catch (Exception e) {
            logger.error("Error saving timestamp data for user {}: {}", userId, e.getMessage());
        }
    }
    
    /**
     * Очистить весь кэш (для тестирования или перезапуска)
     */
    public static void clearCache() {
        cache.clear();
        logger.info("Cleared all timestamp cache");
    }
}
