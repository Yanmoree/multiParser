package com.parser.core;

import com.parser.config.Config;
import com.parser.model.Product;
import com.parser.model.UserSettings;
import com.parser.parser.ParserFactory;
import com.parser.parser.SiteParser;
import com.parser.parser.GoofishParser;
import com.parser.parser.MercariApiParser;
import com.parser.service.CookieService;
import com.parser.storage.UserDataManager;
import com.parser.storage.WhitelistManager;
import com.parser.telegram.TelegramNotificationService;

import java.util.*;
import java.util.concurrent.*;

public class ThreadManager {
    private final Map<Long, UserSession> userSessions = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor threadPool;
    private final ScheduledExecutorService scheduler;

    private int totalProductsFound = 0;
    private int totalRequestsMade = 0;
    private final Date startTime = new Date();

    // Список User-Agent для ротации
    private static final String[] USER_AGENTS = {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:109.0) Gecko/20100101 Firefox/121.0",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_2 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.2 Mobile/15E148 Safari/604.1"
    };

    public ThreadManager() {
        int coreSize = Config.getThreadPoolCoreSize();
        int maxSize = Config.getThreadPoolMaxSize();
        int keepAlive = Config.getInt("thread.pool.keepalive.seconds", 60);

        BlockingQueue<Runnable> workQueue = new LinkedBlockingQueue<>(50);
        threadPool = new ThreadPoolExecutor(coreSize, maxSize, keepAlive, TimeUnit.SECONDS,
                workQueue, new ThreadPoolExecutor.CallerRunsPolicy());

        scheduler = Executors.newScheduledThreadPool(1);
    }

    public boolean startUserParser(long userId) {
        if (!WhitelistManager.isUserAllowed(userId)) {
            TelegramNotificationService.sendMessage(userId, "❌ У вас нет доступа к боту");
            return false;
        }

        if (userSessions.containsKey(userId) && userSessions.get(userId).isRunning()) {
            TelegramNotificationService.sendMessage(userId, "⚠️ Парсер уже запущен");
            return false;
        }

        List<String> queries = UserDataManager.getUserQueries(userId);
        if (queries.isEmpty()) {
            TelegramNotificationService.sendMessage(userId, "📭 Нет поисковых запросов. Добавьте: /addquery");
            return false;
        }

        UserSettings settings = UserDataManager.getUserSettings(userId);
        UserSession session = new UserSession(userId, queries, settings);
        userSessions.put(userId, session);

        threadPool.submit(() -> runUserParser(session));

        TelegramNotificationService.sendMessage(userId,
                "✅ Парсер запущен!\n📋 Запросов: " + queries.size() + "\n⏱ Интервал проверки: " + settings.getCheckInterval() + " сек");

        return true;
    }

    private void runUserParser(UserSession session) {
        long userId = session.getUserId();
        session.setRunning(true);

        try {
            // Создаём парсеры с поддержкой searchNewProducts
            GoofishParser goofishParser = new GoofishParser();
            MercariApiParser mercariParser = new MercariApiParser(); // API парсер с BrowserMob Proxy

            while (session.isRunning() && !Thread.currentThread().isInterrupted()) {
                for (String query : session.getQueries()) {
                    if (!session.isRunning()) break;

                    // Парсим GooFish - используем новую логику с временем публикации
                    try {
                        // searchNewProducts: при первом запуске возвращает 1 товар,
                        // при последующих - только новые (новее сохранённого времени)
                        List<Product> products = goofishParser.searchNewProducts(query, userId, 1);

                        totalRequestsMade++;
                        session.incrementRequestsMade();

                        if (!products.isEmpty()) {
                            session.addProductsFound(products.size());
                            totalProductsFound += products.size();
                            // Отправляем напрямую - фильтрация уже выполнена в searchNewProducts
                            sendNewProductNotifications(userId, products, query, session.getSettings());
                            UserDataManager.addUserProducts(userId, products);
                        }

                        Thread.sleep(Config.getInt("api.goofish.delay.between.requests", 2000));

                    } catch (Exception e) {
                        session.incrementErrors();
                        session.setLastError("GooFish error: " + e.getMessage());
                    }

                    if (!session.isRunning()) break;

                    // Парсим Mercari - используем новую логику с временем публикации
                    try {
                        List<Product> mercariProducts = mercariParser.searchNewProducts(userId, query, 1);

                        totalRequestsMade++;
                        session.incrementRequestsMade();

                        if (!mercariProducts.isEmpty()) {
                            session.addProductsFound(mercariProducts.size());
                            totalProductsFound += mercariProducts.size();
                            sendNewProductNotifications(userId, mercariProducts, query + " (Mercari)", session.getSettings());
                            UserDataManager.addUserProducts(userId, mercariProducts);
                        }

                        Thread.sleep(3000); // Задержка между парсерами

                    } catch (Exception e) {
                        session.incrementErrors();
                        session.setLastError("Mercari error: " + e.getMessage());
                    }
                }

                int interval = session.getSettings().getCheckInterval();
                for (int i = 0; i < interval && session.isRunning(); i++) {
                    Thread.sleep(1000);
                }

                session.setLastIterationTime(new Date());
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            TelegramNotificationService.sendMessage(userId,
                    "❌ Критическая ошибка парсера: " + e.getMessage());
        } finally {
            session.setRunning(false);
            userSessions.remove(userId);
            String message = String.format("🛑 Парсер остановлен\n📦 Найдено товаров: %d\n❌ Ошибок: %d",
                    session.getTotalProductsFound(), session.getErrorsCount());
            TelegramNotificationService.sendMessage(userId, message);
        }
    }

    /**
     * Новый метод отправки уведомлений - без проверки по ID,
     * т.к. фильтрация уже выполнена в searchNewProducts() по времени публикации
     */
    private void sendNewProductNotifications(long userId, List<Product> products, String query, UserSettings settings) {
        if (products == null || products.isEmpty()) {
            return;
        }

        // Сортируем по времени публикации (сначала новые)
        List<Product> productsToSend = new ArrayList<>(products);
        productsToSend.sort((a, b) -> {
            Long t1 = a.getPublishTime() != null ? a.getPublishTime() : 0L;
            Long t2 = b.getPublishTime() != null ? b.getPublishTime() : 0L;
            return t2.compareTo(t1); // Новые сверху
        });

        String summary = String.format("🔍 Найдено <b>%d новых товаров</b> по запросу: <i>%s</i>\n\n",
                productsToSend.size(), escapeHtml(query));
        TelegramNotificationService.sendHtmlMessage(userId, summary);

        for (int i = 0; i < productsToSend.size(); i++) {
            Product p = productsToSend.get(i);

            try {
                if (p.hasCoverImage()) {
                    sendProductWithPhoto(userId, p, i + 1, productsToSend.size());
                } else {
                    sendProductAsText(userId, p, i + 1, productsToSend.size());
                }

                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                // Не логируем ошибки отправки
            }
        }
    }

    private void sendProductWithPhoto(long userId, Product p, int number, int total) {
        try {
            String caption = formatProductCaption(p, number, total);
            boolean sent = TelegramNotificationService.sendPhotoWithHtmlCaption(userId,
                    p.getCoverImageUrl(), caption);
            if (!sent) {
                sendProductAsText(userId, p, number, total);
            }
        } catch (Exception e) {
            sendProductAsText(userId, p, number, total);
        }
    }

    private void sendProductAsText(long userId, Product p, int number, int total) {
        try {
            String message = formatProductCaption(p, number, total);
            TelegramNotificationService.sendHtmlMessage(userId, message);
        } catch (Exception e) {
            // Не логируем ошибки
        }
    }

    private String formatProductCaption(Product p, int number, int total) {
        String fullTitle = p.getTitle();
        if (fullTitle == null || fullTitle.isEmpty() || "No title".equals(fullTitle)) {
            fullTitle = "Товар #" + p.getId();
        }

        String titleLink = String.format("<a href=\"%s\"><b>%s</b></a>",
                escapeHtml(p.getUrl()),
                escapeHtml(fullTitle));

        // Разные курсы для Mercari (йены) и GooFish (юани)
        double priceOriginal = p.getPrice();
        double priceRub;
        String priceStr;
        String platform;
        
        if ("mercari".equalsIgnoreCase(p.getSite())) {
            // Mercari - йены, курс ~0.65 руб/йена
            priceRub = priceOriginal * 0.65;
            priceStr = String.format("💰 <b>¥%.0f</b> (≈%.0f руб.) 🇯🇵", priceOriginal, priceRub);
            platform = "Mercari";
        } else {
            // GooFish - юани, курс ~14 руб/юань
            priceRub = priceOriginal * 14;
            priceStr = String.format("💰 <b>%.0f ¥</b> (≈%.0f руб.) 🇨🇳", priceOriginal, priceRub);
            platform = "GooFish";
        }

        String age = String.format("⏳ %s", p.getAgeDisplay());

        // Показываем платформу вместо города
        String platformStr = String.format("\n📍 %s", platform);

        return String.format("%s\n\n%s\n%s%s", titleLink, priceStr, age, platformStr);
    }

    private String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;")
                .replace("\n", "<br/>");
    }

    public boolean stopUserParser(long userId) {
        UserSession session = userSessions.get(userId);
        if (session != null) {
            session.setRunning(false);
            userSessions.remove(userId);
            return true;
        }
        return false;
    }

    public boolean pauseUserParser(long userId) {
        UserSession session = userSessions.get(userId);
        if (session != null && session.isRunning()) {
            session.setPaused(true);
            return true;
        }
        return false;
    }

    public boolean resumeUserParser(long userId) {
        UserSession session = userSessions.get(userId);
        if (session != null && session.isPaused()) {
            session.setPaused(false);
            return true;
        }
        return false;
    }

    public Map<String, Object> getUserStatus(long userId) {
        UserSession session = userSessions.get(userId);
        return session != null ? session.getDetailedStatus() : null;
    }

    public Map<String, Object> getGlobalStatistics() {
        Map<String, Object> stats = new HashMap<>();
        stats.put("totalUsers", userSessions.size());
        stats.put("totalProductsFound", totalProductsFound);
        stats.put("totalRequestsMade", totalRequestsMade);
        stats.put("uptime", System.currentTimeMillis() - startTime.getTime());
        stats.put("activeThreads", threadPool.getActiveCount());
        stats.put("poolSize", threadPool.getPoolSize());
        return stats;
    }

    public List<Long> getActiveUsers() {
        return new ArrayList<>(userSessions.keySet());
    }

    public boolean isUserParserRunning(long userId) {
        UserSession session = userSessions.get(userId);
        return session != null && session.isRunning();
    }

    public void shutdown() {
        for (long userId : new ArrayList<>(userSessions.keySet())) {
            stopUserParser(userId);
        }

        threadPool.shutdown();
        scheduler.shutdown();

        try {
            if (!threadPool.awaitTermination(30, TimeUnit.SECONDS)) {
                threadPool.shutdownNow();
            }
            if (!scheduler.awaitTermination(10, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            threadPool.shutdownNow();
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}