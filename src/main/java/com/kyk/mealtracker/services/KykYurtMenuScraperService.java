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
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class KykYurtMenuScraperService {

    private static final Logger logger = LoggerFactory.getLogger(KykYurtMenuScraperService.class);
    private static final String BASE_URL = "https://www.kykyurtmenu.com";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final Locale TR_LOCALE = Locale.forLanguageTag("tr-TR");
    private static final ZoneId TURKEY_ZONE = ZoneId.of("Europe/Istanbul");

    // Next.js RSC script içindeki \"item\":{...} nesnesini yakalar (null alanlara ve alan sırasına dayanıklı)
    private static final Pattern NEXT_ITEM_OBJ_PATTERN = Pattern.compile("\\\\\"item\\\\\":(\\{[^}]+\\})");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * Belirtilen şehir ve ay için kahvaltı ve akşam yemeklerini çeker.
     * 1) Önce /arsiv/{ay}-{yil} sayfasını dener (geçmiş aylarda tek sayfada tüm ayı döner).
     * 2) Güncel ayda /arsiv/ sayfası 404 döndüğü için doğrudan tekil gün sayfalarını (?date=YYYY-MM-DD)
     *    HTTP/2 keep-alive üzerinden tarar ve yayınlanmamış günlere ulaştığında (ardışık 3 boş gün) erken durur.
     */
    public List<Meal> scrapeMonthlyMenu(int cityId, YearMonth yearMonth) {
        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId)
                .orElseThrow(() -> new IllegalArgumentException("Geçersiz plaka kodu: " + cityId));

        String monthSlug = getTurkishMonthSlug(yearMonth.getMonthValue());
        String archiveUrl = String.format("%s/%s/arsiv/%s-%d", BASE_URL, cityInfo.slug(), monthSlug, yearMonth.getYear());

        List<Meal> meals = new ArrayList<>();
        logger.info("[kykyurtmenu.com] Aylık menü çekiliyor: Şehir={}, URL={}", cityInfo.name(), archiveUrl);

        try {
            HttpResponse<String> resp = sendBrowserGet(archiveUrl);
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
            } else {
                logger.info("[kykyurtmenu.com] Arşiv sayfası henüz açık değil (HTTP {}), güncel ay gün taramasına geçiliyor: {}",
                        resp.statusCode(), cityInfo.name());
            }
        } catch (Exception e) {
            logger.warn("[kykyurtmenu.com] Arşiv sayfası okunamadı ({}): {}", archiveUrl, e.getMessage());
        }

        // Güncel ayda /arsiv/ 404 döndüğü için yayınlanmış günleri tekil detay uçlarından tarar
        scrapePublishedDaysInMonth(cityInfo, yearMonth, meals);
        return meals;
    }

    /**
     * Güncel ay içerisinde yayınlanmış günleri HTTP/2 üzerinden hızlıca tarar.
     * Sitede veri olmayan günler ayın 1'ine fallback yaptığı için tarih doğrulamasıyla anında tespit edilir;
     * ardışık 3 gün veri yoksa kalan günler için gereksiz istek atılmaz.
     */
    private void scrapePublishedDaysInMonth(CityHelper.CityInfo cityInfo, YearMonth yearMonth, List<Meal> targetList) {
        LocalDate today = LocalDate.now(TURKEY_ZONE);
        LocalDate startDate = yearMonth.atDay(1);

        // Eğer içinde bulunduğumuz aydaysak ve ayın ortasındaysak dün'den itibaren ay sonuna kadar tara
        // (Geçmiş tekil günler kullanıcı ◀️ tuşuna bastığında ensureMealsForDateAndCity ile anında çekilir)
        if (yearMonth.equals(YearMonth.from(today)) && today.getDayOfMonth() > 2) {
            startDate = today.minusDays(1);
        }

        LocalDate endDate = yearMonth.atEndOfMonth();
        int consecutiveEmptyDays = 0;

        for (LocalDate d = startDate; !d.isAfter(endDate); d = d.plusDays(1)) {
            Meal bf = scrapeSingleDayMeal(cityInfo.plateCode(), d, 0);
            Meal dn = scrapeSingleDayMeal(cityInfo.plateCode(), d, 1);

            boolean foundAny = false;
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

        logger.info("[kykyurtmenu.com] Günlük tarama tamamlandı: {} için {} öğün çekildi.", cityInfo.name(), targetList.size());
    }

    /**
     * Belirtilen gün ve öğün için detay sayfasından TAM (kesilmemiş, "/" alternatifli ve gerçek kalorili) menüyü çeker.
     */
    public Meal scrapeSingleDayMeal(int cityId, LocalDate date, int mealType) {
        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId).orElse(null);
        if (cityInfo == null || date == null) return null;

        String mealSlug = mealType == 0 ? "kahvalti" : "aksam";
        String url = String.format("%s/%s/%s?date=%s", BASE_URL, cityInfo.slug(), mealSlug, date);

        try {
            HttpResponse<String> resp = sendBrowserGet(url);
            if (resp.statusCode() != 200 || resp.body() == null) {
                logger.warn("[kykyurtmenu.com] HTTP {} döndü: {}", resp.statusCode(), url);
                return null;
            }
            return parseMealFromNextJsScript(resp.body(), date, mealType, cityId);
        } catch (Exception e) {
            logger.warn("[kykyurtmenu.com] Tekil gün detay çekilemedi ({}): {}", url, e.getMessage());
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
