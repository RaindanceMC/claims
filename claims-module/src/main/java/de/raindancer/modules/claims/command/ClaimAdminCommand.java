package de.raindancer.modules.claims.command;

import de.raindancer.core.platform.command.MistypedCommand;
import de.raindancer.modules.claims.model.Claim;
import de.raindancer.modules.claims.model.ClaimNames;
import de.raindancer.modules.claims.ClaimServices;
import de.raindancer.modules.claims.util.Subjects;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * {@code /claimadmin} — the server owner's side.
 *
 * <p>Separate from {@code /claim} on purpose. The old plugin mixed them, so an owner tab-completing their own
 * command was offered {@code purge} and {@code reload}, and every one of those had to check a permission it would
 * usually refuse. Two commands means the admin ones are not in anybody else's way and the tab completion of each
 * is short enough to read.
 */
public final class ClaimAdminCommand implements IClaimCommand {

    @Override
    public String describe() {
        return "land administration for the server owner";
    }


    private static final String ADMIN = "rec.admin";

    private final Supplier<ClaimServices> services;
    private final ServerClaimCommand serverClaims;

    public ClaimAdminCommand(Supplier<ClaimServices> services) {
        this.services = services;
        this.serverClaims = new ServerClaimCommand(services);
    }

    @Override
    public boolean canUse(CommandSender sender) {
        return sender.hasPermission(ADMIN);
    }

    @Override
    public String permission() {
        return ADMIN;
    }

    @Override
    public void execute(CommandSourceStack source, String[] args) {
        CommandSender sender = source.getSender();
        ClaimServices claims = services.get();
        if (args.length == 0) {
            if (sender instanceof Player player) {
                claims.screens().admin(player);
            } else {
                overview(claims, sender);
            }
            return;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "bypass" -> bypass(claims, sender);
            case "overview", "status" -> overview(claims, sender);
            case "flags", "flag" -> flags(claims, sender);
            case "zone" -> zone(claims, sender);
            case "reload" -> reload(claims, sender);
            case "delete" -> delete(claims, sender, args);
            case "transfer" -> transfer(claims, sender, args);
            case "trust" -> trust(claims, sender, args, true);
            case "untrust" -> trust(claims, sender, args, false);
            case "why", "diagnose" -> why(claims, sender);
            case "here", "info" -> here(claims, sender);
            case "alignvisitors" -> alignVisitors(claims, sender);
            case "stick" -> giveStick(claims, sender, args);
            case "save" -> save(claims, sender);
            case "manual", "book", "guide" -> manual(claims, sender);
            case "upkeep", "rent" -> upkeep(claims, sender, args);
            case "server" -> serverClaims.run(sender, java.util.Arrays.copyOfRange(args, 1, args.length));
            default -> {
                if (!MistypedCommand.subcommand(sender, "claimadmin", args, 0, suggest(source, new String[]{""}))) {
                    claims.messages().send(sender, "claim.unknown-subcommand", "word", args[0]);
                }
            }
        }
    }

    /**
     * The admin bypass, which is Core's rather than this module's.
     *
     * <p>Deliberately: one bypass covers every kind of protected ground on the server, so an admin fixing a claim
     * and an admin fixing an arena do not need two different toggles to remember.
     */
    private void bypass(ClaimServices claims, CommandSender sender) {
        if (!(sender instanceof Player player)) {
            claims.messages().send(sender, "error.players-only");
            return;
        }
        boolean on = claims.land().toggleBypass(player);
        claims.messages().send(player, on ? "admin.bypass-on" : "admin.bypass-off");
    }

    /** What this module is doing right now — the first question when something looks wrong. */
    private void overview(ClaimServices claims, CommandSender sender) {
        claims.messages().send(sender, "admin.overview",
                "claims", String.valueOf(claims.claims().size()),
                "zones", String.valueOf(claims.zones().all().size()),
                "tracked", String.valueOf(claims.provider().tracked()),
                "answering", claims.land().provider().map(who -> who.name()).orElse("nobody"));
    }

