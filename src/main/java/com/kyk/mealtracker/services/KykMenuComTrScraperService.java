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
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * kykmenu.com.tr açık JSON API uçlarını (/yemek/liste?tip=ay ve /api/menu-view) kullanan servis.
 * Cloudflare engeli yoktur ve tek bir HTTP isteğiyle ay boyunca yayınlanmış tüm kahvaltı/akşam öğünlerini
 * yemek bazlı kalorileriyle birlikte döndürür.
 */
@Service
public class KykMenuComTrScraperService {

    private static final Logger logger = LoggerFactory.getLogger(KykMenuComTrScraperService.class);
    private static final String BASE_URL = "https://kykmenu.com.tr";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final Locale TR_LOCALE = Locale.forLanguageTag("tr-TR");

    // Sitede kaydı olmayan illeri bellekte tutup tekrar tekrar sormayı önler
    private final Set<String> unsupportedSlugs = ConcurrentHashMap.newKeySet();

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * Belirtilen şehir ve ay için tek bir JSON isteğiyle tüm aylık menüyü çeker.
     * Örn: https://kykmenu.com.tr/yemek/liste?sehir=adana&tip=ay&tarih=2026-12-01
     */
    public List<Meal> scrapeMonthlyMenu(int cityId, YearMonth yearMonth) {
        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId).orElse(null);
        if (cityInfo == null || yearMonth == null) return List.of();
        if (unsupportedSlugs.contains(cityInfo.slug())) return List.of();

        String refDate = yearMonth.atDay(1).toString();
        String url = String.format("%s/yemek/liste?sehir=%s&tip=ay&tarih=%s",
                BASE_URL,
                URLEncoder.encode(cityInfo.slug(), StandardCharsets.UTF_8),
                refDate);

        List<Meal> meals = new ArrayList<>();
        try {
            HttpResponse<String> resp = sendJsonGet(url);
            if (resp.statusCode() == 404) {
                if (resp.body() != null && resp.body().contains("Şehir bulunamadı")) {
                    unsupportedSlugs.add(cityInfo.slug());
                }
                return meals;
            }
            if (resp.statusCode() != 200 || resp.body() == null) {
                return meals;
            }

            JsonNode root = objectMapper.readTree(resp.body());
            if (root.has("message") && root.path("message").asText().contains("Şehir bulunamadı")) {
                unsupportedSlugs.add(cityInfo.slug());
                return meals;
            }

            JsonNode gunler = root.get("gunler");
            if (gunler == null || !gunler.isArray()) return meals;

            for (JsonNode dayNode : gunler) {
                if (!dayNode.path("varMi").asBoolean(false)) continue;
                String tarihStr = dayNode.path("tarih").asText(null);
                if (tarihStr == null || tarihStr.isBlank()) continue;

                LocalDate date = LocalDate.parse(tarihStr.trim());
                if (!YearMonth.from(date).equals(yearMonth)) continue;

                JsonNode calMap = dayNode.get("kaloriler");

                Meal bf = buildCategorizedMeal(dayNode.get("kahvalti"), calMap, null, date, 0, cityId);
                if (MealValidator.isValidMeal(bf)) {
                    meals.add(bf);
                }

                Meal dn = buildCategorizedMeal(dayNode.get("aksam"), calMap, null, date, 1, cityId);
                if (MealValidator.isValidMeal(dn)) {
                    meals.add(dn);
                }
            }

            if (!meals.isEmpty()) {
                logger.info("[kykmenu.com.tr] {} ({}) için tek istekte {} öğün çekildi.",
                        cityInfo.name(), yearMonth, meals.size());
            }
        } catch (Exception e) {
            logger.warn("[kykmenu.com.tr] Aylık çekim hatası ({}): {}", cityInfo.name(), e.getMessage());
        }

