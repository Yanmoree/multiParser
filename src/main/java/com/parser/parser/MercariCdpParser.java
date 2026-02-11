package com.parser.parser;

import com.parser.model.Product;
import com.parser.storage.QueryLastProductManager;
import com.parser.util.HttpUtils;
import io.github.bonigarcia.wdm.WebDriverManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.logging.LoggingPreferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.logging.Level;

/**
 * Парсер Mercari через API с перехватом заголовков через Chrome Performance Logs
 */
public class MercariCdpParser extends BaseParser {
    private static final Logger logger = LoggerFactory.getLogger(MercariCdpParser.class);
    
    private static final String API_URL = "https://api.mercari.jp/v2/entities:search";
    private static final String SEARCH_PAGE = "https://jp.mercari.com/search?keyword=test&sort=created_time&order=desc";
    
    // Кэш заголовков
    private static Map<String, String> cachedHeaders = null;
    private static long headersTimestamp = 0;
    private static final long HEADERS_TTL = 30 * 60 * 1000; // 30 минут
    
    public MercariCdpParser() {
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
            Map<String, String> headers = getHeaders();
            
            if (headers == null || headers.isEmpty()) {
                logger.error("Не удалось получить заголовки");
                return products;
            }
            
            String response = sendApiRequest(query, headers);
            
            if (response != null) {
                products = parseApiResponse(response, query);
                logger.info("Найдено {} товаров для '{}'", products.size(), query);
            }
            
        } catch (Exception e) {
            logger.error("Ошибка: {}", e.getMessage(), e);
        }
        
