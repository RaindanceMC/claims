package de.raindancer.modules.claims.service;

import de.raindancer.core.platform.log.Log;
import de.raindancer.core.platform.log.LogChannel;
import de.raindancer.core.social.economy.DebtKeeper;
import de.raindancer.core.social.economy.Economies;
import de.raindancer.core.social.economy.Economy;
import de.raindancer.core.social.economy.EconomyResult;
import de.raindancer.core.social.economy.Fees;
import de.raindancer.core.social.economy.Money;
import de.raindancer.modules.claims.ClaimSettings;
import de.raindancer.modules.claims.model.Claim;
import de.raindancer.modules.claims.model.UpkeepAccount;
import de.raindancer.modules.claims.model.UpkeepBill;
import de.raindancer.modules.claims.store.ClaimRegistry;
import de.raindancer.modules.claims.store.UpkeepStore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Land costs money to hold: bills each owner for the chunks they hold, remembers what they owe, and tells
 * Core about it so the economy collects from their income.
 *
 * <p>The owner is the claim's primary owner; a claim with no owner is server land and is never billed. All
 * of an owner's claims count together, so the bill is progressive — see {@link UpkeepBill}.
 *
 * <h2>No double charging</h2>
 * Everything about one owner happens under that owner's lock, and the next due time is written to disk
 * <em>before</em> the money is asked for. A crash in between loses one bill; it can never charge twice.
 *
 * <h2>A guild may pay</h2>
 * A claim given to a guild can have the guild pay its upkeep from the guild's bank ({@link Claim#groupPaysUpkeep}).
 * The owner's bill stays what it would be — still counted over all their land — and the guild pays the part its
 * claims add. A guild that cannot pay leaves its part to the owner.
 *
 * <h2>Nothing is ever deleted</h2>
 * Unpaid upkeep becomes a debt. It blocks making and growing claims, and — only when the server chose a number
 * of days — stops a claim protecting until it is paid. The claim itself stays.
 */
public final class UpkeepService implements IClaimService, DebtKeeper {

    private static final String SOURCE = "claims.upkeep";
    private static final String REASON = "Claim upkeep";
    private static final long DAY = 86_400_000L;
    private static final LogChannel log = Log.of("claims");

    public enum Outcome { NOT_DUE, PAID, ARREARS, UNAVAILABLE }

    /** What settling one owner came to. */
    public record Billing(UUID owner, Outcome outcome, Money amount) {
    }

    /** What paying arrears came to; {@code refusal} is null when something was paid. */
    public record Payment(Money paid, Money left, EconomyResult.Outcome refusal) {
    }

    /**
     * The next bill taken apart.
     *
     * @param chunks     chunks held, all claims together
     * @param claims     number of claims held
     * @param land       the per-chunk part (grows with total land)
     * @param perClaim   the per-claim part (each claim's fee grows with its own size)
     * @param payPercent what this owner pays of the sum: the operators' percent, or 100
     * @param total      what is billed, before the economy's price level
     */
    public record Parts(int chunks, int claims, Money land, Money perClaim, double payPercent, Money total) {
        public Money subtotal() {
            return land.plus(perClaim);
        }

        public boolean discounted() {
            return payPercent < 100.0D;
        }
    }

    /** One owner's standing for the admin's overview; {@code bill} is after the price level. */
    public record Standing(UUID owner, Parts parts, Money bill, Money owed, Optional<Long> nextDue, boolean lapsed) {
    }

    /** All owners together: how many, what one round of bills comes to, and what is unpaid. */
    public record Totals(int owners, Money bills, Money owed) {
    }

    private final ClaimRegistry claims;
    private final UpkeepStore store;
    private final LongSupplier clock;
    private volatile ClaimSettings settings;
    private final Map<UUID, UpkeepAccount> accounts = new ConcurrentHashMap<>();
    private final Map<UUID, Object> locks = new ConcurrentHashMap<>();
    private volatile Predicate<UUID> discount = who -> false;
    private volatile Executor later = Runnable::run;
    private final AtomicBoolean unsaved = new AtomicBoolean();
    private final Object saving = new Object();