        return meals;
    }

    /**
     * Tek bir günün kahvaltı ve akşam yemeğini /api/menu-view üzerinden çeker.
     */
    public List<Meal> scrapeDayMeals(int cityId, LocalDate date) {
        CityHelper.CityInfo cityInfo = CityHelper.getByPlate(cityId).orElse(null);
        if (cityInfo == null || date == null) return List.of();
        if (unsupportedSlugs.contains(cityInfo.slug())) return List.of();

        String url = String.format("%s/api/menu-view?city=%s&date=%s",
                BASE_URL,
                URLEncoder.encode(cityInfo.slug(), StandardCharsets.UTF_8),
                date);

        List<Meal> meals = new ArrayList<>();
        try {
            HttpResponse<String> resp = sendJsonGet(url);
            if (resp.statusCode() == 404) {
                if (resp.body() != null && resp.body().contains("Şehir bulunamadı")) {
                    unsupportedSlugs.add(cityInfo.slug());
                }
                return meals;
            }
            if (resp.statusCode() != 200 || resp.body() == null) return meals;

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode menuNode = root.get("menu");
            if (menuNode == null || menuNode.isNull()) return meals;

            JsonNode bfNode = menuNode.get("kahvalti");
            if (bfNode != null && !bfNode.isNull()) {
                Integer tot = bfNode.path("toplamKalori").asInt(0) > 0 ? bfNode.path("toplamKalori").asInt() : null;
                Meal bf = buildCategorizedMeal(bfNode.get("yemekler"), bfNode.get("kaloriler"), tot, date, 0, cityId);
                if (MealValidator.isValidMeal(bf)) meals.add(bf);
            }

            JsonNode dnNode = menuNode.get("aksam");
            if (dnNode != null && !dnNode.isNull()) {
                Integer tot = dnNode.path("toplamKalori").asInt(0) > 0 ? dnNode.path("toplamKalori").asInt() : null;
                Meal dn = buildCategorizedMeal(dnNode.get("yemekler"), dnNode.get("kaloriler"), tot, date, 1, cityId);
                if (MealValidator.isValidMeal(dn)) meals.add(dn);
            }
        } catch (Exception e) {
            logger.warn("[kykmenu.com.tr] Günlük çekim hatası ({} - {}): {}", cityInfo.name(), date, e.getMessage());
        }
        return meals;
    }

    private Meal buildCategorizedMeal(JsonNode itemsArr, JsonNode calMap, Integer explicitTotalCal,
                                      LocalDate date, int mealType, int cityId) {
        if (itemsArr == null || !itemsArr.isArray() || itemsArr.isEmpty()) return null;

        Set<String> seen = new LinkedHashSet<>();
        List<String> cleanItems = new ArrayList<>();

        for (JsonNode n : itemsArr) {
            if (n == null || n.isNull()) continue;
            String raw = n.asText().replaceAll("\\s+", " ").trim();
            if (raw.isEmpty() || isNoiseItem(raw)) continue;
            raw = KykYurtMenuScraperService.fixTruncatedDishName(raw);
            if (seen.add(raw.toLowerCase(TR_LOCALE))) {
                cleanItems.add(raw);
            }
        }

        if (cleanItems.isEmpty()) return null;

        List<List<String>> buckets = (mealType == 1)
                ? categorizeDinnerIntoFourBuckets(cleanItems)
                : categorizeBreakfastIntoFourBuckets(cleanItems);

        String[] courseNames = new String[4];
        String[] courseCals = new String[4];
        int totalEstimatedSum = 0;

        for (int i = 0; i < 4; i++) {
            List<String> bucket = buckets.get(i);
            if (bucket.isEmpty()) continue;

            courseNames[i] = String.join(" / ", bucket);

            List<String> calParts = new ArrayList<>();
            int maxBucketCal = 0;
            for (String dish : bucket) {
                int c = lookupDishCalories(dish, calMap);
                if (c > maxBucketCal) maxBucketCal = c;
                if (c > 0) calParts.add(String.valueOf(c));
            }
            if (!calParts.isEmpty()) {
                courseCals[i] = String.join(" / ", calParts);
            }
            totalEstimatedSum += maxBucketCal;
        }

        int finalTotal = (explicitTotalCal != null && explicitTotalCal > 0 && totalEstimatedSum == 0)
                ? explicitTotalCal
                : totalEstimatedSum;

        return Meal.builder()
                .date(date)
                .mealType(mealType)
                .cityId(cityId)
                .first(courseNames[0]).firstCalories(courseCals[0])
                .second(courseNames[1]).secondCalories(courseCals[1])
                .third(courseNames[2]).thirdCalories(courseCals[2])
                .fourth(courseNames[3]).fourthCalories(courseCals[3])
                .totalCalories(String.valueOf(finalTotal))
                .build();
    }

    /**
     * Karışık sırada gelen akşam yemeği öğelerini standart 4 KYK kabına ayırır:
     * [0] Çorbalar | [1] Ana Yemekler (Et/Tavuk önde, Sebze/Etsiz alternatif arkada)
     * [2] Yardımcı Yemek (Pilav/Makarna/Börek/Mantı) | [3] Salata/Tatlı/Meze/İçecek
     */
    private List<List<String>> categorizeDinnerIntoFourBuckets(List<String> items) {
        List<String> soups = new ArrayList<>();
        List<String> mains = new ArrayList<>();
        List<String> sides = new ArrayList<>();
        List<String> extras = new ArrayList<>();

        for (String item : items) {
            String l = item.toLowerCase(TR_LOCALE);
            if (isSoup(l)) {
                soups.add(item);
            } else if (isDinnerExtraOrDessert(l)) {
                extras.add(item);
            } else if (isDinnerSideCarb(l)) {
                sides.add(item);
            } else {
                mains.add(item);
            }
        }

        // Eğer burger/köfte gününde patates kızartması varsa ve pilav/makarna yoksa patates kızartması 3. kaptır;
        // zaten pilav/makarna varsa "Soslu Karışık Kızartma" ana yemek alternatifidir
        if (sides.size() > 1) {
            List<String> realCarbs = new ArrayList<>();
            for (String s : sides) {
                String l = s.toLowerCase(TR_LOCALE);
                if (l.contains("karışık kızartma")) {
                    mains.add(s);
                } else {
                    realCarbs.add(s);
                }
            }
            sides = realCarbs;
        }

        // Ana yemeklerde et/tavuk/balık olanları öne, sebze/etsiz alternatifleri arkaya sırala
        mains.sort((a, b) -> Integer.compare(mainDishPriority(a), mainDishPriority(b)));
        // 4. kapta tatlı/salata olanları turşu/yoğurt ikilisinin önüne al
        extras.sort((a, b) -> Integer.compare(extraDishPriority(a), extraDishPriority(b)));

        List<List<String>> result = List.of(new ArrayList<>(soups), new ArrayList<>(mains), new ArrayList<>(sides), new ArrayList<>(extras));

        // Eğer herhangi bir kova tamamen boş kaldıysa ve başka bir kovada fazlalık varsa dengeli dağıt
        rebalanceEmptyBuckets(result);
        return result;
    }

    /**
     * Kahvaltı öğelerini standart 4 sıraya ayırır:
     * [0] Yumurta / Omlet / Menemen
     * [1] Sıcak / Kızartma / Sosis / Sucuk / Patates
     * [2] Unlu Mamul (Poğaça / Simit / Açma / Börek / Pankek / Pizza / Pişi)
     * [3] Peynir / Zeytin / Söğüş / Reçel / Bal / Helva / Meyve
     */
    private List<List<String>> categorizeBreakfastIntoFourBuckets(List<String> items) {
        List<String> eggs = new ArrayList<>();
        List<String> hots = new ArrayList<>();
        List<String> bakery = new ArrayList<>();
        List<String> dairyAndCold = new ArrayList<>();

        for (String item : items) {
            String l = item.toLowerCase(TR_LOCALE);
            if (l.contains("yumurta") || l.contains("omlet") || l.contains("menemen") || l.contains("çılbır")) {
                eggs.add(item);
            } else if (l.contains("poğaça") || l.contains("simit") || l.contains("açma") || l.contains("börek")
                    || l.contains("pankek") || l.contains("pizza") || l.contains("pişi") || l.contains("kek")
                    || l.contains("kurabiye") || l.contains("kaşık dökmesi") || l.contains("kruvasan") || l.contains("tost")) {
                bakery.add(item);
            } else if (l.contains("sosis") || l.contains("sucuk") || l.contains("patates") || l.contains("kızartma")
                    || l.contains("kroket") || l.contains("mücver") || l.contains("söğüş")) {
                hots.add(item);
            } else {
                dairyAndCold.add(item);
            }
        }

        List<List<String>> result = List.of(new ArrayList<>(eggs), new ArrayList<>(hots), new ArrayList<>(bakery), new ArrayList<>(dairyAndCold));
        rebalanceEmptyBuckets(result);
        return result;
    }

    private void rebalanceEmptyBuckets(List<List<String>> buckets) {
        for (int emptyIdx = 0; emptyIdx < 4; emptyIdx++) {
            if (!buckets.get(emptyIdx).isEmpty()) continue;
            // Birden fazla elemanı olan en kalabalık kovadan son elemanı al (Çorba kovası [0] hariç!)
            int donorIdx = -1;
            int maxSize = 1;
            for (int j = 1; j < 4; j++) {
                if (buckets.get(j).size() > maxSize) {
                    maxSize = buckets.get(j).size();
                    donorIdx = j;
                }
            }
            if (donorIdx != -1) {
                List<String> donor = buckets.get(donorIdx);
                buckets.get(emptyIdx).add(donor.remove(donor.size() - 1));
            }
        }
    }

    private boolean isSoup(String l) {
        return l.contains("çorba");
    }

    private boolean isDinnerSideCarb(String l) {
        if (l.contains("salata")) return false;
        return l.contains("pilav") || l.contains("makarna") || l.contains("spagetti")
                || l.contains("penne") || l.contains("erişte") || l.contains("kuskus")
                || l.contains("mantı") || l.contains("börek") || l.contains("patates kızartması")
                || l.contains("elma dilim patates");
    }

    private boolean isDinnerExtraOrDessert(String l) {
        // "+ Yoğurt" içeren ana yemekleri (örn: "Patates Köftesi + Süzme Yoğurt", "Ispanak + Yoğurt") 4. kaba atma
        if ((l.contains("köfte") || l.contains("dolma") || l.contains("sarma") || l.contains("ıspanak")
                || l.contains("mücver") || l.contains("kabak") || l.contains("karnabahar"))
                && !l.contains("turşu")) {
            return false;
        }
        return l.contains("salata") || l.contains("cacık") || l.contains("haydari")
                || l.contains("tarator") || l.contains("ezme") || l.contains("babagannuş")
                || l.contains("pembe sultan") || l.contains("meze") || l.contains("turşu")
                || l.equals("yoğurt") || l.equals("süzme yoğurt")
                || l.equals("ayran") || l.contains("meyve suyu") || l.equals("şalgam")
                || l.contains("komposto") || l.contains("hoşaf")
                || l.contains("baklava") || l.contains("kadayıf") || l.contains("tatlı")
                || l.contains("trileçe") || l.contains("supangle") || l.contains("sütlaç")
                || l.contains("revani") || l.contains("helva") || l.contains("pasta")
                || l.contains("kek") || l.contains("magnolya") || l.contains("kemalpaşa")
                || l.contains("puding") || l.contains("keşkül") || l.contains("aşure")
                || l.contains("güllaç") || l.contains("kazandibi") || l.contains("profiterol")
                || l.contains("tulumba") || l.contains("şekerpare")
                || l.equals("elma") || l.equals("muz") || l.equals("mandalina")
                || l.equals("portakal") || l.equals("armut") || l.equals("üzüm")
                || l.equals("karpuz") || l.equals("kavun") || l.equals("şeftali") || l.equals("erik");
    }

    private int mainDishPriority(String dish) {
        String l = dish.toLowerCase(TR_LOCALE);
        if (l.contains("etsiz") || l.contains("sebze") || l.contains("karnabahar")
                || l.contains("pırasa") || l.contains("ıspanak") || l.contains("mücver")
                || l.contains("imambayıldı") || l.contains("imam bayıldı") || l.contains("taze fasulye")
                || l.contains("kızartma") || l.contains("mantar sote") || l.contains("bamya")
                || l.contains("patates köftesi") || l.contains("patates yemeği") || l.contains("kabak")
                || l.contains("çiğ köfte")) {
            return 2; // Vejetaryen/sebze alternatifi ikinci sırada
        }
        return 1; // Et, tavuk, balık, köfte, bakliyat ilk sırada
    }

    private int extraDishPriority(String dish) {
        String l = dish.toLowerCase(TR_LOCALE);
        if (l.contains("turşu")) return 2;
        return 1;
    }

    private int lookupDishCalories(String dish, JsonNode calMap) {
        if (calMap != null && calMap.isObject()) {
            JsonNode exact = calMap.get(dish);
            if (exact != null && exact.isNumber() && exact.asInt() > 0) {
                return exact.asInt();
            }
        }
        return CalorieHelper.getOrEstimateCalories(dish, null);
    }

    private boolean isNoiseItem(String text) {
        String l = text.toLowerCase(TR_LOCALE);
        return l.length() < 2
                || l.equals("500 ml su") || l.equals("200 ml bardak su") || l.equals("su")
                || l.equals("çeyrek ekmek") || l.equals("ekmek")
                || l.contains("yemek listesi") || l.contains("kyk men")
                || l.contains("al götür") || l.contains("veri yok")
                || l.contains("bulunamadı") || l.contains("yayımlanmamış");
    }

    private HttpResponse<String> sendJsonGet(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Referer", BASE_URL + "/menu/")
                .GET()
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