    /** The flag settings: which flags owners may change, and what a new claim starts with. */
    private void flags(ClaimServices claims, CommandSender sender) {
        if (!(sender instanceof Player player)) {
            claims.messages().send(sender, "error.players-only");
            return;
        }
        new de.raindancer.modules.claims.screen.FlagPolicyMenu(claims, player, null).open();
    }

    private void zone(ClaimServices claims, CommandSender sender) {
        if (!(sender instanceof Player player)) {
            claims.messages().send(sender, "error.players-only");
            return;
        }
        claims.selectionFlow().begin(player,
                de.raindancer.modules.claims.selection.Selection.Mode.RECTANGLE,
                de.raindancer.modules.claims.selection.Selection.Purpose.NO_CLAIM_ZONE,
                null, null, null);
    }

    private void reload(ClaimServices claims, CommandSender sender) {
        claims.claimService().refreshWorldNames();
        claims.messages().send(sender, "admin.reloaded");
    }

    /** The staff manual — the same book as the player one, written for whoever runs the server. */
    private void manual(ClaimServices claims, CommandSender sender) {
        if (!(sender instanceof Player player)) {
            claims.messages().send(sender, "error.players-only");
            return;
        }
        de.raindancer.modules.claims.util.ManualBook manual =
                new de.raindancer.modules.claims.util.ManualBook(claims,
                        de.raindancer.modules.claims.util.ManualBook.Edition.ADMIN);
        player.openBook(manual.asBook());
    }

    /**
     * {@code /claimadmin upkeep} lists what every owner pays and owes; {@code upkeep billnow all} or
     * {@code upkeep billnow <player> [player…]} charges them now instead of when they are due.
     */
    private void upkeep(ClaimServices claims, CommandSender sender, String[] args) {
        if (sender instanceof Player player && !claims.rights().isServerAdmin(player)) {
            claims.messages().send(player, "error.not-allowed");
            return;
        }
        var upkeep = claims.upkeep();
        if (args.length >= 2 && args[1].equalsIgnoreCase("billnow")) {
            if (args.length < 3) {
                claims.messages().send(sender, "claim.who", "usage", "/claimadmin upkeep billnow <all|player…>");
                return;
            }
            List<UUID> owners = new ArrayList<>();
            if (args[2].equalsIgnoreCase("all")) {
                owners.addAll(upkeep.owners());
            } else {
                for (int at = 2; at < args.length; at++) {
                    Optional<UUID> who = Subjects.one(claims.server(), claims.messages(), sender, args[at]);
                    if (who.isEmpty()) {
                        return;
                    }
                    if (!upkeep.owners().contains(who.get())) {
                        claims.messages().send(sender, "upkeep.admin-holds-nothing", "player", args[at]);
                        return;
                    }
                    owners.add(who.get());
                }
            }
            de.raindancer.modules.claims.service.UpkeepNotices.billNowAndReport(claims, sender, owners, () -> { });
            return;
        }
        if (sender instanceof Player player && args.length == 1) {
            new de.raindancer.modules.claims.screen.UpkeepLedgerMenu(claims, player, null).open();
            return;
        }
        var totals = upkeep.totals();
        claims.messages().send(sender, "upkeep.admin-totals",
                "owners", String.valueOf(totals.owners()),
                "bills", de.raindancer.core.social.economy.Fees.format(totals.bills()),
                "owed", de.raindancer.core.social.economy.Fees.format(totals.owed()),
                "state", upkeep.enabled() ? "on" : "off");
        for (var standing : upkeep.standings()) {
            claims.messages().sendPlain(sender, "upkeep.admin-line",
                    "player", claims.names().nameOfOwner(standing.owner()),
                    "bill", de.raindancer.core.social.economy.Fees.format(standing.bill()),
                    "chunks", String.valueOf(standing.parts().chunks()),
                    "owed", de.raindancer.core.social.economy.Fees.format(standing.owed()),
                    "next", standing.nextDue().map(due -> de.raindancer.core.moderation.punishment.Durations
                            .describe(java.time.Duration.ofMillis(Math.max(0L, due - System.currentTimeMillis()))))
                            .orElse("not yet"));
        }
    }