        return products;
    }
    
    private synchronized Map<String, String> getHeaders() {
        if (cachedHeaders != null && !cachedHeaders.isEmpty()) {
            if (System.currentTimeMillis() - headersTimestamp < HEADERS_TTL) {
                logger.info("Используем кэш ({} заголовков)", cachedHeaders.size());
                return cachedHeaders;
            }
        }
        
        logger.info("Перехватываем заголовки через Chrome Performance Logs...");
        cachedHeaders = interceptHeadersWithPerformanceLogs();
        headersTimestamp = System.currentTimeMillis();
        
        return cachedHeaders;
    }
    
    /**
     * Перехват заголовков через Chrome Performance Logs
     */
    private Map<String, String> interceptHeadersWithPerformanceLogs() {
        Map<String, String> headers = new HashMap<>();
        ChromeDriver driver = null;
        
        try {
            WebDriverManager.chromedriver().setup();
            
            // Настраиваем логирование
            LoggingPreferences logPrefs = new LoggingPreferences();
            logPrefs.enable(LogType.PERFORMANCE, Level.ALL);
            
            ChromeOptions options = new ChromeOptions();
            options.addArguments("--headless=new");
            options.addArguments("--disable-gpu");
            options.addArguments("--no-sandbox");
            options.addArguments("--disable-dev-shm-usage");
            options.addArguments("--window-size=1920,1080");
            options.addArguments("--lang=ja");
            options.addArguments("--disable-blink-features=AutomationControlled");
            options.setExperimentalOption("excludeSwitches", Collections.singletonList("enable-automation"));
            options.setExperimentalOption("useAutomationExtension", false);
            
            // Включаем Performance logs
            options.setCapability("goog:loggingPrefs", logPrefs);
            
            // Включаем Network через perfLoggingPrefs
            Map<String, Object> perfLogPrefs = new HashMap<>();
            perfLogPrefs.put("enableNetwork", true);
            options.setExperimentalOption("perfLoggingPrefs", perfLogPrefs);
            
            driver = new ChromeDriver(options);
            driver.manage().timeouts().pageLoadTimeout(Duration.ofSeconds(60));
            
            logger.info("Загружаем Mercari...");
            driver.get(SEARCH_PAGE);
            
            // Ждём загрузки страницы и API запросов
            Thread.sleep(10000);
            
            // Получаем логи
            List<LogEntry> logs = driver.manage().logs().get(LogType.PERFORMANCE).getAll();
            logger.info("Получено {} записей логов", logs.size());
            
            for (LogEntry entry : logs) {
                try {
                    JSONObject message = new JSONObject(entry.getMessage());
                    JSONObject msg = message.optJSONObject("message");
                    
                    if (msg == null) continue;
                    
                    String method = msg.optString("method", "");
                    
                    // Ищем Network.requestWillBeSent
                    if ("Network.requestWillBeSent".equals(method)) {
                        JSONObject params = msg.optJSONObject("params");
                        if (params == null) continue;
                        
                        JSONObject request = params.optJSONObject("request");
                        if (request == null) continue;
                        
                        String url = request.optString("url", "");
                        
                        if (url.contains("api.mercari.jp") && url.contains("entities:search")) {
                            logger.info("Найден API запрос: {}", url);
                            
                            JSONObject requestHeaders = request.optJSONObject("headers");
                            if (requestHeaders != null) {
                                for (String key : requestHeaders.keySet()) {
                                    String value = requestHeaders.optString(key, "");
                                    
                                    // Пропускаем служебные заголовки
                                    if (!key.equalsIgnoreCase("Host") && 
                                        !key.equalsIgnoreCase("Content-Length") &&
                                        !key.equalsIgnoreCase("Connection") &&
                                        !key.startsWith(":")) {
                                        headers.put(key, value);
                                    }
                                }
                                
                                logger.info("Перехвачено {} заголовков", headers.size());
                                
                                // Логируем важные заголовки для отладки
                                if (headers.containsKey("Dpop")) {
                                    logger.info("DPoP токен найден (длина: {})", headers.get("Dpop").length());
                                }
                                if (headers.containsKey("X-Platform")) {
                                    logger.info("X-Platform: {}", headers.get("X-Platform"));
                                }
                                
                                break; // Нашли нужный запрос
                            }
                        }
                    }
                } catch (Exception e) {
                    // Игнорируем ошибки парсинга отдельных записей
                }
            }
            
            if (headers.isEmpty()) {
                logger.warn("Заголовки не найдены в логах. Пробуем подождать ещё...");
                Thread.sleep(5000);
                
                // Повторная попытка
                logs = driver.manage().logs().get(LogType.PERFORMANCE).getAll();
                logger.info("Повторная попытка: {} записей логов", logs.size());
                
                for (LogEntry entry : logs) {
                    try {
                        JSONObject message = new JSONObject(entry.getMessage());
                        JSONObject msg = message.optJSONObject("message");
                        if (msg == null) continue;
                        
                        String method = msg.optString("method", "");
                        if ("Network.requestWillBeSent".equals(method)) {
                            JSONObject params = msg.optJSONObject("params");
                            if (params == null) continue;
                            
                            JSONObject request = params.optJSONObject("request");
                            if (request == null) continue;
                            
                            String url = request.optString("url", "");
                            if (url.contains("api.mercari.jp")) {
                                logger.info("Найден запрос к Mercari API: {}", url);
                                
                                JSONObject requestHeaders = request.optJSONObject("headers");
                                if (requestHeaders != null) {
                                    for (String key : requestHeaders.keySet()) {
                                        String value = requestHeaders.optString(key, "");
                                        if (!key.startsWith(":")) {
                                            headers.put(key, value);
                                        }
                                    }
                                    if (!headers.isEmpty()) {
                                        logger.info("Перехвачено {} заголовков (повторная попытка)", headers.size());
                                        break;
                                    }
                                }
                            }
                        }
                    } catch (Exception e) {
                        // Игнорируем
                    }
                }
            }
            
        } catch (Exception e) {
            logger.error("Ошибка перехвата: {}", e.getMessage(), e);
        } finally {
            if (driver != null) {
                try { 
                    driver.quit(); 
                } catch (Exception e) {
                    logger.debug("Ошибка закрытия драйвера: {}", e.getMessage());
                }
            }
        }
        
        return headers;
    }
    
    private String sendApiRequest(String query, Map<String, String> headers) {
        try {
            JSONObject body = new JSONObject();
            body.put("userId", "");
            body.put("config", new JSONObject().put("responseToggles", new JSONArray().put("QUERY_SUGGESTION_WEB_1")));
            body.put("indexRouting", "INDEX_ROUTING_UNSPECIFIED");
            body.put("laplaceDeviceUuid", UUID.randomUUID().toString());
            body.put("pageSize", 120);
            body.put("pageToken", "");
            body.put("searchCondition", new JSONObject()
                .put("keyword", query)
                .put("excludeKeyword", "")
                .put("sort", "SORT_CREATED_TIME")
                .put("order", "ORDER_DESC"));
            body.put("searchSessionId", UUID.randomUUID().toString().replace("-", ""));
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
            
            logger.debug("Отправляем запрос к API с {} заголовками", headers.size());
            
            String response = HttpUtils.sendPostRequest(API_URL, body.toString(), headers);
            logger.info("API ответ получен ({} символов)", response != null ? response.length() : 0);
            
            return response;
            
        } catch (Exception e) {
            logger.error("Ошибка запроса: {}", e.getMessage());
            if (e.getMessage() != null && (e.getMessage().contains("401") || e.getMessage().contains("403"))) {
                cachedHeaders = null;
            }
        }
        
        return null;
    }
    
    private List<Product> parseApiResponse(String response, String query) {
        List<Product> products = new ArrayList<>();
        
        try {
            JSONObject json = new JSONObject(response);
            JSONArray items = json.optJSONArray("items");
            
            if (items == null) {
                logger.warn("Нет массива items в ответе");
                return products;
            }
            
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null) {
                    Product p = parseItem(item, query);
                    if (p != null) products.add(p);
                }
            }
            
        } catch (Exception e) {
            logger.error("Ошибка парсинга: {}", e.getMessage());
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
            
            Object price = item.opt("price");
            if (price instanceof Number) p.setPrice(((Number) price).doubleValue());
            
            JSONArray thumbs = item.optJSONArray("thumbnails");
            if (thumbs != null && thumbs.length() > 0) p.addImage(thumbs.optString(0, ""));
            
            long created = item.optLong("created", 0);
            if (created > 0) {
                if (created < 10000000000L) created *= 1000;
                p.setPublishTime(created);
            }
            
            p.setLocation("Mercari Japan");
            return p;
            
        } catch (Exception e) {
            return null;
        }
    }
    
    public List<Product> searchNewProducts(long userId, String query, int maxPages) {
        List<Product> all = search(query, maxPages, 30, 0);
        if (all.isEmpty()) return all;
        
        long lastTime = QueryLastProductManager.getLastPublishTime(userId, query, "mercari");
        boolean first = (lastTime == 0);
        
        all.sort((a, b) -> {
            Long t1 = a.getPublishTime() != null ? a.getPublishTime() : 0L;
            Long t2 = b.getPublishTime() != null ? b.getPublishTime() : 0L;
            return t2.compareTo(t1);
        });
        
        Long newest = null;
        for (Product p : all) {
            if (p.getPublishTime() != null && p.getPublishTime() > 0) {
                if (newest == null || p.getPublishTime() > newest) newest = p.getPublishTime();
            }
        }
        
        if (first) {
            if (newest != null) QueryLastProductManager.setLastPublishTime(userId, query, "mercari", newest);
            return all.isEmpty() ? all : all.subList(0, 1);
        }
        
        List<Product> newOnes = new ArrayList<>();
        for (Product p : all) {
            if (p.getPublishTime() != null && p.getPublishTime() > lastTime) newOnes.add(p);
        }
        
        if (newest != null && newest > lastTime) {
            QueryLastProductManager.setLastPublishTime(userId, query, "mercari", newest);
        }
        
        logger.info("{} новых для '{}'", newOnes.size(), query);
        return newOnes;
    }
    
    public void refreshHeaders() {
        cachedHeaders = null;
        headersTimestamp = 0;
        getHeaders();
    }
    
    public static Map<String, String> getCachedHeaders() {
        return cachedHeaders != null ? new HashMap<>(cachedHeaders) : null;
    }
    
    @Override
    protected String executeSearchRequest(String url, String query, int page, int rows) { return null; }
    
    @Override
    protected List<Product> parseResponse(String response, String query) { return new ArrayList<>(); }
    
    @Override
    protected int getRequestDelay() { return 1000; }
    
    @Override
    protected boolean shouldStopOnError(Exception e) { return false; }
}
