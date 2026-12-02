package com.kyk.mealtracker;

import com.kyk.mealtracker.entity.Meal;
import com.kyk.mealtracker.services.KepceApiScraperService;
import com.kyk.mealtracker.services.KykMenuComTrScraperService;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ScraperUnitTest {

    @Test
    @Disabled("Canlı ağ testi - manuel doğrulama için çalıştırılır")
    public void testOpenJsonSourcesAdanaAndIstanbul() {
        KykMenuComTrScraperService kykMenuTr = new KykMenuComTrScraperService();
        KepceApiScraperService kepceApi = new KepceApiScraperService();

        YearMonth dec2026 = YearMonth.of(2026, 12);
        LocalDate dec2 = LocalDate.of(2026, 12, 2);

        long t0 = System.currentTimeMillis();
        // 1. Adana (Plaka 1) - kykmenu.com.tr tek istekte aylık çekim (Coolify dostu, Cloudflare yok!)
        List<Meal> adanaMeals = kykMenuTr.scrapeMonthlyMenu(1, dec2026);
        long t1 = System.currentTimeMillis();

        System.out.printf("[TEST] Adana (kykmenu.com.tr) %d ms içinde %d öğün çekildi!%n", (t1 - t0), adanaMeals.size());
        adanaMeals.stream().limit(6).forEach(m ->
                System.out.printf("  Adana %s (%s): [1] %s (%s) | [2] %s (%s) | [3] %s (%s) | [4] %s (%s) => Toplam=%s kcal%n",
                        m.getDate(), m.getMealType() == 0 ? "Kahvaltı" : "Akşam",
                        m.getFirst(), m.getFirstCalories(),
                        m.getSecond(), m.getSecondCalories(),
                        m.getThird(), m.getThirdCalories(),
                        m.getFourth(), m.getFourthCalories(),
                        m.getTotalCalories())
        );
        assertFalse(adanaMeals.isEmpty(), "Adana Aralık 2026 menüsü kykmenu.com.tr üzerinden gelmeli!");

        // 2. Yayınlanmamış ilde (Afyonkarahisar=3) kepce.org ön filtresi 0 istekte anında boş dönmeli
        long t2 = System.currentTimeMillis();
        List<Meal> afyonKepce = kepceApi.scrapeDayMeals(3, dec2);
        List<Meal> afyonMenuTr = kykMenuTr.scrapeMonthlyMenu(3, dec2026);
        long t3 = System.currentTimeMillis();
        System.out.printf("[TEST] Afyonkarahisar boş ön-filtre süresi: %d ms (kepce=%d, menuTr=%d)%n",
                (t3 - t2), afyonKepce.size(), afyonMenuTr.size());
        assertEquals(0, afyonKepce.size());

        // 3. İstanbul (Plaka 34) - kepce.org REST API canlı çekim
        List<Meal> istKepce = kepceApi.scrapeDayMeals(34, dec2);
        System.out.println("[TEST] İstanbul (kepce.org) 2 Aralık öğün sayısı: " + istKepce.size());
        istKepce.forEach(m ->
                System.out.printf("  İstanbul Kepçe %s (%s): [1] %s | [2] %s | [3] %s | [4] %s => %s kcal%n",
                        m.getDate(), m.getMealType() == 0 ? "Kahvaltı" : "Akşam",
                        m.getFirst(), m.getSecond(), m.getThird(), m.getFourth(), m.getTotalCalories())
        );
        assertTrue(istKepce.size() >= 2, "İstanbul 2 Aralık için Kepçe'den hem kahvaltı hem akşam gelmeli!");
    }
}
