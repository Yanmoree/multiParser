package com.parser.parser;

import com.parser.model.Product;
import com.parser.service.MercariHeaderService;
import com.parser.storage.QueryLastProductManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPInputStream;

/**
 * Парсер Mercari через API с перехватом заголовков через Chrome CDP
 */
public class MercariApiParser extends BaseParser {
    private static final Logger logger = LoggerFactory.getLogger(MercariApiParser.class);
    
    private static final String API_URL = "https://api.mercari.jp/v2/entities:search";
    
    public MercariApiParser() {
        super("mercari", "https://jp.mercari.com");
    }
    
    @Override
    protected String buildSearchUrl(String query, int page, int rows) {
        return API_URL;
    }
    
    @Override
    public List<Product> search(String query, int maxPages, int rowsPerPage, int maxAgeMinutes) {
        List<Product> products = new ArrayList<>();
        
        try {
            // Получаем заголовки через MercariHeaderService
            Map<String, String> headers = MercariHeaderService.getHeaders();
            
            if (headers == null || headers.isEmpty()) {
                logger.error("❌ Не удалось получить заголовки");
                return products;
            }
            
            if (!MercariHeaderService.validateHeaders(headers)) {
                logger.warn("⚠️ Заголовки невалидны, пробуем обновить...");
                headers = MercariHeaderService.refreshHeaders();
                
                if (headers == null || headers.isEmpty() || !MercariHeaderService.validateHeaders(headers)) {
                    logger.error("❌ Не удалось получить валидные заголовки");
                    return products;
                }
            }
            
            logger.info("🔍 Поиск Mercari: '{}' (страниц: {}, на странице: {})", query, maxPages, rowsPerPage);
            
            String pageToken = "";
            
            for (int page = 1; page <= maxPages; page++) {
                String response = sendApiRequest(query, headers, rowsPerPage, pageToken);
                
                if (response == null) {
                    logger.warn("⚠️ Пустой ответ на странице {}", page);
                    break;
                }
                
                JSONObject json = new JSONObject(response);
                List<Product> pageProducts = parseApiResponse(response, query);
                
                if (pageProducts.isEmpty()) {
                    logger.info("📄 Страница {}: товаров не найдено", page);
                    break;
                }
                
                products.addAll(pageProducts);
                logger.info("📄 Страница {}: найдено {} товаров", page, pageProducts.size());
                
                // Получаем токен следующей страницы
                pageToken = json.optString("nextPageToken", "");
                if (pageToken.isEmpty()) {
                    logger.info("📄 Достигнут конец результатов");
                    break;
                }
                
                // Задержка между запросами
                if (page < maxPages) {
                    Thread.sleep(getRequestDelay());
                }
            }
            
            logger.info("✅ Всего найдено {} товаров для '{}'", products.size(), query);
            
        } catch (Exception e) {
            logger.error("❌ Ошибка поиска: {}", e.getMessage(), e);
        }
        
        return products;
    }
    
    private String sendApiRequest(String query, Map<String, String> headers, int pageSize, String pageToken) {
        try {
            JSONObject body = new JSONObject();
            body.put("userId", "");
            body.put("pageSize", pageSize);
            body.put("pageToken", pageToken);
            body.put("searchSessionId", UUID.randomUUID().toString().replace("-", ""));
            body.put("indexRouting", "INDEX_ROUTING_UNSPECIFIED");
            body.put("laplaceDeviceUuid", UUID.randomUUID().toString());
            body.put("serviceFrom", "suruga");
            body.put("source", "BaseSerp");
            body.put("thumbnailTypes", new JSONArray());
            body.put("useDynamicAttribute", true);
            body.put("withAuction", true);
            body.put("withItemBrand", true);
            body.put("withItemPromotions", true);
            body.put("withItemSize", false);
            body.put("withItemSizes", true);
            body.put("withOfferPricePromotion", true);
            body.put("withParentProducts", false);
            body.put("withProductArticles", true);
            body.put("withProductSuggest", true);
            body.put("withSearchConditionId", false);
            body.put("withShopname", false);
            body.put("withSuggestedItems", true);
            
            // searchCondition
            JSONObject searchCondition = new JSONObject();
            searchCondition.put("keyword", query);
            searchCondition.put("excludeKeyword", "");
            searchCondition.put("sort", "SORT_CREATED_TIME");
            searchCondition.put("order", "ORDER_DESC");
            body.put("searchCondition", searchCondition);
            
            // config с responseToggles
            JSONObject config = new JSONObject();
            config.put("responseToggles", new JSONArray().put("QUERY_SUGGESTION_WEB_1"));
            body.put("config", config);
            
            URL url = new URL(API_URL);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            
            // Устанавливаем перехваченные заголовки
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                conn.setRequestProperty(entry.getKey(), entry.getValue());
            }
            
            // Убеждаемся что Content-Type установлен
            conn.setRequestProperty("Content-Type", "application/json");
            
            byte[] bodyBytes = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setRequestProperty("Content-Length", String.valueOf(bodyBytes.length));
            
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
            }
            
