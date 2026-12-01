package com.kyk.mealtracker.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kyk.mealtracker.entity.Meal;
import com.kyk.mealtracker.util.CalorieHelper;
import com.kyk.mealtracker.util.CityHelper;
import com.kyk.mealtracker.util.MealValidator;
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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * raw.githubusercontent.com üzerinden sunulan açık KYK menü JSON verilerini (kyk_menus.json & kyk_today.json)
 * 4. yedek kaynak olarak okuyan servis. Veri merkezi / VPS IP engellerinden (Cloudflare 403 vb.) etkilenmez.
 */
@Service
public class KykGitHubApiScraperService {

    private static final Logger logger = LoggerFactory.getLogger(KykGitHubApiScraperService.class);
    private static final String ARCHIVE_JSON_URL = "https://raw.githubusercontent.com/BeratOrkun/kyk-yemek-api/main/data/kyk_menus.json";
    private static final String TODAY_JSON_URL = "https://raw.githubusercontent.com/BeratOrkun/kyk-yemek-api/main/data/kyk_today.json";
    private static final Locale TR_LOCALE = Locale.forLanguageTag("tr-TR");
    private static final long CACHE_TTL_MS = 15 * 60 * 1000L; // 15 dakika bellek önbelleği

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    private volatile JsonNode cachedArchiveRoot;
    private volatile long cachedArchiveTime = 0L;

    private volatile JsonNode cachedTodayRoot;
    private volatile long cachedTodayTime = 0L;

    public List<Meal> scrapeMonthlyMenu(int cityId, YearMonth yearMonth) {
        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId).orElse(null);
        if (cityInfo == null || yearMonth == null) return List.of();