    public UpkeepService(ClaimRegistry claims, UpkeepStore store, ClaimSettings settings, LongSupplier clock) {
        this.claims = claims;
        this.store = store;
        this.settings = settings;
        this.clock = clock;
        accounts.putAll(store.load());
    }

    /** Where the accounts are written when a debt is paid off: every write is all of them, so never where it is earned. */
    public void writeOn(Executor threads) {
        this.later = threads;
    }

    /** Writes what is still waiting to be written. For the way down. */
    public void flush() {
        if (unsaved.compareAndSet(true, false)) {
            save();
        }
    }

    @Override
    public void settings(ClaimSettings settings) {
        this.settings = settings;
    }

    @Override
    public String describe() {
        return "billing owners for the land they hold";
    }

    public boolean enabled() {
        return settings.upkeepEnabled();
    }

    // ------------------------------------------------------------ what is owed

    public int chunksHeld(UUID owner) {
        int chunks = 0;
        for (Claim claim : claims.all()) {
            if (owner.equals(claim.primaryOwner())) {
                chunks += claim.shape().coveredChunkKeys().size();
            }
        }
        return chunks;
    }

    /** Who pays the operators' percent instead of the full bill: operators, and holders of the discount node. */
    public void discount(Predicate<UUID> discount) {
        this.discount = discount == null ? who -> false : discount;
    }

    /** What the next bill would be, before the price level — what the owner can expect to see. */
    public Money billFor(UUID owner) {
        return partsFor(owner).total();
    }

    /** The next bill and what it is made of. */
    public Parts partsFor(UUID owner) {
        return partsFor(owner, claim -> true);
    }

    private Parts partsFor(UUID owner, Predicate<Claim> counted) {
        ClaimSettings now = settings;
        List<Integer> sizes = new ArrayList<>();
        int chunks = 0;
        for (Claim claim : claims.all()) {
            if (owner.equals(claim.primaryOwner()) && counted.test(claim)) {
                int covered = claim.shape().coveredChunkKeys().size();
                sizes.add(Math.max(1, covered));
                chunks += covered;
            }
        }
        Money land = UpkeepBill.of(now.upkeepPerChunkAmount(), now.upkeepGrowthPercent(), chunks);
        Money perClaim = UpkeepBill.claimFees(now.upkeepPerClaimAmount(), now.upkeepPerClaimAreaPercent(), sizes);
        double percent = discount.test(owner) ? Math.max(0.0D, Math.min(100.0D, now.upkeepOperatorsPayPercent()))
                : 100.0D;
        Money total = UpkeepBill.discounted(land.plus(perClaim), percent);
        return new Parts(chunks, sizes.size(), land, perClaim, percent, total);
    }

    /**
     * What the guilds pay of this owner's bill, by guild, before the price level: together the part their claims
     * add to the bill, split between several guilds by their chunks. Empty when no guild pays for any.
     */
    public Map<String, Money> guildShares(UUID owner) {
        Map<String, Integer> chunksOf = new java.util.TreeMap<>();
        for (Claim claim : claims.all()) {
            if (owner.equals(claim.primaryOwner()) && claim.groupPaysUpkeep()) {
                chunksOf.merge(claim.group().orElseThrow(), claim.shape().coveredChunkKeys().size(), Integer::sum);
            }
        }
        Map<String, Money> shares = new java.util.LinkedHashMap<>();
        if (chunksOf.isEmpty()) {
            return shares;
        }
        long guilds = billFor(owner).minor() - partsFor(owner, claim -> !claim.groupPaysUpkeep()).total().minor();
        long allChunks = Math.max(1, chunksOf.values().stream().mapToLong(Integer::longValue).sum());
        long left = Math.max(0L, guilds);
        int index = 0;
        for (Map.Entry<String, Integer> each : chunksOf.entrySet()) {
            long share = ++index == chunksOf.size() ? left : Math.max(0L, guilds) * each.getValue() / allChunks;
            left -= share;
            if (share > 0) {
                shares.put(each.getKey(), Money.of(share));
            }
        }
        return shares;
    }