    /**
     * Makes every claim treat visitors exactly as it treats trusted players.
     *
     * <p>The one-off fix for ground that has visitors denied something trusted players are allowed —
     * whether that was set on purpose or inherited from data older than the two tiers being kept separate.
     * An owner may still split the two apart afterwards through their own flag screen; this only removes a
     * difference that already exists, once.
     */
    private void alignVisitors(ClaimServices claims, CommandSender sender) {
        int changed = claims.claimService().alignVisitorsToTrusted();
        claims.messages().send(sender, "admin.visitors-aligned", "count", String.valueOf(changed));
    }

    /**
     * Everything about the claim a server admin is standing in, in one place.
     *
     * <p>The question {@code /claimadmin why} does not answer: why does not say how big the claim is, whether
     * it reaches this deep, who else is trusted here, or whether anybody is banned. A report like "monster
     * spawning is off but they still spawn right here" is usually one of those, not the flag — most often the
     * claim's own vertical range not reaching as far down as whoever is standing here, which is why that is
     * the first thing under the header rather than the last.
     */
    private void here(ClaimServices claims, CommandSender sender) {
        if (!(sender instanceof Player player)) {
            claims.messages().send(sender, "error.players-only");
            return;
        }
        if (!claims.rights().isServerAdmin(player)) {
            claims.messages().send(player, "error.not-allowed");
            return;
        }
        Optional<Claim> standing = claims.claimAround(player);
        if (standing.isEmpty()) {
            claims.messages().send(player, "claim.none-here");
            return;
        }
        Claim claim = standing.get();

        claims.messages().send(player, "admin.here-header", "claim", claims.names().qualified(claim));
        claims.messages().sendPlain(player, "admin.here-owners",
                "owners", claims.names().allOwners(claim));
        claims.messages().sendPlain(player, "admin.here-shape",
                "world", claim.worldName(),
                "area", String.valueOf(claim.shape().areaBlocks()),
                "min-y", String.valueOf(claim.shape().minY()),
                "max-y", String.valueOf(claim.shape().maxY()),
                "corners", String.valueOf(claim.shape().vertices().size()));
        boolean coversHere = claim.shape().minY() <= player.getLocation().getBlockY()
                && player.getLocation().getBlockY() <= claim.shape().maxY();
        if (!coversHere) {
            claims.messages().sendPlain(player, "admin.here-not-covered",
                    "y", String.valueOf(player.getLocation().getBlockY()));
        }

        int claimAdmins = 0;
        for (var member : claim.members().values()) {
            if (member.isClaimAdmin()) {
                claimAdmins++;
            }
        }
        claims.messages().sendPlain(player, "admin.here-members",
                "count", String.valueOf(claim.members().size()),
                "admins", String.valueOf(claimAdmins));

        long activeBans = claim.bans().keySet().stream()
                .filter(who -> claim.activeBan(who).isPresent()).count();
        if (activeBans > 0) {
            claims.messages().sendPlain(player, "admin.here-bans", "count", String.valueOf(activeBans));
        }

        if (claim.chargesEntry()) {
            claims.messages().sendPlain(player, "admin.here-entry-fee",
                    "amount", String.valueOf(claim.entryFee().amount()));
        }
        if (!claim.bank().isEmpty()) {
            claims.messages().sendPlain(player, "admin.here-bank",
                    "items", String.valueOf(claim.bank().items().size()),
                    "xp", String.valueOf(claim.bank().experiencePoints()));
        }

        de.raindancer.core.world.protection.FlagRules flags = claims.flags();
        claims.messages().sendPlain(player, "admin.here-flags-header");
        for (de.raindancer.core.world.protection.LandFlag flag
                : de.raindancer.core.world.protection.LandFlag.values()) {
            if (!flags.isEnforced(flag)) {
                continue;
            }
            if (!flag.audienceAware()) {
                Optional<Boolean> override = claim.flagOverride(flag,
                        de.raindancer.core.world.protection.LandAudience.OWNER);
                boolean verdict = flags.isAllowed(claim.area(), flag);
                claims.messages().sendPlain(player, "admin.here-flag-line",
                        "flag", claims.messages().raw(flag.nameKey()),
                        "override", override.map(value -> value ? "allowed" : "denied").orElse("none"),
                        "verdict", verdict ? "allowed" : "denied");
                continue;
            }
            claims.messages().sendPlain(player, "admin.here-flag-tiers",
                    "flag", claims.messages().raw(flag.nameKey()),
                    "owner", tierSummary(claim, flags, flag,
                            de.raindancer.core.world.protection.LandAudience.OWNER),
                    "trusted", tierSummary(claim, flags, flag,
                            de.raindancer.core.world.protection.LandAudience.TRUSTED),
                    "visitor", tierSummary(claim, flags, flag,
                            de.raindancer.core.world.protection.LandAudience.VISITOR));
        }
    }

