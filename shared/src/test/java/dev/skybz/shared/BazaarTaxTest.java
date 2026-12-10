package dev.skybz.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.skybz.shared.market.BazaarTax;
import org.junit.jupiter.api.Test;

class BazaarTaxTest {
    @Test
    void ratesAndSlotsFollowBazaarFlipperLevels() {
        assertThat(BazaarTax.NONE.rate()).isEqualTo(0.0125);
        assertThat(BazaarTax.FLIPPER_I.rate()).isEqualTo(0.01125);
        assertThat(BazaarTax.FLIPPER_II.rate()).isEqualTo(0.01);
        assertThat(BazaarTax.NONE.orderSlots()).isEqualTo(14);
        assertThat(BazaarTax.FLIPPER_I.orderSlots()).isEqualTo(21);
        assertThat(BazaarTax.FLIPPER_II.orderSlots()).isEqualTo(28);
    }

    @Test
    void netPerItemTakesTaxFromTheSaleOnly() {
        // Buy at 1260.3, sell at 1379.2 with 1.25% tax: 1379.2 * 0.9875 - 1260.3 = 101.66
        assertThat(BazaarTax.NONE.netPerItem(1260.3, 1379.2)).isCloseTo(101.66, within(1e-6));
        // A 1% spread is a loss at 1.25% tax.
        assertThat(BazaarTax.NONE.netPerItem(100, 101)).isNegative();
    }

    @Test
    void pricesSnapToTheTenthCoinGrid() {
        assertThat(BazaarTax.toTick(1260.2 + 0.1)).isEqualTo(1260.3);
        assertThat(BazaarTax.toTick(0.30000000000000004)).isEqualTo(0.3);
    }
}
