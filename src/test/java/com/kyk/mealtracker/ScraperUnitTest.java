package com.kyk.mealtracker;

import com.kyk.mealtracker.entity.Meal;
import com.kyk.mealtracker.services.KykGitHubApiScraperService;
import com.kyk.mealtracker.services.KykYemekComScraperService;
import com.kyk.mealtracker.services.KykYurtMenuScraperService;
import com.kyk.mealtracker.services.YurtMenuNetScraperService;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;

public class ScraperUnitTest {

    @Test
    @Disabled("Canlı ağ testi - manuel doğrulama için çalıştırılır")
    public void testDecember2026AdanaAndIstanbulScraping() {
        KykYurtMenuScraperService yurtMenuScraper = new KykYurtMenuScraperService();
        KykYemekComScraperService yemekComScraper = new KykYemekComScraperService();
        YurtMenuNetScraperService yurtMenuNetScraper = new YurtMenuNetScraperService();
        KykGitHubApiScraperService gitHubApiScraper = new KykGitHubApiScraperService();

        YearMonth dec2026 = YearMonth.of(2026, 12);
        LocalDate dec1 = LocalDate.of(2026, 12, 1);

        // 1. Adana (Plaka 1) - Aralık 2026 testi
        List<Meal> adanaMeals = yurtMenuScraper.scrapeMonthlyMenu(1, dec2026);
        System.out.println("[TEST] Adana (kykyurtmenu.com) Aralık 2026 çekilen öğün sayısı: " + adanaMeals.size());
        adanaMeals.stream().limit(6).forEach(m ->
                System.out.printf("  Adana %s (%s): 1=%s | 2=%s | 3=%s | 4=%s | Toplam=%s kcal%n",
                        m.getDate(), m.getMealType() == 0 ? "Kahvaltı" : "Akşam",
                        m.getFirst(), m.getSecond(), m.getThird(), m.getFourth(), m.getTotalCalories())
        );
        assertFalse(adanaMeals.isEmpty(), "Adana Aralık 2026 menüsü boş olmamalı!");

        // 2. İstanbul (Plaka 34) - Çoklu kaynak testi
        List<Meal> istYemekCom = yemekComScraper.scrapeMonthlyMenu(34, dec2026);
        List<Meal> istYurtMenuNet = yurtMenuNetScraper.scrapeDayMeals(34, dec1);
        List<Meal> istGitHub = gitHubApiScraper.scrapeDayMeals(34, dec1);
        System.out.printf("[TEST] İstanbul Aralık 2026 -> kykyemek.com=%d, yurtmenu.net(1 Ara)=%d, githubJson(1 Ara)=%d%n",
                istYemekCom.size(), istYurtMenuNet.size(), istGitHub.size());
        assertFalse(istYemekCom.isEmpty(), "İstanbul kykyemek.com Aralık 2026 menüsü boş olmamalı!");
    }
}
