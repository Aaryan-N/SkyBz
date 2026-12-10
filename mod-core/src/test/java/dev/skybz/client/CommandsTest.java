package dev.skybz.client;

import static org.assertj.core.api.Assertions.assertThat;

import dev.skybz.client.config.ClientConfig;
import dev.skybz.client.net.Api;
import dev.skybz.client.net.BackendClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommandsTest {
    @TempDir
    Path dir;

    private final FakeBackend fake = new FakeBackend();
    private ClientContext ctx;
    private BackendClient client;
    private Commands commands;

    private void connect(String token) {
        ctx = new ClientContext(dir, () -> "Steve", null);
        // The real client, over the fake backend, reading the context's live settings.
        client = new BackendClient(() -> ctx.settings(), fake);
        ctx = new ClientContext(dir, () -> "Steve", client);
        ctx.config.token = token;
        commands = new Commands(ctx);
    }

    private void poll() {
        client.pollOnce(System.currentTimeMillis());
    }

    @Test
    void killNeedsConfirm() {
        connect("secret-token");
        poll();
        assertThat(commands.run("kill", null)).anyMatch(l -> l.contains("/skybz kill confirm"));
        assertThat(fake.posts()).isEmpty();
        commands.run("kill", "confirm market looks wrong");
        assertThat(fake.posts()).hasSize(1);
        assertThat(fake.posts().get(0).body()).contains("\"action\":\"kill\"").contains("market looks wrong");
        assertThat(ctx.chat).isNotEmpty();
    }

    @Test
    void commandsExplainAMissingToken() {
        connect("");
        poll();
        assertThat(commands.run("start", null)).singleElement().asString().contains("/skybz token");
        assertThat(fake.posts()).isEmpty();
    }

    @Test
    void statusSummarisesTheBackend() {
        connect("secret-token");
        poll();
        List<String> lines = commands.run("status", null);
        assertThat(lines.get(0)).startsWith("STOPPED (paper trading)");
        assertThat(lines).anyMatch(l -> l.startsWith("Equity ")).anyMatch(l -> l.contains("open flips"));
    }

    @Test
    void tokenIsSavedApartFromTheSettings() throws Exception {
        connect("");
        commands.run("token", "  new-token  ");
        commands.run("url", "localhost:9000");
        assertThat(Files.readString(dir.resolve("config.json"))).doesNotContain("new-token").contains("localhost:9000");
        assertThat(Files.readString(dir.resolve("credentials.json"))).contains("new-token");
        ClientConfig again = ClientConfig.load(dir);
        assertThat(again.token).isEqualTo("new-token");
        assertThat(again.backendUrl).isEqualTo("localhost:9000");
        assertThat(commands.run("url", "not a url!")).singleElement().asString().contains("doesn't look like");
    }

    @Test
    void toastsForSalesAndLossesButNotFillsByDefault() {
        connect("secret-token");
        long now = 1000;
        var sold = ctx.toastFor(new Api.Notice(1, now, "sold", "ENCHANTED_GOLD", "F1", 1234.0, "Flipped"), now);
        assertThat(sold.title()).isEqualTo("Flipped Enchanted Gold");
        assertThat(sold.body()).isEqualTo("+1.2k");
        assertThat(sold.tone()).isEqualTo(ClientContext.Tone.GOOD);
        assertThat(ctx.toastFor(new Api.Notice(2, now, "stopLoss", "WHEAT", "F2", -50.0, "x"), now).tone()).isEqualTo(ClientContext.Tone.BAD);
        assertThat(ctx.toastFor(new Api.Notice(3, now, "filled", "WHEAT", "F2", null, "x"), now)).isNull();
        ctx.config.toastFills = true;
        assertThat(ctx.toastFor(new Api.Notice(3, now, "filled", "WHEAT", "F2", null, "x"), now)).isNotNull();
    }

    @Test
    void productNames() {
        assertThat(Format.product("ENCHANTED_COPPER_BLOCK")).isEqualTo("Enchanted Copper Block");
        assertThat(Format.product("INK_SACK:3")).isEqualTo("Ink Sack 3");
        assertThat(Format.price(8888.6)).isEqualTo("8,888.6");
        assertThat(Format.price(310000.0)).isEqualTo("310,000");
    }
}