    /** "allowed", "denied" — the claim's own choice if it has made one, otherwise what the server defaults to. */
    private String tierSummary(Claim claim, de.raindancer.core.world.protection.FlagRules flags,
                               de.raindancer.core.world.protection.LandFlag flag,
                               de.raindancer.core.world.protection.LandAudience audience) {
        boolean allowed = flags.isAllowed(claim.area(), flag, audience);
        boolean overridden = claim.flagOverride(flag, audience).isPresent();
        String word = allowed ? "allowed" : "denied";
        return overridden ? word : word + " (default)";
    }

    /**
     * Why every flag is or is not applying, for the player standing here.
     *
     * <p>The best support tool the old plugin had, and the rewrite lost it. Everything else on this command
     * changes something; this is the only one that explains, and an admin without it is guessing. Flags moved
     * into RainsCore, which makes the question harder to answer by reading a config file rather than easier.
     *
     * <p>Four parts per flag, because the verdict alone is what the reporter already told you: the server's
     * policy, the claim's own override, the audience this player falls in, and only then the answer. Those are
     * the four places a surprise can come from, and naming which one decided it is the whole job.
     */
    private void why(ClaimServices claims, CommandSender sender) {
        if (!(sender instanceof Player player)) {
            claims.messages().send(sender, "error.players-only");
            return;
        }
        if (!claims.rights().isServerAdmin(player)) {
            claims.messages().send(player, "error.not-allowed");
            return;
        }
        Optional<Claim> standing = claims.claimAround(player);
        if (standing.isEmpty()) {
            claims.messages().send(player, "claim.none-here");
            return;
        }

        Claim claim = standing.get();
        de.raindancer.core.world.protection.FlagRules flags = claims.flags();
        de.raindancer.core.world.protection.LandAudience audience =
                flags.audienceOf(claim.area(), player);

        claims.messages().send(player, "admin.why-header",
                "claim", claim.name(),
                "audience", claims.messages().raw(audience.nameKey()));

        for (de.raindancer.core.world.protection.LandFlag flag
                : de.raindancer.core.world.protection.LandFlag.values()) {
            if (!flags.isEnforced(flag)) {
                continue;   // switched off server-wide: it decides nothing, so it explains nothing
            }
            de.raindancer.core.world.protection.FlagPolicy policy = flags.policy(flag);
            Optional<Boolean> override = claim.flagOverride(flag, audience);

            claims.messages().sendPlain(player, "admin.why-line",
                    "flag", claims.messages().raw(flag.nameKey()),
                    "policy", policy.displayName(),
                    "override", override.map(value -> value ? "allowed" : "denied").orElse("none"),
                    "verdict", flags.isAllowedFor(claim.area(), flag, player) ? "allowed" : "denied");
        }
    }