    /** The bill as it would actually be charged, after the economy's price level. */
    public Money quotedBillFor(UUID owner) {
        return Fees.quote(SOURCE, billFor(owner));
    }

    public UpkeepAccount account(UUID owner) {
        return accounts.getOrDefault(owner, new UpkeepAccount(0L, 0L, 0L));
    }

    public Optional<Long> nextDue(UUID owner) {
        UpkeepAccount account = accounts.get(owner);
        return account == null ? Optional.empty() : Optional.of(account.nextDue());
    }

    /** Unpaid upkeep. Zero while upkeep is switched off: an old debt is kept but not enforced or collected. */
    @Override
    public Money owed(UUID who) {
        return enabled() ? Money.of(account(who).owed()) : Money.ZERO;
    }

    public boolean inArrears(UUID who) {
        return owed(who).isPositive();
    }

    // ------------------------------------------------------------ billing

    /**
     * Bills everyone who is due; returns only the ones something happened to. Writes the accounts and asks guilds'
     * banks: off the server's threads.
     */
    public List<Billing> settleAll() {
        if (!enabled()) {
            return new ArrayList<>();
        }
        List<Billing> happened = bill(owners());
        happened.removeIf(billing -> billing.outcome() == Outcome.NOT_DUE);
        refreshProtection();
        return happened;
    }

    /** Everyone who holds land, in no particular order; server land has no owner and is not among them. */
    public Set<UUID> owners() {
        Set<UUID> owners = new LinkedHashSet<>();
        for (Claim claim : claims.all()) {
            if (claim.primaryOwner() != null) {
                owners.add(claim.primaryOwner());
            }
        }
        return owners;
    }

    /**
     * Bills these owners now instead of when they are due, skipping any first-sight grace; their next bill is a
     * full period from now. Owners without land are skipped. Returns what happened to the ones billed.
     */
    public List<Billing> billNow(Collection<UUID> owners) {
        if (!enabled()) {
            return new ArrayList<>();
        }
        Set<UUID> now = new LinkedHashSet<>(owners);
        now.retainAll(owners());
        // Due now, through the same way as the timer: the due time is written before the money is asked for, so
        // this can no more charge twice than a regular bill can.
        now.forEach(owner -> dueAt(owner, clock.getAsLong()));
        List<Billing> billed = bill(now);
        refreshProtection();
        return billed;
    }

    public List<Billing> billEveryoneNow() {
        return billNow(owners());
    }

    // ------------------------------------------------------------ overview

    /** Every owner holding land, the dearest bill first. */
    public List<Standing> standings() {
        List<Standing> standings = new ArrayList<>();
        for (UUID owner : owners()) {
            Parts parts = partsFor(owner);
            standings.add(new Standing(owner, parts, Fees.quote(SOURCE, parts.total()), owed(owner),
                    nextDue(owner), lapsed(owner)));
        }
        standings.sort(java.util.Comparator.comparing((Standing each) -> each.bill().minor()).reversed()
                .thenComparing(each -> each.owner().toString()));
        return standings;
    }

    public Totals totals() {
        Money bills = Money.ZERO;
        Money owed = Money.ZERO;
        List<Standing> all = standings();
        for (Standing each : all) {
            bills = bills.plus(each.bill());
            owed = owed.plus(each.owed());
        }
        return new Totals(all.size(), bills, owed);
    }

    public Billing settle(UUID owner) {
        return enabled() ? bill(List.of(owner)).getFirst() : new Billing(owner, Outcome.NOT_DUE, Money.ZERO);
    }

    /** A bill to be collected: when it had been due, how much it is, and the guilds' part of that. */
    private record Due(long since, Money bill, Map<String, Money> shares) {
    }