        List<Meal> result = new ArrayList<>();
        JsonNode archiveRoot = getArchiveJson();
        if (archiveRoot != null && archiveRoot.has("by_date")) {
            JsonNode byDate = archiveRoot.get("by_date");
            LocalDate start = yearMonth.atDay(1);
            LocalDate end = yearMonth.atEndOfMonth();

            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                JsonNode cityNode = byDate.path(d.toString()).get(cityInfo.slug());
                if (cityNode != null && !cityNode.isNull()) {
                    extractMealsFromCityNode(cityNode, d, cityId, result);
                }
            }
        }

        if (!result.isEmpty()) {
            logger.info("[kyk-github-json] {} ({}) için {} yedek öğün bulundu.", cityInfo.name(), yearMonth, result.size());
        }
        return result;
    }

    public List<Meal> scrapeDayMeals(int cityId, LocalDate date) {
        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId).orElse(null);
        if (cityInfo == null || date == null) return List.of();

        List<Meal> result = new ArrayList<>();
        String dateStr = date.toString();

        // 1. Önce güncel günlük JSON'a bak
        JsonNode todayRoot = getTodayJson();
        if (todayRoot != null && dateStr.equals(todayRoot.path("date").asText())) {
            JsonNode cityNode = todayRoot.path("menus").get(cityInfo.slug());
            if (cityNode != null && !cityNode.isNull()) {
                extractMealsFromCityNode(cityNode, date, cityId, result);
            }
        }

        // 2. Bulunamadıysa aylık arşiv JSON'una bak
        if (result.isEmpty()) {
            JsonNode archiveRoot = getArchiveJson();
            if (archiveRoot != null) {
                JsonNode cityNode = archiveRoot.path("by_date").path(dateStr).get(cityInfo.slug());
                if (cityNode != null && !cityNode.isNull()) {
                    extractMealsFromCityNode(cityNode, date, cityId, result);
                }
            }
        }

        return result;
    }

    private void extractMealsFromCityNode(JsonNode cityNode, LocalDate date, int cityId, List<Meal> target) {
        Meal bf = parseMealNode(cityNode.get("breakfast"), date, 0, cityId);
        if (MealValidator.isValidMeal(bf)) {
            target.add(bf);
        }
        Meal dn = parseMealNode(cityNode.get("dinner"), date, 1, cityId);
        if (MealValidator.isValidMeal(dn)) {
            target.add(dn);
        }
    }

    private Meal parseMealNode(JsonNode mealNode, LocalDate date, int mealType, int cityId) {
        if (mealNode == null || mealNode.isNull()) return null;
        JsonNode itemsArr = mealNode.get("items");
        if (itemsArr == null || !itemsArr.isArray() || itemsArr.isEmpty()) return null;

        List<String> cleaned = cleanRawItems(itemsArr);
        if (cleaned.isEmpty()) return null;

        List<String> courses = groupIntoFourCourses(cleaned, mealType);
        if (courses.isEmpty()) return null;

        String first = courses.size() > 0 ? courses.get(0) : null;
        String second = courses.size() > 1 ? courses.get(1) : null;
        String third = courses.size() > 2 ? courses.get(2) : null;
        String fourth = courses.size() > 3 ? courses.get(3) : null;

        int c1 = CalorieHelper.getOrEstimateCalories(first, null);
        int c2 = CalorieHelper.getOrEstimateCalories(second, null);
        int c3 = CalorieHelper.getOrEstimateCalories(third, null);
        int c4 = CalorieHelper.getOrEstimateCalories(fourth, null);
        int sumCal = c1 + c2 + c3 + c4;

        int jsonCal = mealNode.path("calories").asInt(0);
        int finalTotal = sumCal > 0 ? sumCal : jsonCal;

        return Meal.builder()
                .date(date)
                .mealType(mealType)
                .cityId(cityId)
                .first(first).firstCalories(c1 > 0 ? String.valueOf(c1) : null)
                .second(second).secondCalories(c2 > 0 ? String.valueOf(c2) : null)
                .third(third).thirdCalories(c3 > 0 ? String.valueOf(c3) : null)
                .fourth(fourth).fourthCalories(c4 > 0 ? String.valueOf(c4) : null)
                .totalCalories(String.valueOf(finalTotal))
                .build();
    }

    private List<String> cleanRawItems(JsonNode itemsArr) {
        List<String> raw = new ArrayList<>();
        for (JsonNode n : itemsArr) {
            if (n == null || n.isNull()) continue;
            String s = n.asText().replaceAll("\\s+", " ").trim();
            if (!s.isEmpty()) raw.add(s);
        }

        // "Siyah" + "Yeşil Zeytin" bölünmesini birleştir
        List<String> mergedOlives = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            String cur = raw.get(i);
            String next = (i + 1 < raw.size()) ? raw.get(i + 1) : "";
            if ((cur.equalsIgnoreCase("siyah") || cur.equalsIgnoreCase("yeşil"))
                    && next.toLowerCase(TR_LOCALE).contains("zeytin")) {
                mergedOlives.add(cur + " / " + next);
                i++;
            } else {
                mergedOlives.add(cur);
            }
        }

        Set<String> seenLower = new LinkedHashSet<>();
        List<String> filtered = new ArrayList<>();

        for (String item : mergedOlives) {
            String lower = item.toLowerCase(TR_LOCALE);
            if (item.startsWith("+") || item.startsWith("(")) continue;
            if (lower.equals("500 ml su") || lower.equals("200 ml bardak su") || lower.equals("su")
                    || lower.equals("çeyrek ekmek") || lower.equals("ekmek")
                    || lower.contains("al götür") || lower.contains("menü bulunamadı")
                    || lower.contains("henüz menü") || lower.equals("🍽️")) {
                continue;
            }

            // Eğer başka bir öğe "Tavuk Sote +Küp Patates" ise tek başına tekrar eden "Tavuk Sote" parçasını atla
            boolean isSubstringOfCompound = false;
            for (String other : mergedOlives) {
                if (!other.equals(item) && (other.startsWith(item + " +") || other.startsWith(item + " ("))) {
                    isSubstringOfCompound = true;
                    break;
                }
            }
            if (isSubstringOfCompound) continue;

            if (seenLower.add(lower)) {
                filtered.add(KykYurtMenuScraperService.fixTruncatedDishName(item));
            }
        }
        return filtered;
    }

    private List<String> groupIntoFourCourses(List<String> items, int mealType) {
        if (items.size() <= 4) return items;

        List<String> courses = new ArrayList<>();
        if (mealType == 1) {
            // Akşam yemeğinde çorbaları 1. kapta birleştir
            List<String> soups = new ArrayList<>();
            List<String> rest = new ArrayList<>();
            for (String it : items) {
                if (it.toLowerCase(TR_LOCALE).contains("çorba")) {
                    soups.add(it);
                } else {
                    rest.add(it);
                }
            }
            if (!soups.isEmpty()) {
                courses.add(String.join(" / ", soups));
            }
            // Kalanları toplam 4 kap olacak şekilde dağıt
            int slotsLeft = 4 - courses.size();
            if (rest.size() <= slotsLeft) {
                courses.addAll(rest);
            } else if (slotsLeft == 3 && rest.size() >= 4) {
                // Genelde son 2 öğe yardımcı yemek (pilav/makarna) ve salata/tatlıdır; baştakiler alternatif ana yemeklerdir
                int mainCount = rest.size() - 2;
                courses.add(String.join(" / ", rest.subList(0, mainCount)));
                courses.add(rest.get(rest.size() - 2));
                courses.add(rest.get(rest.size() - 1));
            } else {
                for (int i = 0; i < slotsLeft - 1; i++) {
                    courses.add(rest.get(i));
                }
                courses.add(String.join(" / ", rest.subList(slotsLeft - 1, rest.size())));
            }
        } else {
            // Kahvaltıda ilk 3 öğeyi koru, kalanları 4. satırda birleştir
            courses.add(items.get(0));
            courses.add(items.get(1));
            courses.add(items.get(2));
            courses.add(String.join(" & ", items.subList(3, items.size())));
        }
        return courses;
    }

    private JsonNode getTodayJson() {
        long now = System.currentTimeMillis();
        if (cachedTodayRoot != null && (now - cachedTodayTime) < CACHE_TTL_MS) {
            return cachedTodayRoot;
        }
        JsonNode fetched = fetchJson(TODAY_JSON_URL);
        if (fetched != null) {
            cachedTodayRoot = fetched;
            cachedTodayTime = now;
        }
        return cachedTodayRoot;
    }

    private JsonNode getArchiveJson() {
        long now = System.currentTimeMillis();
        if (cachedArchiveRoot != null && (now - cachedArchiveTime) < CACHE_TTL_MS) {
            return cachedArchiveRoot;
        }
        JsonNode fetched = fetchJson(ARCHIVE_JSON_URL);
        if (fetched != null) {
            cachedArchiveRoot = fetched;
            cachedArchiveTime = now;
        }
        return cachedArchiveRoot;
    }

    public void clearCache() {
        cachedTodayTime = 0L;
        cachedArchiveTime = 0L;
    }

    private JsonNode fetchJson(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null) {
                return objectMapper.readTree(resp.body());
            }
        } catch (Exception e) {
            logger.warn("[kyk-github-json] JSON çekilemedi ({}): {}", url, e.getMessage());
        }
        return null;
    }
}
