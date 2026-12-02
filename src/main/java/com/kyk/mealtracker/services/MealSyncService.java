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

/**
 * 6 Kaynaklı Akıllı Çapraz Doğrulama ve Boşluk Doldurma (Smart Cascade & Merge) Motoru:
 *
 * Katman 1 (Aylık Toplu Çekim - Tek İstek):
 *   1. kykyemek.com       -> 16 büyük il için 30 günlük tam liste + kalori
 *   2. kykmenu.com.tr     -> 43 il (Adana dahil) için tek JSON isteğinde aylık liste + kalori
 *
 * Katman 2 (Eksik Gün/Öğün Tamamlama & Devre Kesicili Tarama):
 *   3. kykyurtmenu.com    -> Sadece eksik kalan günleri tarar; 403 alırsa devre kesici (0 ms) ile hiç bekletmez
 *   4. GitHub JSON CDN    -> Bellekte önbellekli (15 dk) açık arşivden kalan boşlukları doldurur
 *
 * Katman 3 (Yakın Günler [Bugün..+3] Hassas Çapraz Doğrulama):
 *   5. kepce.org REST API -> Şehir/tarih indeks ön filtreli resmi geliştirici API'si
 *   6. yurtmenu.net       -> Günlük kart doğrulayıcı (ardışık boş günde erken durma optimizasyonlu)
 */
@Service
@RequiredArgsConstructor
public class MealSyncService {

    private static final Logger logger = LoggerFactory.getLogger(MealSyncService.class);
    private static final ZoneId TURKEY_ZONE = ZoneId.of("Europe/Istanbul");
    private static final long EMPTY_CITY_COOLDOWN_MS = 15 * 60 * 1000L; // Henüz hiçbir kaynakta menüsü olmayan iller için 15 dk bekleme

    private final MealService mealService;
    private final KykYemekComScraperService kykYemekComScraper;
    private final KykMenuComTrScraperService kykMenuComTrScraper;
    private final KykYurtMenuScraperService kykYurtMenuScraper;
    private final KepceApiScraperService kepceApiScraper;
    private final YurtMenuNetScraperService yurtMenuNetScraper;
    private final KykGitHubApiScraperService kykGitHubApiScraper;
    private final BotUserRepository botUserRepository;

    // Her iki öğünü (kahvaltı + akşam) tam doğrulanmış (şehir:tarih) anahtarları
    private final Set<String> detailVerifiedDays = ConcurrentHashMap.newKeySet();

    // Hiçbir kaynakta henüz aylık verisi yayınlanmamış (şehir:ay) için son kontrol zamanı (kullanıcı tıklamalarında yavaşlığı önler)
    private final Map<String, Long> emptyMonthCooldownMap = new ConcurrentHashMap<>();

    public record SyncReport(int totalCities, int citiesWithMeals, int totalMealsSaved, List<String> emptyCities) {}

    /**
     * Botta kayıtlı aktif kullanıcı bulunan tüm şehirler için menüleri senkronize eder.
     */
    public SyncReport fetchMealsForAllActiveCities() {
        YearMonth currentMonth = YearMonth.now(TURKEY_ZONE);
        kykGitHubApiScraper.clearCache();
        kepceApiScraper.clearCache();
        emptyMonthCooldownMap.clear();

        List<Integer> activeCityIds = botUserRepository.findDistinctCityIds();
        if (activeCityIds.isEmpty()) {
            activeCityIds = new ArrayList<>();
            activeCityIds.add(1);
        }

        logger.info("6 kaynaklı akıllı menü senkronizasyonu başlatılıyor... Ay: {}, Aktif Şehir: {}", currentMonth, activeCityIds.size());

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
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        logger.info("Senkronizasyon tamamlandı: {}/{} şehirde menü bulundu, toplam {} öğün kaydedildi.",
                citiesWithMeals, activeCityIds.size(), totalSaved);

        return new SyncReport(activeCityIds.size(), citiesWithMeals, totalSaved, emptyCities);
    }

