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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Açık kaynaklı Kepçe (https://kepce.org) REST API istemcisi.
 * Önce /api/v1/public/cities ucundan hangi ilde hangi tarihe kadar onaylı menü olduğunu önbelleğe alır;
 * böylece menüsü henüz yayınlanmamış iller için sıfır gereksiz HTTP isteği harcar.
 */
@Service
public class KepceApiScraperService {

    private static final Logger logger = LoggerFactory.getLogger(KepceApiScraperService.class);
    private static final String BASE_URL = "https://kepce.org";
    private static final Locale TR_LOCALE = Locale.forLanguageTag("tr-TR");
    private static final long CITIES_CACHE_TTL_MS = 30 * 60 * 1000L; // 30 dakika

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    private final Map<String, LocalDate> latestMenuDateBySlug = new ConcurrentHashMap<>();
    private volatile long citiesCacheLoadedAt = 0L;

    public List<Meal> scrapeDayMeals(int cityId, LocalDate date) {
        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId).orElse(null);
        if (cityInfo == null || date == null) return List.of();

        // Ön filtre: Kepçe'de bu şehir için bu tarihte onaylı veri var mı?
        if (!mayHaveMenuForDate(cityInfo.slug(), date)) {
            return List.of();
        }

        String url = String.format("%s/api/v1/menus?city=%s&date=%s",
                BASE_URL,
                URLEncoder.encode(cityInfo.slug(), StandardCharsets.UTF_8),
                date);

        List<Meal> meals = new ArrayList<>();
        try {
            HttpResponse<String> resp = sendGet(url);
            if (resp.statusCode() != 200 || resp.body() == null) return meals;

            JsonNode arr = objectMapper.readTree(resp.body());
            if (arr == null || !arr.isArray()) return meals;

            for (JsonNode menuNode : arr) {
                String status = menuNode.path("status").asText("");
                if (!status.isEmpty() && !status.equalsIgnoreCase("approved")) continue;

                String mealTypeStr = menuNode.path("meal_type").asText("");
                int mealType;
                if ("breakfast".equalsIgnoreCase(mealTypeStr)) {
                    mealType = 0;
                } else if ("dinner".equalsIgnoreCase(mealTypeStr)) {
                    mealType = 1;
                } else {
                    continue;
                }

                Meal parsed = parseKepceMenuNode(menuNode, date, mealType, cityId);
                if (MealValidator.isValidMeal(parsed)) {
                    meals.add(parsed);
                }
            }

            if (!meals.isEmpty()) {
                logger.info("[kepce.org] {} ({}) için {} öğün alındı.", cityInfo.name(), date, meals.size());
            }
        } catch (Exception e) {
            logger.warn("[kepce.org] Günlük menü çekilemedi ({} - {}): {}", cityInfo.name(), date, e.getMessage());
        }
        return meals;
    }

    private Meal parseKepceMenuNode(JsonNode menuNode, LocalDate date, int mealType, int cityId) {
        JsonNode itemsArr = menuNode.get("items");
        if (itemsArr == null || !itemsArr.isArray() || itemsArr.isEmpty()) return null;

        // order_index bazında grupla (ana yemek önde, is_alternative=true olanlar arkada)
        TreeMap<Integer, List<String>> primaryByOrder = new TreeMap<>();
        TreeMap<Integer, List<String>> altByOrder = new TreeMap<>();
        TreeMap<Integer, List<Integer>> calsByOrder = new TreeMap<>();

        for (JsonNode item : itemsArr) {
            String name = item.path("name").asText("").trim();
            String category = item.path("category").asText("").toUpperCase(TR_LOCALE);
            if (name.isEmpty() || isWaterOrBread(name, category)) continue;

            int orderIdx = item.path("order_index").asInt(0);
            boolean isAlt = item.path("is_alternative").asBoolean(false);

            if (isAlt) {
                altByOrder.computeIfAbsent(orderIdx, k -> new ArrayList<>()).add(name);
            } else {
                primaryByOrder.computeIfAbsent(orderIdx, k -> new ArrayList<>()).add(name);
            }

            int cal = item.path("calories").asInt(0);
            if (cal <= 0 && item.has("master_data")) {
                cal = item.path("master_data").path("estimated_calories").asInt(0);
            }
            if (cal > 0) {
                calsByOrder.computeIfAbsent(orderIdx, k -> new ArrayList<>()).add(cal);
            }
        }

        LinkedHashSet<Integer> allOrders = new LinkedHashSet<>(primaryByOrder.keySet());
        allOrders.addAll(altByOrder.keySet());
        if (allOrders.isEmpty()) return null;

        List<String> courses = new ArrayList<>();
        List<String> courseCals = new ArrayList<>();

        for (Integer ord : allOrders) {
            LinkedHashSet<String> names = new LinkedHashSet<>();
            if (primaryByOrder.containsKey(ord)) names.addAll(primaryByOrder.get(ord));
            if (altByOrder.containsKey(ord)) names.addAll(altByOrder.get(ord));
            if (names.isEmpty()) continue;

            courses.add(String.join(" / ", names));

            List<Integer> cList = calsByOrder.get(ord);
            if (cList != null && !cList.isEmpty()) {
                courseCals.add(String.join(" / ", cList.stream().map(String::valueOf).toList()));
            } else {
                courseCals.add(null);
            }
        }

        if (courses.isEmpty()) return null;

        // Eğer 4'ten fazla sıra varsa (örn. kahvaltıda zeytin 5. sıra), 4. sırada birleştir
        String first = courses.size() > 0 ? courses.get(0) : null;
        String second = courses.size() > 1 ? courses.get(1) : null;
        String third = courses.size() > 2 ? courses.get(2) : null;
        String fourth = null;
        if (courses.size() == 4) {
            fourth = courses.get(3);
        } else if (courses.size() > 4) {
            fourth = String.join(" & ", courses.subList(3, courses.size()));
        }

        String fc = courseCals.size() > 0 && courseCals.get(0) != null ? courseCals.get(0)
                : strOrNull(CalorieHelper.getOrEstimateCalories(first, null));
        String sc = courseCals.size() > 1 && courseCals.get(1) != null ? courseCals.get(1)
                : strOrNull(CalorieHelper.getOrEstimateCalories(second, null));
        String tc = courseCals.size() > 2 && courseCals.get(2) != null ? courseCals.get(2)
                : strOrNull(CalorieHelper.getOrEstimateCalories(third, null));
        String foc = courseCals.size() > 3 && courseCals.get(3) != null ? courseCals.get(3)
                : strOrNull(CalorieHelper.getOrEstimateCalories(fourth, null));

        int sumCal = CalorieHelper.getOrEstimateCalories(first, fc)
                + CalorieHelper.getOrEstimateCalories(second, sc)
                + CalorieHelper.getOrEstimateCalories(third, tc)
                + CalorieHelper.getOrEstimateCalories(fourth, foc);

        int calcCal = menuNode.path("calculated_calories").asInt(0);
        int rangeMin = menuNode.path("calorie_range_min").asInt(0);
        int finalTotal = sumCal > 0 ? sumCal : (calcCal > 0 ? calcCal : rangeMin);

        return Meal.builder()
                .date(date)
                .mealType(mealType)
                .cityId(cityId)
                .first(first).firstCalories(fc)
                .second(second).secondCalories(sc)
                .third(third).thirdCalories(tc)
                .fourth(fourth).fourthCalories(foc)
                .totalCalories(String.valueOf(finalTotal))
                .build();
    }

    private boolean mayHaveMenuForDate(String slug, LocalDate date) {
        ensureCitiesIndexLoaded();
        if (latestMenuDateBySlug.isEmpty()) {
            // Şehir indeksi geçici olarak alınamadıysa yine de denemeye izin ver
            return true;
        }
        LocalDate latest = latestMenuDateBySlug.get(slug);
        return latest != null && !date.isAfter(latest);
    }

    private void ensureCitiesIndexLoaded() {
        long now = System.currentTimeMillis();
        if (!latestMenuDateBySlug.isEmpty() && (now - citiesCacheLoadedAt) < CITIES_CACHE_TTL_MS) {
            return;
        }
        try {
            HttpResponse<String> resp = sendGet(BASE_URL + "/api/v1/public/cities");
            if (resp.statusCode() == 200 && resp.body() != null) {
                JsonNode arr = objectMapper.readTree(resp.body());
                if (arr != null && arr.isArray()) {
                    Map<String, LocalDate> fresh = new ConcurrentHashMap<>();
                    for (JsonNode c : arr) {
                        String s = c.path("slug").asText("");
                        String latestStr = c.path("latest_menu_date").asText("");
                        if (!s.isEmpty() && !latestStr.isEmpty() && !"null".equalsIgnoreCase(latestStr)) {
                            try {
                                fresh.put(s, LocalDate.parse(latestStr));
                            } catch (Exception ignored) {}
                        }
                    }
                    if (!fresh.isEmpty()) {
                        latestMenuDateBySlug.clear();
                        latestMenuDateBySlug.putAll(fresh);
                        citiesCacheLoadedAt = now;
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("[kepce.org] Şehir indeksi güncellenemedi: {}", e.getMessage());
        }
    }

    public void clearCache() {
        citiesCacheLoadedAt = 0L;
    }

    private boolean isWaterOrBread(String name, String category) {
        String l = name.toLowerCase(TR_LOCALE);
        return category.equals("SU") || category.equals("EKMEK")
                || l.equals("su") || l.equals("500 ml su") || l.equals("200 ml bardak su")
                || l.equals("ekmek") || l.equals("çeyrek ekmek");
    }

    private String strOrNull(int val) {
        return val > 0 ? String.valueOf(val) : null;
    }

    private HttpResponse<String> sendGet(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .header("User-Agent", "KykMealTrackerBot/2.0 (+https://kepce.org)")
                .GET()
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