    /**
     * Bills whoever of these is due, in one round: everybody's next due time is moved on and written once, before
     * anybody's money is asked for, so a crash can cost a bill but never charge one twice. What is owed after that
     * is written once more.
     */
    private List<Billing> bill(Collection<UUID> owners) {
        Map<UUID, Due> due = new LinkedHashMap<>();
        boolean moved = false;
        for (UUID owner : owners) {
            synchronized (lockOf(owner)) {
                long now = clock.getAsLong();
                UpkeepAccount account = accounts.get(owner);
                if (account != null && now < account.nextDue()) {
                    continue;
                }
                // Seen for the first time: a full period of grace, so turning upkeep on does not send a bill to
                // everybody in the same minute.
                Money bill = account == null ? Money.ZERO : billFor(owner);
                if (bill.isPositive()) {
                    due.put(owner, new Due(account.nextDue(), bill, guildShares(owner)));
                }
                dueAt(owner, now + settings.upkeepPeriodMillis());
                moved = true;
            }
        }
        if (moved) {
            save();
        }
        List<Billing> billed = new ArrayList<>();
        boolean changed = false;
        for (UUID owner : owners) {
            Due bill = due.get(owner);
            if (bill == null) {
                billed.add(new Billing(owner, Outcome.NOT_DUE, Money.ZERO));
                continue;
            }
            try {
                Billing billing = collect(owner, bill);
                changed |= billing.outcome() != Outcome.PAID;
                billed.add(billing);
            } catch (RuntimeException failed) {
                // Whether they were charged is anybody's guess: this bill is dropped, the others go on.
                log.error(failed, "Billing {} for their land failed; they are billed again next time.", owner);
            }
        }
        if (changed) {
            save();
        }
        return billed;
    }

    private void dueAt(UUID owner, long when) {
        accounts.compute(owner, (who, account) -> account == null ? new UpkeepAccount(when, 0L, 0L)
                : new UpkeepAccount(when, account.owed(), account.since()));
    }

    private Billing collect(UUID owner, Due due) {
        synchronized (lockOf(owner)) {
            Money ownPart = due.bill();
            for (Money share : due.shares().values()) {
                ownPart = ownPart.minus(share);
            }
            Money paid = Money.ZERO;
            Money missed = Money.ZERO;
            if (ownPart.isPositive()) {
                EconomyResult result = Fees.charge(owner, ownPart, REASON, SOURCE);
                if (result.outcome() == EconomyResult.Outcome.UNAVAILABLE) {
                    // No economy (yet) or it is down: ask again next time rather than turning it into a debt.
                    // Nobody has been charged yet, the guilds are asked only after this.
                    dueAt(owner, due.since());
                    return new Billing(owner, Outcome.UNAVAILABLE, Money.ZERO);
                }
                if (result.succeeded()) {
                    paid = paid.plus(result.amount());
                } else {
                    missed = missed.plus(Fees.quote(SOURCE, ownPart));
                }
            }
            for (Map.Entry<String, Money> share : due.shares().entrySet()) {
                Money quoted = Fees.quote(SOURCE, share.getValue());
                if (de.raindancer.core.social.team.Groups.pay(share.getKey(), quoted, REASON)) {
                    paid = paid.plus(quoted);
                    continue;
                }
                EconomyResult fallback = Fees.charge(owner, share.getValue(), REASON, SOURCE);
                if (fallback.succeeded()) {
                    paid = paid.plus(fallback.amount());
                } else {
                    missed = missed.plus(quoted);
                }
            }
            if (!missed.isPositive()) {
                return new Billing(owner, Outcome.PAID, paid);
            }
            UpkeepAccount account = account(owner);
            long since = account.since() > 0 ? account.since() : clock.getAsLong();
            accounts.put(owner, new UpkeepAccount(account.nextDue(), Math.addExact(account.owed(), missed.minor()), since));
            return new Billing(owner, Outcome.ARREARS, missed);
        }
    }

    // ------------------------------------------------------------ paying

