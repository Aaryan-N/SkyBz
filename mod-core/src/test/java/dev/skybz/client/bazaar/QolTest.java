package dev.skybz.client.bazaar;

import static org.assertj.core.api.Assertions.assertThat;

import dev.skybz.client.config.ClientConfig.PriceAlert;
import dev.skybz.client.net.Book;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class QolTest {
    private static Book book(long at, double bid, double ask) {
        return new Book(at, Map.of("ENCHANTED_COAL", new Book.Product("ENCHANTED_COAL", "Enchanted Coal", new Book.Level(bid, 1, 640),
                new Book.Level(bid - 1, 1, 64), new Book.Level(ask, 1, 320), new Book.Level(ask + 1, 1, 64), 900, 1200)));
    }

    private static PriceAlert alert(String side, boolean above, double price, boolean repeat) {
        PriceAlert a = new PriceAlert();
        a.productId = "ENCHANTED_COAL";
        a.side = side;
        a.above = above;
        a.price = price;
        a.repeat = repeat;
        return a;
    }

    @Test
    void aOneShotAlertFiresOnceAndIsDone() {
        PriceAlerts alerts = new PriceAlerts();
        PriceAlert a = alert("buy", false, 120, false);
        assertThat(alerts.check(List.of(a), book(1, 100, 130), 1)).isEmpty();
        var fired = alerts.check(List.of(a), book(2, 100, 119), 2);
        assertThat(fired).hasSize(1);
        assertThat(fired.get(0).text()).contains("Enchanted Coal").contains("Instant buy fell to");
        assertThat(a.done).isTrue();
        assertThat(alerts.check(List.of(a), book(3, 100, 110), 3)).isEmpty();
        assertThat(alerts.inbox()).hasSize(1);
    }

    @Test
    void aRepeatingAlertRearmsOnlyAfterThePriceMovesBack() {
        PriceAlerts alerts = new PriceAlerts();
        PriceAlert a = alert("sell", true, 100, true);
        assertThat(alerts.check(List.of(a), book(1, 101, 130), 1)).hasSize(1);
        assertThat(alerts.check(List.of(a), book(2, 102, 130), 2)).isEmpty();
        assertThat(alerts.check(List.of(a), book(3, 99, 130), 3)).isEmpty();
        assertThat(alerts.check(List.of(a), book(4, 100, 130), 4)).hasSize(1);
        // The same book twice is checked once.
        assertThat(alerts.check(List.of(a), book(4, 90, 130), 5)).isEmpty();
    }

    @Test
    void instantSellsNeedSeveralClicksWhenTheyAreWorthIt() {
        ClickGuard g = new ClickGuard();
        List<String> lore = List.of("You earn: 2,500,000 coins");
        assertThat(g.click(13, "Sell Instantly", lore, 3, 1_000_000, 0)).isEqualTo(2);
        assertThat(g.click(13, "Sell Instantly", lore, 3, 1_000_000, 500)).isEqualTo(1);
        assertThat(g.click(13, "Sell Instantly", lore, 3, 1_000_000, 900)).isNull();
        // Too slow: the count starts over.
        assertThat(g.click(13, "Sell Instantly", lore, 3, 1_000_000, 1_000)).isEqualTo(2);
        assertThat(g.click(13, "Sell Instantly", lore, 3, 1_000_000, 4_000)).isEqualTo(2);
        // Small trades and other buttons go straight through.
        assertThat(g.click(13, "Sell Instantly", List.of("You earn: 5,000 coins"), 3, 1_000_000, 5_000)).isNull();
        assertThat(g.click(15, "Create Sell Offer", lore, 3, 1_000_000, 5_000)).isNull();
        assertThat(ClickGuard.guarded("Sell Inventory Now")).isTrue();
        assertThat(ClickGuard.guarded("Sell Sacks Now")).isTrue();
    }

    @Test
    void chatCleanupHidesOnlyWhatItShould() {
        assertThat(ChatFilter.hide("[Bazaar] Submitting buy order...", true, false)).isTrue();
        assertThat(ChatFilter.hide("[Bazaar] Submitting buy order...", false, false)).isFalse();
        assertThat(ChatFilter.hide("[Bazaar] Buy Order Setup! 64x Coal for 640 coins.", true, true)).isFalse();
        assertThat(ChatFilter.hide("You have 3 materials stashed away!", false, true)).isTrue();
        assertThat(ChatFilter.hide("You have 3 materials stashed away!", true, false)).isFalse();
        assertThat(ChatFilter.hide(">>> CLICK HERE to pick them up! <<<", false, true)).isTrue();
        // The first overflow message always shows.
        assertThat(ChatFilter.hide("One or more items didn't fit in your inventory and were added to your material stash! Click here to pick them up!",
                true, true)).isFalse();
    }

    @Test
    void linksPointAtTheProduct() {
        assertThat(Links.url("Coflnet", "ENCHANTED_COAL")).isEqualTo("https://sky.coflnet.com/item/ENCHANTED_COAL");
        assertThat(Links.url("skyblock.bz", "ENCHANTED_COAL")).isEqualTo("https://www.skyblock.bz/product/ENCHANTED_COAL");
        assertThat(Links.url("skyblock.finance", "ENCHANTED_COAL")).isEqualTo("https://skyblock.finance/items/ENCHANTED_COAL");
    }
}