    /**
     * Ayın ilk günlerinde henüz menüsü yayınlanmamış aktif şehirleri tespit edip sadece eksikleri yeniden tarar.
     */
    public void syncCitiesMissingTodayMenu() {
        LocalDate today = LocalDate.now(TURKEY_ZONE);
        YearMonth currentMonth = YearMonth.from(today);
        kykGitHubApiScraper.clearCache();
        kepceApiScraper.clearCache();

        List<Integer> activeCityIds = botUserRepository.findDistinctCityIds();
        if (activeCityIds.isEmpty()) {
            activeCityIds = List.of(1);
        }

        for (Integer cityId : activeCityIds) {
            List<Meal> todayMeals = mealService.getMealsByDateAndCity(today, cityId).stream()
                    .filter(MealValidator::isValidMeal)
                    .toList();
            if (todayMeals.size() < 2) {
                logger.info("Eksik menü telafisi: {} (Plaka: {}) için bugünün menüsü eksik ({}/2), tüm kaynaklar taranıyor...",
                        CityHelper.getCityName(cityId), cityId, todayMeals.size());
                syncCityMenu(cityId, currentMonth);
            }
        }
    }

    /**
     * Belirli bir şehir ve ay için 6 kaynağı kademeli ve takılmasız şekilde çalıştırır,
     * bulunan tüm öğünleri yemek bazında (1-4. kap) çapraz doğrulayarak birleştirir ve kaydeder.
     */
    public int syncCityMenu(int cityId, YearMonth yearMonth) {
        String cityName = CityHelper.getCityName(cityId);
        String cityMonthKey = cityId + ":" + yearMonth;
        logger.info("Çoklu kaynak senkronizasyonu: {} (Plaka: {}), Ay: {}", cityName, cityId, yearMonth);

        String cityPrefix = cityId + ":";
        detailVerifiedDays.removeIf(k -> k.startsWith(cityPrefix));
        emptyMonthCooldownMap.remove(cityMonthKey);

        Map<String, Meal> mergedMap = new LinkedHashMap<>();

        // 1. AŞAMA: kykyemek.com (Aylık HTML Kartları)
        List<Meal> s1 = kykYemekComScraper.scrapeMonthlyMenu(cityId, yearMonth);
        mergeAllValid(mergedMap, s1);

        // 2. AŞAMA: kykmenu.com.tr (Tek istekte aylık açık JSON API - Adana dahil 43 il)
        List<Meal> s2 = kykMenuComTrScraper.scrapeMonthlyMenu(cityId, yearMonth);
        mergeAllValid(mergedMap, s2);

        // 3. AŞAMA: kykyurtmenu.com (Sadece eksik kalan günleri tarar; 403 devre kesici açıksa 0 ms'de geçer)
        int fullMonthMealTarget = yearMonth.lengthOfMonth() * 2;
        List<Meal> s3 = List.of();
        if (mergedMap.size() < fullMonthMealTarget && !kykYurtMenuScraper.isCircuitOpen()) {
            s3 = kykYurtMenuScraper.scrapeMonthlyMenu(cityId, yearMonth, mergedMap.keySet());
            mergeAllValid(mergedMap, s3);
        }

        // 4. AŞAMA: Yakın 4 gün (Bugün..+3) için kepce.org + yurtmenu.net çapraz doğrulama ve boşluk doldurma
        LocalDate today = LocalDate.now(TURKEY_ZONE);
        int yurtMenuEmptyStreak = 0;

        for (int i = 0; i <= 3; i++) {
            LocalDate d = today.plusDays(i);
            if (!YearMonth.from(d).equals(yearMonth)) continue;

            // 4a) kepce.org REST API (indeks ön filtreli: veri yoksa 0 ms)
            List<Meal> kepceMeals = kepceApiScraper.scrapeDayMeals(cityId, d);
            mergeAllValid(mergedMap, kepceMeals);

            // 4b) yurtmenu.net (üst üste 2 gün "Veri yok" dönerse kalan günler için boşa beklemez)
            if (yurtMenuEmptyStreak < 2) {
                List<Meal> ymNetMeals = yurtMenuNetScraper.scrapeDayMeals(cityId, d);
                if (ymNetMeals.isEmpty()) {
                    yurtMenuEmptyStreak++;
                } else {
                    yurtMenuEmptyStreak = 0;
                    mergeAllValid(mergedMap, ymNetMeals);
                }
            }

            // 4c) kykyurtmenu.com tekil detay (devre kesici kapalıysa ve eksik/kesik veri ihtimali varsa)
            if (!kykYurtMenuScraper.isCircuitOpen()) {
                Meal detailBf = kykYurtMenuScraper.scrapeSingleDayMeal(cityId, d, 0);
                if (MealValidator.isValidMeal(detailBf)) putOrMerge(mergedMap, detailBf);

                Meal detailDn = kykYurtMenuScraper.scrapeSingleDayMeal(cityId, d, 1);
                if (MealValidator.isValidMeal(detailDn)) putOrMerge(mergedMap, detailDn);
            }

            if (hasBothMealsForDate(mergedMap, d)) {
                detailVerifiedDays.add(dayVerifyKey(cityId, d));
            }
        }

        // 5. AŞAMA: GitHub JSON CDN Arşivi (Bellekten 0 ms'de hala boş kalan gün/öğün varsa kurtarır)
        List<Meal> s5 = kykGitHubApiScraper.scrapeMonthlyMenu(cityId, yearMonth);
        int githubRescued = 0;
        for (Meal m : s5) {
            if (MealValidator.isValidMeal(m)) {
                String key = mealKey(m.getDate(), m.getMealType());
                if (!mergedMap.containsKey(key)) {
                    mergedMap.put(key, m);
                    githubRescued++;
                }
            }
        }

        List<Meal> finalMeals = new ArrayList<>(mergedMap.values());
        if (!finalMeals.isEmpty()) {
            mealService.saveAllMeals(finalMeals);
            logger.info("Kaydedildi: {} ({}) -> Toplam {} öğün [kykyemek={}, kykmenuTr={}, kykyurtmenu={}, githubYedek={}]",
                    cityName, yearMonth, finalMeals.size(), s1.size(), s2.size(), s3.size(), githubRescued);
            return finalMeals.size();
        } else {
            emptyMonthCooldownMap.put(cityMonthKey, System.currentTimeMillis());
            logger.info("{} ({}) için hiçbir açık kaynakta henüz menü yayınlanmamış (15 dk bekleme önbelleğine alındı).",
                    cityName, yearMonth);
            return 0;
        }
    }