    /** The owner pays their arrears themselves, as much as they can afford of it. */
    public Payment pay(UUID owner) {
        synchronized (lockOf(owner)) {
            UpkeepAccount account = accounts.get(owner);
            Money owing = account == null ? Money.ZERO : Money.of(account.owed());
            if (!owing.isPositive()) {
                return new Payment(Money.ZERO, Money.ZERO, null);
            }
            Optional<Economy> economy = Economies.current();
            if (economy.isEmpty()) {
                return new Payment(Money.ZERO, owing, EconomyResult.Outcome.UNAVAILABLE);
            }
            Money amount = owing.min(economy.get().balance(owner));
            if (!amount.isPositive()) {
                return new Payment(Money.ZERO, owing, EconomyResult.Outcome.NOT_ENOUGH);
            }
            EconomyResult result = economy.get().withdraw(owner, amount, REASON, SOURCE);
            if (!result.succeeded()) {
                return new Payment(Money.ZERO, owing, result.outcome());
            }
            Money left = reduce(owner, amount);
            refreshProtection(owner);
            return new Payment(amount, left, null);
        }
    }

    /** Pays what is owed and says how it went; the one wording for the command and the screen. */
    public void payAndTell(org.bukkit.entity.Player player, de.raindancer.core.ui.messages.Messages messages) {
        Money owing = owed(player.getUniqueId());
        if (!owing.isPositive()) {
            messages.send(player, "upkeep.nothing-owed");
            return;
        }
        Payment payment = pay(player.getUniqueId());
        if (payment.refusal() == EconomyResult.Outcome.UNAVAILABLE) {
            messages.send(player, "upkeep.no-economy");
        } else if (!payment.paid().isPositive()) {
            messages.send(player, "upkeep.cannot-pay", "owed", Fees.format(owing));
        } else if (payment.left().isPositive()) {
            messages.send(player, "upkeep.paid-part",
                    "paid", Fees.format(payment.paid()), "left", Fees.format(payment.left()));
        } else {
            messages.send(player, "upkeep.paid-all", "paid", Fees.format(payment.paid()));
        }
    }

    /** Core took {@code amount} from {@code who}'s income toward what they owe; this is how much it settled. */
    @Override
    public Money paid(UUID who, Money amount) {
        if (!enabled() || amount == null || !amount.isPositive()) {
            return Money.ZERO;
        }
        synchronized (lockOf(who)) {
            Money owing = Money.of(account(who).owed());
            Money settled = owing.min(amount);
            if (settled.isPositive()) {
                reduce(who, settled);
                refreshProtection(who);
            }
            return settled;
        }
    }

    private Money reduce(UUID owner, Money amount) {
        UpkeepAccount account = account(owner);
        long left = Math.max(0L, account.owed() - amount.minor());
        accounts.put(owner, new UpkeepAccount(account.nextDue(), left, left == 0 ? 0L : account.since()));
        if (unsaved.compareAndSet(false, true)) {
            later.execute(this::flush);
        }
        return Money.of(left);
    }

    // ------------------------------------------------------------ protection

    /** Whether this owner's claims have gone unprotected for unpaid upkeep. */
    public boolean lapsed(UUID owner) {
        int days = settings.upkeepLiftProtectionAfterDays();
        UpkeepAccount account = account(owner);
        return enabled() && days > 0 && account.owed() > 0 && account.since() > 0
                && clock.getAsLong() - account.since() >= days * DAY;
    }

    public void refreshProtection() {
        Map<UUID, Boolean> verdicts = new HashMap<>();
        for (Claim claim : claims.all()) {
            UUID owner = claim.primaryOwner();
            claim.lapsed(owner != null && verdicts.computeIfAbsent(owner, this::lapsed));
        }
    }

    private void refreshProtection(UUID owner) {
        boolean lapsed = lapsed(owner);
        for (Claim claim : claims.all()) {
            if (owner.equals(claim.primaryOwner())) {
                claim.lapsed(lapsed);
            }
        }
    }

    // ------------------------------------------------------------ state

    private Object lockOf(UUID owner) {
        return locks.computeIfAbsent(owner, key -> new Object());
    }

    private void save() {
        // Copied and written in one step: a slower writer must not put an older copy over a newer one.
        synchronized (saving) {
            if (!store.save(Map.copyOf(accounts))) {
                log.error("Could not write upkeep.yml; the schedule and arrears are right in memory but a restart "
                        + "would forget them.");
            }
        }
    }
}