            int code = conn.getResponseCode();
            logger.debug("📡 API ответ: {}", code);
            
            if (code == 200) {
                java.io.InputStream is = conn.getInputStream();
                if ("gzip".equalsIgnoreCase(conn.getContentEncoding())) {
                    is = new GZIPInputStream(is);
                }
                
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                return sb.toString();
            } else {
                // Читаем ошибку
                java.io.InputStream errorStream = conn.getErrorStream();
                if (errorStream != null) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(errorStream, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = r.readLine()) != null) sb.append(line);
                    }
                    logger.error("❌ API ошибка {}: {}", code, sb.toString());
                }
                
                // Если 401/403 - сбрасываем кэш заголовков
                if (code == 401 || code == 403) {
                    logger.warn("⚠️ Ошибка авторизации, сбрасываем кэш заголовков");
                    MercariHeaderService.clearCache();
                }
            }
            
        } catch (Exception e) {
            logger.error("❌ Ошибка запроса: {}", e.getMessage());
        }
        
        return null;
    }
    
    private List<Product> parseApiResponse(String response, String query) {
        List<Product> products = new ArrayList<>();
        
        try {
            JSONObject json = new JSONObject(response);
            JSONArray items = json.optJSONArray("items");
            
            if (items == null || items.length() == 0) {
                return products;
            }
            
            // Логируем первый товар для отладки
            if (items.length() > 0) {
                JSONObject firstItem = items.optJSONObject(0);
                if (firstItem != null) {
                    System.out.println("\n=== ПЕРВЫЙ ТОВАР JSON ===");
                    System.out.println("Ключи: " + firstItem.keySet());
                    System.out.println("price: " + firstItem.opt("price"));
                    System.out.println("itemPrice: " + firstItem.opt("itemPrice"));
                    // Сохраним первый товар в файл
                    try {
                        java.nio.file.Files.writeString(
                            java.nio.file.Path.of("/tmp/mercari_first_item.json"),
                            firstItem.toString(2)
                        );
                        System.out.println("Сохранено в /tmp/mercari_first_item.json");
                    } catch (Exception e) {
                        System.out.println("Ошибка сохранения: " + e.getMessage());
                    }
                    System.out.println("=== КОНЕЦ ===");
                }
            }
            
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null) {
                    Product p = parseItem(item, query);
                    if (p != null) products.add(p);
                }
            }
            
        } catch (Exception e) {
            logger.error("❌ Ошибка парсинга ответа: {}", e.getMessage());
        }
        
        return products;
    }
    
    private Product parseItem(JSONObject item, String query) {
        try {
            String id = item.optString("id", "");
            if (id.isEmpty()) return null;
            
            String status = item.optString("status", "");
            if (status.contains("SOLD") || status.contains("TRADING")) return null;
            
            Product p = new Product();
            p.setId(id);
            p.setSite("mercari");
            p.setQuery(query);
            p.setUrl("https://jp.mercari.com/item/" + id);
            p.setTitle(item.optString("name", "Mercari Item"));
            
            // Цена - может быть в разных местах
            double priceValue = 0;
            
            // Попробуем разные пути к цене
            Object price = item.opt("price");
            if (price instanceof Number) {
                priceValue = ((Number) price).doubleValue();
            } else if (price instanceof String) {
                try {
                    priceValue = Double.parseDouble((String) price);
                } catch (NumberFormatException ignored) {}
            } else if (price instanceof JSONObject) {
                // Цена может быть объектом с полем amount
                JSONObject priceObj = (JSONObject) price;
                priceValue = priceObj.optDouble("amount", priceObj.optDouble("value", 0));
            }
            
            // Если цена всё ещё 0, попробуем другие поля
            if (priceValue == 0) {
                priceValue = item.optDouble("itemPrice", 0);
            }
            if (priceValue == 0) {
                priceValue = item.optDouble("displayPrice", 0);
            }
            
            p.setPrice(priceValue);
            
            // Изображения
            JSONArray thumbs = item.optJSONArray("thumbnails");
            if (thumbs != null && thumbs.length() > 0) {
                for (int i = 0; i < Math.min(thumbs.length(), 5); i++) {
                    String imgUrl = thumbs.optString(i, "");
                    if (!imgUrl.isEmpty()) {
                        p.addImage(imgUrl);
                    }
                }
            }
            
            // Время создания
            long created = item.optLong("created", 0);
            if (created > 0) {
                if (created < 10000000000L) created *= 1000;
                p.setPublishTime(created);
                
                // Вычисляем возраст в минутах
                long ageMs = System.currentTimeMillis() - created;
                int ageMinutes = (int) (ageMs / (1000 * 60));
                p.setAgeMinutes(Math.max(0, ageMinutes));
            }
            
            // Продавец
            JSONObject seller = item.optJSONObject("seller");
            if (seller != null) {
                String sellerName = seller.optString("name", "");
                if (!sellerName.isEmpty()) {
                    p.setSeller(sellerName);
                }
            }
            
            p.setLocation("Mercari Japan");
            return p;
            
        } catch (Exception e) {
            logger.debug("Ошибка парсинга товара: {}", e.getMessage());
            return null;
        }
    }
    
    /**
     * Поиск только новых товаров (новее последнего сохраненного времени)
     */
    public List<Product> searchNewProducts(long userId, String query, int maxPages) {
        logger.info("🔍 Поиск НОВЫХ товаров Mercari: query='{}', userId={}", query, userId);
        
        List<Product> all = search(query, maxPages, 30, 0);
        if (all.isEmpty()) {
            logger.warn("⚠️ Товары не найдены для '{}'", query);
            return all;
        }
        
        long lastTime = QueryLastProductManager.getLastPublishTime(userId, query, "mercari");
        boolean isFirstRun = (lastTime == 0);
        
        logger.info("📊 Последнее время для '{}': {} (первый запуск: {})", 
            query, lastTime > 0 ? new Date(lastTime) : "null", isFirstRun);
        
        // Сортируем по времени (новые первые)
        all.sort((a, b) -> {
            Long t1 = a.getPublishTime() != null ? a.getPublishTime() : 0L;
            Long t2 = b.getPublishTime() != null ? b.getPublishTime() : 0L;
            return t2.compareTo(t1);
        });
        
        // Находим самый свежий товар
        Long newestTime = null;
        for (Product p : all) {
            if (p.getPublishTime() != null && p.getPublishTime() > 0) {
                if (newestTime == null || p.getPublishTime() > newestTime) {
                    newestTime = p.getPublishTime();
                }
            }
        }
        
        // Если первый запуск - сохраняем время и возвращаем 1 товар
        if (isFirstRun) {
            if (newestTime != null) {
                QueryLastProductManager.setLastPublishTime(userId, query, "mercari", newestTime);
                logger.info("📌 Первый запуск - сохранено время: {}", new Date(newestTime));
            }
            return all.isEmpty() ? all : all.subList(0, 1);
        }
        
        // Фильтруем новые товары
        List<Product> newProducts = new ArrayList<>();
        for (Product p : all) {
            if (p.getPublishTime() != null && p.getPublishTime() > lastTime) {
                newProducts.add(p);
            }
        }
        
        // Обновляем время
        if (newestTime != null && newestTime > lastTime) {
            QueryLastProductManager.setLastPublishTime(userId, query, "mercari", newestTime);
            logger.info("📌 Обновлено время: {}", new Date(newestTime));
        }
        
        logger.info("📦 Найдено {} новых товаров для '{}'", newProducts.size(), query);
        return newProducts;
    }
    
    /**
     * Принудительное обновление заголовков
     */
    public void refreshHeaders() {
        MercariHeaderService.refreshHeaders();
    }
    
    @Override
    protected String executeSearchRequest(String url, String query, int page, int rows) { 
        return null; 
    }
    
    @Override
    protected List<Product> parseResponse(String response, String query) { 
        return new ArrayList<>(); 
    }
    
    @Override
    protected int getRequestDelay() { 
        return 1500; 
    }
    
    @Override
    protected boolean shouldStopOnError(Exception e) { 
        return false; 
    }
}
