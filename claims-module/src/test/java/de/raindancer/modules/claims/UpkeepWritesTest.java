package de.raindancer.modules.claims;

import de.raindancer.core.social.economy.Debts;
import de.raindancer.core.social.economy.Economies;
import de.raindancer.core.social.economy.EconomyResult;
import de.raindancer.core.social.economy.Money;
import de.raindancer.modules.claims.model.Claim;
import de.raindancer.modules.claims.model.ClaimShape;
import de.raindancer.modules.claims.model.UpkeepAccount;
import de.raindancer.modules.claims.service.UpkeepService;
import de.raindancer.modules.claims.store.ClaimRegistry;
import de.raindancer.modules.claims.store.UpkeepStore;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/** How often, when and by whom the accounts are written: each write is the whole document, in the database on a network. */
class UpkeepWritesTest {

    private static final long HOUR = 3_600_000L;
    private static final UUID WORLD = UUID.randomUUID();
    private static final int OWNERS = 100;

    @TempDir
    Path folder;

    private final long[] now = {1_000_000_000L};
    private final ClaimRegistry registry = new ClaimRegistry();
    private final List<UUID> owners = new ArrayList<>();
    /** What happened in order: "save" for a write, "take" for money asked for. */
    private final List<String> happened = new ArrayList<>();
    private final List<Map<UUID, UpkeepAccount>> written = new ArrayList<>();
    private final List<Runnable> later = new ArrayList<>();
    private final UpkeepServiceTest.Bank bank = new UpkeepServiceTest.Bank() {
        @Override
        public EconomyResult withdraw(UUID player, Money amount, String reason, String source) {
            happened.add("take");
            return super.withdraw(player, amount, reason, source);
        }
    };
    private UpkeepStore store;
    private UpkeepService service;

    @BeforeEach
    void start() {
        Economies.provide(mock(Plugin.class), bank);
        for (int index = 0; index < OWNERS; index++) {
            UUID owner = UUID.randomUUID();
            owners.add(owner);
            bank.balances.put(owner, 1_000_000L);
            registry.add(new Claim(UUID.randomUUID(), "c" + index, WORLD, "world",
                    ClaimShape.rectangle(index * 32, 0, index * 32 + 15, 15, 0, 128), owner));
        }
        store = spy(new UpkeepStore(folder));
        doAnswer(call -> {
            happened.add("save");
            written.add(call.getArgument(0));
            return call.callRealMethod();
        }).when(store).save(any());
        service = new UpkeepService(registry, store, ClaimSettings.DEFAULTS.withUpkeep("10", 0, 24, 0), () -> now[0]);
        service.writeOn(later::add);
        service.settleAll();
        now[0] += 24 * HOUR;
        happened.clear();
        written.clear();
    }

    @AfterEach
    void reset() {
        Economies.clear();
        Debts.clear();
    }

    @Test
    @DisplayName("everybody due in the same minute is written once before any money is asked for, and once after")
    void oneRound() {
        UUID poor = owners.getFirst();
        bank.balances.put(poor, 0L);

        List<UpkeepService.Billing> billed = service.settleAll();

        assertThat(billed).hasSize(OWNERS);
        assertThat(happened).hasSize(OWNERS + 2).startsWith("save", "take").endsWith("take", "save");
        assertThat(written.getFirst().values()).as("nobody can be billed twice after a crash")
                .allMatch(account -> account.nextDue() == now[0] + 24 * HOUR);
        assertThat(new UpkeepStore(folder).load().get(poor).owed()).isEqualTo(1000);
    }

    @Test
    @DisplayName("nobody due: nothing is written")
    void idle() {
        service.settleAll();
        happened.clear();
        now[0] += HOUR;
        assertThat(service.settleAll()).isEmpty();
        assertThat(happened).isEmpty();
    }

    @Test
    @DisplayName("without an economy the bills are asked again next time, and what was paid off meanwhile stays paid")
    void unavailable() {
        Economies.clear();
        assertThat(service.settleAll()).allMatch(each -> each.outcome() == UpkeepService.Outcome.UNAVAILABLE);
        assertThat(service.nextDue(owners.getFirst())).hasValue(now[0]);
        Economies.provide(mock(Plugin.class), bank);
        assertThat(service.settleAll()).allMatch(each -> each.outcome() == UpkeepService.Outcome.PAID);
    }

    @Test
    @DisplayName("income toward a debt is written elsewhere, once for however much came in")
    void income() {
        UUID poor = owners.getFirst();
        bank.balances.put(poor, 0L);
        service.settleAll();
        happened.clear();

        for (int sale = 0; sale < 20; sale++) {
            service.paid(poor, Money.of(10));
        }
        assertThat(happened).as("on the thread of whoever earned it").isEmpty();
        assertThat(service.owed(poor)).isEqualTo(Money.of(800));

        later.forEach(Runnable::run);
        assertThat(happened).containsExactly("save");
        assertThat(new UpkeepStore(folder).load().get(poor).owed()).isEqualTo(800);
    }

    @Test
    @DisplayName("what is still waiting to be written is written on the way down")
    void flush() {
        UUID poor = owners.getFirst();
        bank.balances.put(poor, 0L);
        service.settleAll();
        service.paid(poor, Money.of(10));
        service.flush();
        assertThat(new UpkeepStore(folder).load().get(poor).owed()).isEqualTo(990);
        happened.clear();
        later.forEach(Runnable::run);
        service.flush();
        assertThat(happened).as("nothing left").isEmpty();
    }
}
