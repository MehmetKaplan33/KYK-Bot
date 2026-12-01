package com.kyk.mealtracker.services;

import com.kyk.mealtracker.entity.Meal;
import com.kyk.mealtracker.repository.BotUserRepository;
import com.kyk.mealtracker.util.CalorieHelper;
import com.kyk.mealtracker.util.CityHelper;
import com.kyk.mealtracker.util.MealValidator;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class MealSyncService {

    private static final Logger logger = LoggerFactory.getLogger(MealSyncService.class);
    private static final ZoneId TURKEY_ZONE = ZoneId.of("Europe/Istanbul");

    private final MealService mealService;
    private final KykYemekComScraperService kykYemekComScraper;
    private final KykYurtMenuScraperService kykYurtMenuScraper;
    private final YurtMenuNetScraperService yurtMenuNetScraper;
    private final KykGitHubApiScraperService kykGitHubApiScraper;
    private final BotUserRepository botUserRepository;

    // Hangi (şehir, tarih) ikilisinin her iki öğünüyle birlikte tam doğrulandığını takip eder
    private final Set<String> detailVerifiedDays = ConcurrentHashMap.newKeySet();

    public record SyncReport(int totalCities, int citiesWithMeals, int totalMealsSaved, List<String> emptyCities) {}

    /**
     * Botta kayıtlı olan ve aktif kullanıcı bulunan tüm şehirler için menüleri çeker.
     */
    public SyncReport fetchMealsForAllActiveCities() {
        YearMonth currentMonth = YearMonth.now(TURKEY_ZONE);
        kykGitHubApiScraper.clearCache();

        List<Integer> activeCityIds = botUserRepository.findDistinctCityIds();
        if (activeCityIds.isEmpty()) {
            activeCityIds = new ArrayList<>();
            activeCityIds.add(1); // Varsayılan Adana
        }

        logger.info("Çoklu kaynak şehir menü senkronizasyonu başlatılıyor... Ay: {}, Şehir Sayısı: {}", currentMonth, activeCityIds.size());

        int citiesWithMeals = 0;
        int totalSaved = 0;
        List<String> emptyCities = new ArrayList<>();

        for (Integer cityId : activeCityIds) {
            int saved = syncCityMenu(cityId, currentMonth);
            if (saved > 0) {
                citiesWithMeals++;
                totalSaved += saved;
            } else {
                emptyCities.add(CityHelper.getCityName(cityId));
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        logger.info("Tüm aktif şehirlerin çoklu kaynak senkronizasyonu tamamlandı: {}/{} şehir, toplam {} öğün.",
                citiesWithMeals, activeCityIds.size(), totalSaved);

        return new SyncReport(activeCityIds.size(), citiesWithMeals, totalSaved, emptyCities);
    }

    /**
     * Ayın ilk günlerinde henüz menüsü yayınlanmamış aktif şehirleri tespit edip sadece eksikleri tekrar senkronize eder.
     */
    public void syncCitiesMissingTodayMenu() {
        LocalDate today = LocalDate.now(TURKEY_ZONE);
        YearMonth currentMonth = YearMonth.from(today);
        kykGitHubApiScraper.clearCache();

        List<Integer> activeCityIds = botUserRepository.findDistinctCityIds();
        if (activeCityIds.isEmpty()) {
            activeCityIds = List.of(1);
        }

        for (Integer cityId : activeCityIds) {
            List<Meal> todayMeals = mealService.getMealsByDateAndCity(today, cityId).stream()
                    .filter(MealValidator::isValidMeal)
                    .toList();
            if (todayMeals.size() < 2) {
                logger.info("Ay başı eksik menü telafisi: {} (Plaka: {}) için bugünün menüsü eksik ({}/2), yeniden taranıyor...",
                        CityHelper.getCityName(cityId), cityId, todayMeals.size());
                syncCityMenu(cityId, currentMonth);
            }
        }
    }

    /**
     * Belirli bir şehir için belirtilen ayın menüsünü 4 kaynaktan
     * (kykyemek.com + kykyurtmenu.com + yurtmenu.net + GitHub JSON CDN)
     * çekip yemek bazında çapraz doğrulayarak birleştirir ve DB'ye yazar.
     */
    public int syncCityMenu(int cityId, YearMonth yearMonth) {
        String cityName = CityHelper.getCityName(cityId);
        logger.info("Çoklu kaynak çapraz senkronizasyonu: Şehir: {} (Plaka: {}), Ay: {}", cityName, cityId, yearMonth);

        // Bu şehre ait eski doğrulama önbelleğini temizle ki yeni yüklenen menüler anında çekilebilsin
        String cityPrefix = cityId + ":";
        detailVerifiedDays.removeIf(k -> k.startsWith(cityPrefix));

        Map<String, Meal> mergedMap = new LinkedHashMap<>();

        // 1. Kaynak: kykyemek.com (Aylık liste + detaylı kalori/alternatif yemekler)
        List<Meal> source1Meals = kykYemekComScraper.scrapeMonthlyMenu(cityId, yearMonth);
        for (Meal m : source1Meals) {
            if (MealValidator.isValidMeal(m)) {
                putOrMerge(mergedMap, m);
            }
        }

        // 2. Kaynak: kykyurtmenu.com (Geçmiş ayda /arsiv/, güncel ayda HTTP/2 günlük tam JSON taraması)
        List<Meal> source2Meals = kykYurtMenuScraper.scrapeMonthlyMenu(cityId, yearMonth);
        for (Meal m : source2Meals) {
            if (MealValidator.isValidMeal(m)) {
                putOrMerge(mergedMap, m);
            }
        }

        // 3. Yakın günler (Bugün + 3 gün) için yurtmenu.net ve detay sayfaları üzerinden çapraz doğrulama & zenginleştirme
        LocalDate today = LocalDate.now(TURKEY_ZONE);
        for (int i = 0; i <= 3; i++) {
            LocalDate d = today.plusDays(i);
            if (YearMonth.from(d).equals(yearMonth)) {
                crossVerifyAndEnrichDate(cityId, d, mergedMap);
                if (hasBothMealsForDate(mergedMap, d)) {
                    detailVerifiedDays.add(dayVerifyKey(cityId, d));
                }
            }
        }

        // 4. Yedek Kaynak: GitHub Raw JSON (Eğer ilk 3 kaynakta hala eksik kalan gün/öğün varsa onları kurtarır)
        List<Meal> source4Meals = kykGitHubApiScraper.scrapeMonthlyMenu(cityId, yearMonth);
        int rescuedByGithub = 0;
        for (Meal m : source4Meals) {
            if (MealValidator.isValidMeal(m)) {
                String key = mealKey(m.getDate(), m.getMealType());
                if (!mergedMap.containsKey(key)) {
                    mergedMap.put(key, m);
                    rescuedByGithub++;
                }
            }
        }

        List<Meal> finalMeals = new ArrayList<>(mergedMap.values());
        if (!finalMeals.isEmpty()) {
            mealService.saveAllMeals(finalMeals);
            logger.info("Başarıyla kaydedildi: {} için {} adet çapraz doğrulanmış öğün (K1: {}, K2: {}, K4-Yedek: {})",
                    cityName, finalMeals.size(), source1Meals.size(), source2Meals.size(), rescuedByGithub);
            return finalMeals.size();
        } else {
            logger.warn("{} için hiçbir kaynakta ({}) henüz geçerli menü verisi bulunamadı.", cityName, yearMonth);
            return 0;
        }
    }

    /**
     * Kullanıcının istediği tarih ve şehir için veritabanındaki veriyi kontrol eder;
     * eğer o gün henüz tam doğrulanmadıysa veya eksik öğün varsa tüm kaynaklardan karşılaştırıp tamamlar.
     */
    public List<Meal> ensureMealsForDateAndCity(LocalDate date, int cityId) {
        YearMonth ym = YearMonth.from(date);
        List<Meal> monthMeals = mealService.getMealsByDateRangeAndCity(ym.atDay(1), ym.atEndOfMonth(), cityId);
        if (monthMeals.isEmpty()) {
            syncCityMenu(cityId, ym);
        }

        List<Meal> existing = mealService.getMealsByDateAndCity(date, cityId);
        String vKey = dayVerifyKey(cityId, date);

        // Sadece bu gün daha önce doğrulandıysa VE her 2 öğün de eksiksiz mevcutsa doğrudan dön
        if (detailVerifiedDays.contains(vKey) && existing.size() >= 2) {
            return existing;
        }

        Map<String, Meal> dayMap = new LinkedHashMap<>();
        for (Meal m : existing) {
            if (MealValidator.isValidMeal(m)) {
                dayMap.put(mealKey(m.getDate(), m.getMealType()), m);
            }
        }

        // Tekil detay kaynaklardan (yurtmenu.net + kykyurtmenu.com + GitHub JSON) çapraz doğrula ve birleştir
        crossVerifyAndEnrichDate(cityId, date, dayMap);

        // Yalnızca her iki öğün de (kahvaltı + akşam) bulunduysa önbelleğe alındı olarak işaretle!
        if (hasBothMealsForDate(dayMap, date)) {
            detailVerifiedDays.add(vKey);
        }

        List<Meal> enrichedList = new ArrayList<>(dayMap.values());
        if (!enrichedList.isEmpty()) {
            mealService.saveAllMeals(enrichedList);
            return mealService.getMealsByDateAndCity(date, cityId);
        }

        return existing;
    }

    private void crossVerifyAndEnrichDate(int cityId, LocalDate date, Map<String, Meal> targetMap) {
        // A) yurtmenu.net üzerinden o günün kahvaltı ve akşam yemeğini çekip karşılaştır
        List<Meal> ymNetMeals = yurtMenuNetScraper.scrapeDayMeals(cityId, date);
        for (Meal m : ymNetMeals) {
            if (MealValidator.isValidMeal(m)) {
                putOrMerge(targetMap, m);
            }
        }

        // B) kykyurtmenu.com tekil gün detay sayfasındaki tam JSON ("/" ile kesilmemiş tam isimler ve gerçek kaloriler)
        Meal detailBf = kykYurtMenuScraper.scrapeSingleDayMeal(cityId, date, 0);
        if (MealValidator.isValidMeal(detailBf)) {
            putOrMerge(targetMap, detailBf);
        }

        Meal detailDn = kykYurtMenuScraper.scrapeSingleDayMeal(cityId, date, 1);
        if (MealValidator.isValidMeal(detailDn)) {
            putOrMerge(targetMap, detailDn);
        }

        // C) Hala eksik öğün varsa GitHub Raw JSON yedeğinden tamamla
        if (!hasBothMealsForDate(targetMap, date)) {
            List<Meal> ghMeals = kykGitHubApiScraper.scrapeDayMeals(cityId, date);
            for (Meal m : ghMeals) {
                if (MealValidator.isValidMeal(m)) {
                    targetMap.putIfAbsent(mealKey(m.getDate(), m.getMealType()), m);
                }
            }
        }
    }

    private boolean hasBothMealsForDate(Map<String, Meal> map, LocalDate date) {
        return map.containsKey(mealKey(date, 0)) && map.containsKey(mealKey(date, 1));
    }

    private void putOrMerge(Map<String, Meal> map, Meal candidate) {
        String key = mealKey(candidate.getDate(), candidate.getMealType());
        Meal current = map.get(key);
        if (current == null) {
            map.put(key, candidate);
        } else {
            map.put(key, mergeTwoMeals(current, candidate));
        }
    }

    /**
     * İki farklı kaynaktan gelen aynı gün ve öğüne ait menüyü YEMEK BAZINDA (first, second, third, fourth)
     * karşılaştırır; kesik kalmış ("Meyveli" gibi) veya alternatifleri eksik isimleri tam olanla tamamlar.
     */
    private Meal mergeTwoMeals(Meal a, Meal b) {
        String first = pickBetterDishName(a.getFirst(), b.getFirst());
        String second = pickBetterDishName(a.getSecond(), b.getSecond());
        String third = pickBetterDishName(a.getThird(), b.getThird());
        String fourth = pickBetterDishName(a.getFourth(), b.getFourth());

        String fc = pickBetterCalorieStr(a.getFirstCalories(), b.getFirstCalories(), first);
        String sc = pickBetterCalorieStr(a.getSecondCalories(), b.getSecondCalories(), second);
        String tc = pickBetterCalorieStr(a.getThirdCalories(), b.getThirdCalories(), third);
        String foc = pickBetterCalorieStr(a.getFourthCalories(), b.getFourthCalories(), fourth);

        int c1 = CalorieHelper.getOrEstimateCalories(first, fc);
        int c2 = CalorieHelper.getOrEstimateCalories(second, sc);
        int c3 = CalorieHelper.getOrEstimateCalories(third, tc);
        int c4 = CalorieHelper.getOrEstimateCalories(fourth, foc);
        int sumCal = c1 + c2 + c3 + c4;

        Integer totA = CalorieHelper.parseCalorieNumber(a.getTotalCalories());
        Integer totB = CalorieHelper.parseCalorieNumber(b.getTotalCalories());
        int finalTotal = sumCal;
        if (b.getFirstCalories() != null && b.getFirstCalories().contains("/") && totB != null && totB > 0) {
            finalTotal = totB;
        } else if (a.getFirstCalories() != null && a.getFirstCalories().contains("/") && totA != null && totA > 0) {
            finalTotal = totA;
        }

        return Meal.builder()
                .id(a.getId() != null ? a.getId() : b.getId())
                .date(a.getDate())
                .mealType(a.getMealType())
                .cityId(a.getCityId())
                .first(first).firstCalories(fc)
                .second(second).secondCalories(sc)
                .third(third).thirdCalories(tc)
                .fourth(fourth).fourthCalories(foc)
                .totalCalories(String.valueOf(finalTotal))
                .build();
    }

    private String pickBetterDishName(String a, String b) {
        String cleanA = KykYurtMenuScraperService.fixTruncatedDishName(a != null ? a.trim() : "");
        String cleanB = KykYurtMenuScraperService.fixTruncatedDishName(b != null ? b.trim() : "");

        if (cleanA.isEmpty()) return cleanB.isEmpty() ? null : cleanB;
        if (cleanB.isEmpty()) return cleanA;

        boolean aHasSlash = cleanA.contains("/");
        boolean bHasSlash = cleanB.contains("/");

        if (bHasSlash && !aHasSlash) return cleanB;
        if (aHasSlash && !bHasSlash) return cleanA;

        if (cleanB.length() > cleanA.length()) return cleanB;
        return cleanA;
    }

    private String pickBetterCalorieStr(String calA, String calB, String dishName) {
        if (calB != null && calB.contains("/")) return calB;
        if (calA != null && calA.contains("/")) return calA;
        if (calB != null && !calB.isBlank()) return calB;
        if (calA != null && !calA.isBlank()) return calA;
        int est = CalorieHelper.getOrEstimateCalories(dishName, null);
        return est > 0 ? String.valueOf(est) : null;
    }

    private String mealKey(LocalDate date, Integer mealType) {
        return date + ":" + mealType;
    }

    private String dayVerifyKey(int cityId, LocalDate date) {
        return cityId + ":" + date;
    }

    @Async
    public void syncCityMenuAsync(int cityId) {
        syncCityMenu(cityId, YearMonth.now(TURKEY_ZONE));
    }

    public void fetchMealsForDateAndCity(LocalDate date, Integer cityId) {
        ensureMealsForDateAndCity(date, cityId);
    }
}