    /**
     * Hands the marking-out tool to somebody else.
     *
     * <p>The one way to help a player who cannot work the selection tool out is to give them one and watch
     * what they do with it. Told to them explicitly: an item appearing in your inventory with no explanation
     * is indistinguishable from a bug.
     */
    private void giveStick(ClaimServices claims, CommandSender sender, String[] args) {
        if (!(sender instanceof Player admin)) {
            claims.messages().send(sender, "error.players-only");
            return;
        }
        if (!claims.rights().isServerAdmin(admin)) {
            claims.messages().send(admin, "error.not-allowed");
            return;
        }
        if (args.length < 2) {
            claims.messages().send(admin, "claim.who", "usage", "/claimadmin stick <player>");
            return;
        }
        Player target = Subjects.online(claims.server(), claims.messages(), admin, args[1]).orElse(null);
        if (target == null) {
            return;
        }
        claims.stick().give(target,
                de.raindancer.modules.claims.selection.Selection.Purpose.NEW_CLAIM,
                de.raindancer.modules.claims.selection.Selection.Mode.RECTANGLE);
        claims.messages().send(target, "admin.stick-received", "admin", admin.getName());
        claims.messages().send(admin, "admin.stick-given", "player", target.getName());
    }

    /**
     * Writes every claim out now, rather than at the next autosave.
     *
     * <p>Small, and the reason it existed is not: an admin about to try something they might have to undo
     * wants a known-good file on disk first, and the honest answer without this was "wait two minutes".
     */
    private void save(ClaimServices claims, CommandSender sender) {
        if (sender instanceof Player player && !claims.rights().isServerAdmin(player)) {
            claims.messages().send(player, "error.not-allowed");
            return;
        }
        int written = claims.claimService().saveAllBlocking();
        claims.messages().send(sender, "admin.saved", "count", String.valueOf(written));
    }

    /**
     * Deletes somebody else's claim, by qualified name.
     *
     * <p>By name rather than by standing in it, because the claims an admin needs to remove are usually the ones
     * they cannot reach — in a world they are not in, or belonging to somebody who has left. The name is the
     * {@code owner/claim} form, so two people with a claim called "home" is not ambiguous.
     */
    private void delete(ClaimServices claims, CommandSender sender, String[] args) {
        if (args.length < 2) {
            claims.messages().send(sender, "claim.who", "usage", "/claimadmin delete <owner/claim>");
            return;
        }
        Optional<Claim> claim = named(claims, sender, args[1]);
        if (claim.isEmpty()) {
            return;
        }
        String name = claims.names().qualified(claim.get());
        claims.claimService().delete(claim.get(), sender instanceof Player player ? player : null);
        claims.messages().send(sender, "admin.claim-deleted", "claim", name);
    }

    /** Any claim by its {@code owner/claim} name, saying why when there is not exactly one. */
    private static Optional<Claim> named(ClaimServices claims, CommandSender sender, String text) {
        ClaimNames.Resolution found = claims.names().resolve(text, null);
        if (found.isAmbiguous()) {
            claims.messages().send(sender, "error.ambiguous-claim",
                    "candidates", claims.names().describeCandidates(found.candidates()));
            return Optional.empty();
        }
        if (found.claim().isEmpty()) {
            claims.messages().send(sender, "error.no-such-claim", "claim", text);
        }
        return found.claim();
    }

    /**
     * Trusts or untrusts somebody in any claim by name, from the console too. {@code /claim trust} only knows
     * the claim under the typer's feet, so an owner who is offline could not have anybody trusted at all.
     * The trusted player is told it came from the owner, since the admin acted for them.
     */
    private void trust(ClaimServices claims, CommandSender sender, String[] args, boolean adding) {
        if (args.length < 3) {
            claims.messages().send(sender, "claim.who",
                    "usage", "/claimadmin " + args[0].toLowerCase(Locale.ROOT) + " <owner/claim> <player>");
            return;
        }
        Optional<Claim> claim = named(claims, sender, args[1]);
        if (claim.isEmpty()) {
            return;
        }
        Optional<UUID> who = Subjects.one(claims.server(), claims.messages(), sender, args[2]);
        if (who.isEmpty()) {
            return;
        }
        Trusting.change(claims, sender, claim.get(), who.get(), args[2], adding,
                claims.names().primaryOwner(claim.get()));
    }