    /**
     * Kullanıcı tek bir günü (Bugün, Yarın, ◀️ Önceki Gün / Sonraki Gün ▶️) görüntülediğinde çalışır.
     * Veritabanında eksik öğün varsa diğer kaynaklardan anında tamamlar; hiçbir sitede yayınlanmamış illerde
     * 15 dakikalık soğuma önbelleği sayesinde kullanıcıyı her tıklamada bekletmez.
     */
    public List<Meal> ensureMealsForDateAndCity(LocalDate date, int cityId) {
        YearMonth ym = YearMonth.from(date);
        String cityMonthKey = cityId + ":" + ym;

        List<Meal> monthMeals = mealService.getMealsByDateRangeAndCity(ym.atDay(1), ym.atEndOfMonth(), cityId);
        if (monthMeals.isEmpty()) {
            Long lastEmptyAttempt = emptyMonthCooldownMap.get(cityMonthKey);
            boolean onCooldown = lastEmptyAttempt != null
                    && (System.currentTimeMillis() - lastEmptyAttempt) < EMPTY_CITY_COOLDOWN_MS;
            if (!onCooldown) {
                syncCityMenu(cityId, ym);
            }
        }

        List<Meal> existing = mealService.getMealsByDateAndCity(date, cityId);
        String vKey = dayVerifyKey(cityId, date);

        // Eğer bu gün daha önce tam doğrulandıysa ve her 2 öğün de mevcutsa anında dön
        if (detailVerifiedDays.contains(vKey) && existing.size() >= 2) {
            return existing;
        }

        // Eğer tüm ay hiçbir kaynakta yoksa ve soğuma süresindeysek tekil sorgularla da kullanıcıyı bekletme
        Long lastEmptyAttempt = emptyMonthCooldownMap.get(cityMonthKey);
        if (existing.isEmpty() && lastEmptyAttempt != null
                && (System.currentTimeMillis() - lastEmptyAttempt) < EMPTY_CITY_COOLDOWN_MS) {
            return existing;
        }

        Map<String, Meal> dayMap = new LinkedHashMap<>();
        for (Meal m : existing) {
            if (MealValidator.isValidMeal(m)) {
                dayMap.put(mealKey(m.getDate(), m.getMealType()), m);
            }
        }

        crossVerifySingleDate(cityId, date, dayMap);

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

    private void crossVerifySingleDate(int cityId, LocalDate date, Map<String, Meal> targetMap) {
        // 1) kykmenu.com.tr günlük JSON API (eksik öğün varsa veya zenginleştirme için)
        List<Meal> kykMenuTrMeals = kykMenuComTrScraper.scrapeDayMeals(cityId, date);
        mergeAllValid(targetMap, kykMenuTrMeals);

        // 2) kepce.org REST API (ön filtreli)
        List<Meal> kepceMeals = kepceApiScraper.scrapeDayMeals(cityId, date);
        mergeAllValid(targetMap, kepceMeals);

        // 3) yurtmenu.net
        List<Meal> ymNetMeals = yurtMenuNetScraper.scrapeDayMeals(cityId, date);
        mergeAllValid(targetMap, ymNetMeals);

        // 4) kykyurtmenu.com (yalnızca devre kesici kapalıysa)
        if (!kykYurtMenuScraper.isCircuitOpen()) {
            Meal detailBf = kykYurtMenuScraper.scrapeSingleDayMeal(cityId, date, 0);
            if (MealValidator.isValidMeal(detailBf)) putOrMerge(targetMap, detailBf);

            Meal detailDn = kykYurtMenuScraper.scrapeSingleDayMeal(cityId, date, 1);
            if (MealValidator.isValidMeal(detailDn)) putOrMerge(targetMap, detailDn);
        }

        // 5) Hala eksik öğün kaldıysa GitHub JSON yedeğine bak
        if (!hasBothMealsForDate(targetMap, date)) {
            List<Meal> ghMeals = kykGitHubApiScraper.scrapeDayMeals(cityId, date);
            for (Meal m : ghMeals) {
                if (MealValidator.isValidMeal(m)) {
                    targetMap.putIfAbsent(mealKey(m.getDate(), m.getMealType()), m);
                }
            }
        }
    }

    private void mergeAllValid(Map<String, Meal> map, List<Meal> candidates) {
        if (candidates == null || candidates.isEmpty()) return;
        for (Meal m : candidates) {
            if (MealValidator.isValidMeal(m)) {
                putOrMerge(map, m);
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
     * İki farklı kaynaktan gelen aynı gün ve öğüne ait menüyü YEMEK BAZINDA (1., 2., 3., 4. kap) karşılaştırır;
     * eksik kalan kabı veya alternatifleri ("/" ile ayrılmış) daha zengin olan kaynakla tamamlar.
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

        int slashCountA = countChar(cleanA, '/');
        int slashCountB = countChar(cleanB, '/');

        // Daha fazla alternatif yemek ("/" ile ayrılmış) barındıran ismi tercih et
        if (slashCountB > slashCountA) return cleanB;
        if (slashCountA > slashCountB) return cleanA;

        // Eşit alternatif sayısında daha açıklayıcı/tam olanı seç
        if (cleanB.length() > cleanA.length()) return cleanB;
        return cleanA;
    }

    private int countChar(String s, char ch) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == ch) count++;
        }
        return count;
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
