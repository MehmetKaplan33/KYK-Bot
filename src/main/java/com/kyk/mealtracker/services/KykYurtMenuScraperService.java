package com.kyk.mealtracker.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kyk.mealtracker.entity.Meal;
import com.kyk.mealtracker.util.CalorieHelper;
import com.kyk.mealtracker.util.CityHelper;
import com.kyk.mealtracker.util.MealValidator;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class KykYurtMenuScraperService {

    private static final Logger logger = LoggerFactory.getLogger(KykYurtMenuScraperService.class);
    private static final String BASE_URL = "https://www.kykyurtmenu.com";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final Locale TR_LOCALE = Locale.forLanguageTag("tr-TR");
    private static final ZoneId TURKEY_ZONE = ZoneId.of("Europe/Istanbul");
    private static final long CIRCUIT_COOLDOWN_MS = 30 * 60 * 1000L; // 30 dk devre kesici soğuma süresi

    // Next.js RSC script içindeki \"item\":{...} nesnesini yakalar (null alanlara ve alan sırasına dayanıklı)
    private static final Pattern NEXT_ITEM_OBJ_PATTERN = Pattern.compile("\\\\\"item\\\\\":(\\{[^}]+\\})");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    // Sunucu IP'si 403/429 engeli alırsa diğer kaynakları geciktirmemek için devre kesici
    private final AtomicInteger consecutiveBlocks = new AtomicInteger(0);
    private volatile long circuitOpenUntilMs = 0L;

    public boolean isCircuitOpen() {
        return System.currentTimeMillis() < circuitOpenUntilMs;
    }

    private void recordHttpStatus(int status) {
        if (status == 403 || status == 429 || status == 503) {
            int count = consecutiveBlocks.incrementAndGet();
            if (count >= 2 && !isCircuitOpen()) {
                circuitOpenUntilMs = System.currentTimeMillis() + CIRCUIT_COOLDOWN_MS;
                logger.info("[kykyurtmenu.com] Erişim engeli algılandı (HTTP {}) — devre kesici 30 dk aktif edildi, diğer açık kaynaklarla kesintisiz devam ediliyor.", status);
            }
        } else if (status == 200) {
            consecutiveBlocks.set(0);
            circuitOpenUntilMs = 0L;
        }
    }

    public List<Meal> scrapeMonthlyMenu(int cityId, YearMonth yearMonth) {
        return scrapeMonthlyMenu(cityId, yearMonth, Collections.emptySet());
    }

    /**
     * Belirtilen şehir ve ay için kahvaltı ve akşam yemeklerini çeker.
     * Eğer devre kesici açıksa 0 ms'de döner; erişilebiliyorsa halihazırda dolu olan öğünleri atlayarak sadece eksikleri tamamlar.
     */
    public List<Meal> scrapeMonthlyMenu(int cityId, YearMonth yearMonth, Set<String> alreadyFilledKeys) {
        if (isCircuitOpen()) {
            return List.of();
        }

        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId)
                .orElseThrow(() -> new IllegalArgumentException("Geçersiz plaka kodu: " + cityId));

        String monthSlug = getTurkishMonthSlug(yearMonth.getMonthValue());
        String archiveUrl = String.format("%s/%s/arsiv/%s-%d", BASE_URL, cityInfo.slug(), monthSlug, yearMonth.getYear());

        List<Meal> meals = new ArrayList<>();

        try {
            HttpResponse<String> resp = sendBrowserGet(archiveUrl);
            recordHttpStatus(resp.statusCode());
            if (isCircuitOpen() || resp.statusCode() == 403) {
                // İlk 403'te bir kez daha tekil sayfayı yoklayıp yine 403 alırsa devre kesiciyi anında açar
                scrapeSingleDayMeal(cityId, LocalDate.now(TURKEY_ZONE), 1);
                return meals;
            }

            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().contains("NEXT_HTTP_ERROR_FALLBACK;404")) {
                Document doc = Jsoup.parse(resp.body(), archiveUrl);
                Elements dateLinks = doc.select("a[href*=?date=]");

                for (Element dateLink : dateLinks) {
                    String href = dateLink.attr("href");
                    LocalDate date = parseDateFromHref(href);
                    if (date == null || !YearMonth.from(date).equals(yearMonth)) continue;

                    Element dayCard = findParentCard(dateLink);
                    if (dayCard == null) continue;

                    Element breakfastBlock = findMealSection(dayCard, "Kahvaltı");
                    if (breakfastBlock != null) {
                        Meal breakfast = parseMealBlock(breakfastBlock, date, 0, cityId);
                        if (MealValidator.isValidMeal(breakfast)) meals.add(breakfast);
                    }

                    Element dinnerBlock = findMealSection(dayCard, "Akşam");
                    if (dinnerBlock != null) {
                        Meal dinner = parseMealBlock(dinnerBlock, date, 1, cityId);
                        if (MealValidator.isValidMeal(dinner)) meals.add(dinner);
                    }
                }
                if (!meals.isEmpty()) {
                    logger.info("[kykyurtmenu.com] Arşivden çekilen toplam öğün: {} (Şehir: {})", meals.size(), cityInfo.name());
                    return meals;
                }
            }
        } catch (Exception e) {
            logger.warn("[kykyurtmenu.com] Arşiv sayfası okunamadı ({}): {}", archiveUrl, e.getMessage());
        }

        if (!isCircuitOpen()) {
            scrapePublishedDaysInMonth(cityInfo, yearMonth, alreadyFilledKeys, meals);
        }
        return meals;
    }

    private void scrapePublishedDaysInMonth(CityHelper.CityInfo cityInfo, YearMonth yearMonth,
                                            Set<String> alreadyFilledKeys, List<Meal> targetList) {
        LocalDate today = LocalDate.now(TURKEY_ZONE);
        LocalDate startDate = yearMonth.atDay(1);

        if (yearMonth.equals(YearMonth.from(today)) && today.getDayOfMonth() > 2) {
            startDate = today.minusDays(1);
        }

        LocalDate endDate = yearMonth.atEndOfMonth();
        int consecutiveEmptyDays = 0;

        for (LocalDate d = startDate; !d.isAfter(endDate); d = d.plusDays(1)) {
            if (isCircuitOpen()) break;

            boolean hasBfAlready = alreadyFilledKeys != null && alreadyFilledKeys.contains(d + ":0");
            boolean hasDnAlready = alreadyFilledKeys != null && alreadyFilledKeys.contains(d + ":1");
            if (hasBfAlready && hasDnAlready) {
                consecutiveEmptyDays = 0;
                continue; // Diğer kaynaklardan bu günün iki öğünü de doluysa boşa HTTP isteği atma
            }

            Meal bf = hasBfAlready ? null : scrapeSingleDayMeal(cityInfo.plateCode(), d, 0);
            if (isCircuitOpen()) break;
            Meal dn = hasDnAlready ? null : scrapeSingleDayMeal(cityInfo.plateCode(), d, 1);

            boolean foundAny = hasBfAlready || hasDnAlready;
            if (MealValidator.isValidMeal(bf)) {
                targetList.add(bf);
                foundAny = true;
            }
            if (MealValidator.isValidMeal(dn)) {
                targetList.add(dn);
                foundAny = true;
            }

            if (foundAny) {
                consecutiveEmptyDays = 0;
            } else {
                consecutiveEmptyDays++;
                if (consecutiveEmptyDays >= 3) {
                    break;
                }
            }

            try {
                Thread.sleep(80);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        if (!targetList.isEmpty()) {
            logger.info("[kykyurtmenu.com] Günlük tarama tamamlandı: {} için {} öğün çekildi.", cityInfo.name(), targetList.size());
        }
    }

    public Meal scrapeSingleDayMeal(int cityId, LocalDate date, int mealType) {
        if (isCircuitOpen()) return null;
        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId).orElse(null);
        if (cityInfo == null || date == null) return null;

        String mealSlug = mealType == 0 ? "kahvalti" : "aksam";
        String url = String.format("%s/%s/%s?date=%s", BASE_URL, cityInfo.slug(), mealSlug, date);

        try {
            HttpResponse<String> resp = sendBrowserGet(url);
            recordHttpStatus(resp.statusCode());
            if (resp.statusCode() != 200 || resp.body() == null) {
                return null;
            }
            return parseMealFromNextJsScript(resp.body(), date, mealType, cityId);
        } catch (Exception e) {
            logger.debug("[kykyurtmenu.com] Tekil gün detay çekilemedi ({}): {}", url, e.getMessage());
            return null;
        }
    }

    private HttpResponse<String> sendBrowserGet(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                .header("Accept-Language", "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7")
                .header("Cache-Control", "no-cache")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .header("Upgrade-Insecure-Requests", "1")
                .GET()
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Next.js RSC payload içindeki \"item\":{...} nesnesini Jackson ile güvenli şekilde ayrıştırır.
     */
    Meal parseMealFromNextJsScript(String html, LocalDate expectedDate, int mealType, int cityId) {
        if (html == null || html.isEmpty()) return null;

        Matcher m = NEXT_ITEM_OBJ_PATTERN.matcher(html);
        while (m.find()) {
            try {
                String rawEscapedObj = m.group(1);
                String jsonObjStr = rawEscapedObj
                        .replace("\\\"", "\"")
                        .replace("\\\\/", "/")
                        .replace("\\/", "/");

                JsonNode node = objectMapper.readTree(jsonObjStr);
                String dateText = node.path("date").asText(null);
                if (dateText == null || dateText.isBlank()) continue;

                LocalDate parsedDate = LocalDate.parse(dateText.trim());
                int parsedMealType = node.path("mealType").asInt(-1);

                // Sitede o gün veri yoksa ayın ilk gününe (örn: 2026-12-01) fallback yapıyor; tarih eşleşmiyorsa reddet!
                if (expectedDate != null && !parsedDate.equals(expectedDate)) {
                    continue;
                }
                if (parsedMealType != mealType) {
                    continue;
                }

                String f = fixTruncatedDishName(textOrNull(node, "first"));
                String fc = textOrNull(node, "firstCalories");
                String s = fixTruncatedDishName(textOrNull(node, "second"));
                String sc = textOrNull(node, "secondCalories");
                String t = fixTruncatedDishName(textOrNull(node, "third"));
                String tc = textOrNull(node, "thirdCalories");
                String fo = fixTruncatedDishName(textOrNull(node, "fourth"));
                String foc = textOrNull(node, "fourthCalories");

                JsonNode totalNode = node.get("totalCalories");
                String totalCal = (totalNode != null && !totalNode.isNull()) ? totalNode.asText() : null;

                Meal built = Meal.builder()
                        .date(parsedDate)
                        .mealType(mealType)
                        .cityId(cityId)
                        .first(f).firstCalories(fc)
                        .second(s).secondCalories(sc)
                        .third(t).thirdCalories(tc)
                        .fourth(fo).fourthCalories(foc)
                        .totalCalories(totalCal)
                        .build();

                if (MealValidator.isValidMeal(built)) {
                    return built;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) return null;
        String s = v.asText().trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * Arşiv sayfasında "/" karakterinden bölündüğü için tek kelimede yarım kalan yemek isimlerini tamamlar.
     */
    public static String fixTruncatedDishName(String name) {
        if (name == null || name.isBlank()) return name;
        String trimmed = name.trim();
        String lower = trimmed.toLowerCase(TR_LOCALE);

        return switch (lower) {
            case "meyveli" -> "Meyveli / Çikolatalı Yaş Pasta";
            case "çikolatalı" -> "Çikolatalı / Meyveli Yaş Pasta";
            case "zeytinli" -> "Zeytinli / Peynirli Açma";
            case "peynirli" -> "Peynirli / Ispanaklı Börek";
            case "kaşarlı" -> "Kaşarlı / Peynirli Börek";
            case "patatesli" -> "Patatesli / Peynirli Börek";
            case "ıspanaklı" -> "Ispanaklı / Peynirli Börek";
            case "kıymalı" -> "Kıymalı / Peynirli Börek";
            default -> trimmed;
        };
    }

    private Element findParentCard(Element element) {
        Element curr = element;
        for (int i = 0; i < 6; i++) {
            if (curr.parent() == null) break;
            curr = curr.parent();
            if (curr.select("ul").size() >= 1 || curr.text().contains("Kahvaltı") || curr.text().contains("Akşam")) {
                return curr;
            }
        }
        return element.parent();
    }

    private Element findMealSection(Element card, String keyword) {
        for (Element div : card.select("div")) {
            Element p = div.selectFirst("> p");
            if (p != null && p.text().toLowerCase(TR_LOCALE).contains(keyword.toLowerCase(TR_LOCALE))) {
                return div;
            }
        }
        return null;
    }

    private Meal parseMealBlock(Element section, LocalDate date, int mealType, int cityId) {
        Elements listItems = section.select("ul li");
        List<String> items = new ArrayList<>();

        for (Element li : listItems) {
            String text = li.text().trim();
            if (!text.isEmpty() && !text.equalsIgnoreCase("Veri yok")) {
                items.add(fixTruncatedDishName(text));
            }
        }

        if (items.isEmpty()) return null;

        Meal meal = Meal.builder()
                .date(date)
                .mealType(mealType)
                .cityId(cityId)
                .first(items.size() > 0 ? items.get(0) : null)
                .second(items.size() > 1 ? items.get(1) : null)
                .third(items.size() > 2 ? items.get(2) : null)
                .fourth(items.size() > 3 ? items.get(3) : null)
                .build();

        int c1 = CalorieHelper.getOrEstimateCalories(meal.getFirst(), null);
        int c2 = CalorieHelper.getOrEstimateCalories(meal.getSecond(), null);
        int c3 = CalorieHelper.getOrEstimateCalories(meal.getThird(), null);
        int c4 = CalorieHelper.getOrEstimateCalories(meal.getFourth(), null);

        meal.setFirstCalories(c1 > 0 ? String.valueOf(c1) : null);
        meal.setSecondCalories(c2 > 0 ? String.valueOf(c2) : null);
        meal.setThirdCalories(c3 > 0 ? String.valueOf(c3) : null);
        meal.setFourthCalories(c4 > 0 ? String.valueOf(c4) : null);
        meal.setTotalCalories(String.valueOf(c1 + c2 + c3 + c4));

        return meal;
    }

    private LocalDate parseDateFromHref(String href) {
        try {
            int idx = href.indexOf("date=");
            if (idx != -1) {
                String dateStr = href.substring(idx + 5);
                if (dateStr.contains("&")) {
                    dateStr = dateStr.substring(0, dateStr.indexOf("&"));
                }
                return LocalDate.parse(dateStr.trim());
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String getTurkishMonthSlug(int month) {
        return switch (month) {
            case 1 -> "ocak";
            case 2 -> "subat";
            case 3 -> "mart";
            case 4 -> "nisan";
            case 5 -> "mayis";
            case 6 -> "haziran";
            case 7 -> "temmuz";
            case 8 -> "agustos";
            case 9 -> "eylul";
            case 10 -> "ekim";
            case 11 -> "kasim";
            case 12 -> "aralik";
            default -> "ocak";
        };
    }
}