    /**
     * Hands somebody else's claim over to a different person entirely, by qualified name.
     *
     * <p>What {@code /claim owner add} cannot do and is not meant to: that adds a co-owner alongside
     * whoever already owns it, deliberately unable to touch the original owner — see {@code
     * Claim#removeOwner}. This is the admin route past that protection, for a claim whose owner has
     * left for good, or one made in the wrong person's name that nobody but an admin can now fix.
     */
    private void transfer(ClaimServices claims, CommandSender sender, String[] args) {
        if (args.length < 3) {
            claims.messages().send(sender, "claim.who",
                    "usage", "/claimadmin transfer <owner/claim> <new owner>");
            return;
        }
        Optional<Claim> claim = named(claims, sender, args[1]);
        if (claim.isEmpty()) {
            return;
        }
        Optional<UUID> newOwner = Subjects.one(claims.server(), claims.messages(), sender, args[2]);
        if (newOwner.isEmpty()) {
            return;
        }
        Claim theClaim = claim.get();
        String oldName = claims.names().qualified(theClaim);
        theClaim.transferTo(newOwner.get());
        claims.claimWarps().transferred(theClaim);
        claims.claims().reindex(theClaim);
        claims.claimService().saveAsync(theClaim);
        claims.messages().send(sender, "admin.claim-transferred",
                "claim", oldName, "player", args[2]);

        Player online = claims.server().getPlayer(newOwner.get());
        if (online != null) {
            claims.messages().send(online, "admin.claim-transferred-to-you", "claim", theClaim.name());
        }
    }

    @Override
    public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (args.length <= 1) {
            List<String> words = new ArrayList<>(List.of(
                    "bypass", "overview", "flags", "zone", "reload", "delete", "transfer", "trust", "untrust", "why",
                    "here", "alignvisitors", "stick", "save", "manual", "upkeep", "server"));
            if (args.length == 1) {
                String prefix = args[0].toLowerCase(Locale.ROOT);
                words.removeIf(word -> !word.startsWith(prefix));
            }
            return words;
        }
        boolean claimThenPlayer = List.of("transfer", "trust", "untrust").contains(args[0].toLowerCase(Locale.ROOT));
        if (args.length == 2 && (args[0].equalsIgnoreCase("delete") || claimThenPlayer)) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            List<String> claims = new ArrayList<>(services.get().names().suggestions(null));
            claims.removeIf(claim -> !claim.toLowerCase(Locale.ROOT).startsWith(prefix));
            return claims;
        }
        if (args[0].equalsIgnoreCase("server")) {
            return serverClaims.suggest(source.getSender(), java.util.Arrays.copyOfRange(args, 1, args.length));
        }
        if (args[0].equalsIgnoreCase("upkeep")) {
            if (args.length == 2) {
                return "billnow".startsWith(args[1].toLowerCase(Locale.ROOT)) ? List.of("billnow") : List.of();
            }
            if (args[1].equalsIgnoreCase("billnow")) {
                List<String> words = new ArrayList<>();
                if (args.length == 3) {
                    words.add("all");
                }
                for (UUID owner : services.get().upkeep().owners()) {
                    words.add(services.get().names().nameOfOwner(owner));
                }
                String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
                words.removeIf(word -> word == null || !word.toLowerCase(Locale.ROOT).startsWith(prefix));
                return words;
            }
            return List.of();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("stick")
                || args.length == 3 && claimThenPlayer) {
            return Subjects.suggest(services.get().server(), source.getSender(), args[args.length - 1], who -> true);
        }
        return List.of();
    }
}
