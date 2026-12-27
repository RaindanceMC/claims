package de.raindancer.modules.claims;

import de.raindancer.modules.claims.listener.FenceListener;
import de.raindancer.modules.claims.listener.MovementListener;
import de.raindancer.modules.claims.listener.PlayerSessionListener;
import de.raindancer.modules.claims.listener.SelectionListener;
import de.raindancer.modules.claims.model.Claim;
import de.raindancer.modules.claims.store.ClaimLandProvider;
import de.raindancer.modules.claims.model.ClaimNames;
import de.raindancer.modules.claims.rules.ClaimRightsRule;
import de.raindancer.modules.claims.store.FeaturePolicies;
import de.raindancer.modules.claims.store.FeaturePolicyStore;
import de.raindancer.modules.claims.rules.FeatureRules;
import de.raindancer.modules.claims.selection.SelectionFlow;
import de.raindancer.modules.claims.selection.SelectionService;
import de.raindancer.modules.claims.selection.SelectionStick;
import de.raindancer.modules.claims.service.AmbienceService;
import de.raindancer.modules.claims.service.BroadcastService;
import de.raindancer.modules.claims.service.ClaimService;
import de.raindancer.modules.claims.service.CostService;
import de.raindancer.modules.claims.service.EntryFeeService;
import de.raindancer.modules.claims.service.EquipService;
import de.raindancer.modules.claims.service.EvictionService;
import de.raindancer.modules.claims.service.FenceService;
import de.raindancer.modules.claims.service.UpkeepNotices;
import de.raindancer.modules.claims.service.UpkeepService;
import de.raindancer.modules.claims.store.UpkeepStore;
import de.raindancer.core.social.economy.Debts;
import de.raindancer.core.social.economy.Fees;
import de.raindancer.core.platform.util.Scheduling;
import de.raindancer.modules.claims.store.ClaimRegistry;
import de.raindancer.modules.claims.store.ClaimStorage;
import de.raindancer.modules.claims.store.ZoneRegistry;
import de.raindancer.modules.claims.store.ZoneStorage;
import de.raindancer.modules.claims.visual.BorderVisualizer;
import de.raindancer.core.platform.log.LogChannel;
import de.raindancer.core.world.protection.Land;
import de.raindancer.modules.api.FlexModule;
import de.raindancer.modules.api.ModuleContext;
import de.raindancer.modules.api.ModuleInfo;
import de.raindancer.modules.claims.rules.WorldWasResetRule;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.World;
import java.io.IOException;

/**
 * Land claims, as a module.
 *
 * <p>Shipped through the standard wrapper this is {@code RainsClaims}, a plugin of its own. Hosted inside
 * {@code RainsSMPCore} it is one feature among several. The code below cannot tell which, and that is the whole
 * point of the arrangement.
 *
 * <h2>What enabling actually does</h2>
 * Loads the claims, then <b>registers itself with Core as the answer to "may this player do that here?"</b>.
 * That second step is what makes claims real to the rest of the server: from that moment a warp, a teleport
 * request, a ghast line and a farm-world regeneration all get a truthful answer, without any of them knowing
 * this module exists.
 *
 * <p>Stopping stands the provider down again, after which Core answers {@code UNKNOWN} rather than pretending
 * nothing is protected. A server that removes this module does not thereby make everybody's builds fair game.
 */
public final class ClaimsModule implements FlexModule {

    private static final ModuleInfo INFO = ModuleInfo.of("claims", "Claims", "2.31.0")
            .describedAs("Land claims: who owns what, who may do what there, and the screens for it")
            .by("Raindancer118");

    private ClaimRegistry claims;
    private ClaimStorage storage;
    private ClaimLandProvider provider;
    private FeaturePolicyStore featurePolicyStore;
    private FeaturePolicies featurePolicies;
    private FeatureRules features;
    private ClaimNames names;
    private LogChannel log;
    private Land land;
    private ClaimRightsRule rights;
    private de.raindancer.core.data.settings.SettingsStore<ClaimSettings> settings;
    private ZoneRegistry zones;
    private ZoneStorage zoneStorage;
    private CostService costs;
    private ClaimService claimService;
    private de.raindancer.modules.claims.service.ClaimWarpService claimWarps;
    private BorderVisualizer visualizer;
    private SelectionService selections;
    private SelectionStick stick;
    private SelectionFlow selectionFlow;
    private FenceService fences;
    private BroadcastService broadcasts;
    private EvictionService eviction;
    private EntryFeeService entryFees;
    private EquipService equipment;
    private AmbienceService ambience;
    private MovementListener movement;
    private ClaimServices services;
    private UpkeepService upkeep;
    private de.raindancer.modules.claims.service.WaystoneService waystones;

    @Override
    public ModuleInfo info() {
        return INFO;
    }

    @Override
    public void enable(ModuleContext context) {
        log = context.log();
        land = context.core().land();

        // Before anything that can speak. A module has no messages.yml on disk of its own — it ships its
        // wording in its jar and runs on the host's Messages, so without this every line it sends comes back
        // as the raw key. That shipped once: /claim answered "<claim.none-here>".
        //
        // Looked up beside this class rather than at "/messages.yml", and that is not tidiness. RainsCore
        // ships a messages.yml at the root of its own jar, and `join-classpath: true` — which this plugin
        // needs — puts Core's resources on this plugin's classpath. A root lookup is then a race between two
        // files with the same name, and losing it means loading Core's wording again and still having none
        // of this module's. A package path cannot collide.
        //
        // It lands as a floor, so the owner's file and the host's own bundled wording both still win.
        // Signed with this module's own brand, so its sentences say Claims rather than whichever module
        // plugin happened to start last — which on a live server had the claims plugin's "You were shown
        // out of …" arriving as "Moderation »".
        context.core().messages().defineFrom(
                ClaimsModule.class.getResourceAsStream("messages.yml"),
                context.chat().brand()::chatPrefix);

        // Before any command is asked whether somebody may run it. A module has no paper-plugin.yml of
        // its own, and an unregistered permission reads as false for every player who is not an
        // operator — which is how /claim silently became an operator command. See ClaimPermissions.
        int registered = de.raindancer.modules.claims.util.ClaimPermissions
                .register(context.plugin().getServer());
        if (registered > 0) {
            log.info("{} permission(s) registered.", registered);
        }

        // Loaded rather than built fresh: an admin's decisions in the "What this claim can do" screen
        // used to live in memory only and vanish on every restart. See FeaturePolicyStore.
        featurePolicyStore = new FeaturePolicyStore(context.dataFolder());
        featurePolicies = featurePolicyStore.load();
        features = new FeatureRules(featurePolicies);

        claims = new ClaimRegistry();
        storage = new ClaimStorage(context.dataFolder());
        for (Claim claim : storage.loadAll()) {
            claims.add(claim);
        }
        log.info("{} claim(s) loaded.", claims.size());
        dropClaimsFromResetWorlds(context);

        // Player names come from Core, which already knows everybody it has seen. A second name cache here
        // would be a second set of answers, drifting apart the first time somebody renames.
        names = new ClaimNames(claims, id -> context.core().identities().nameOf(id).orElse(null));

        // Screens for /screen — Core 2.10.0; on an older Core there are simply none.
        try {
            var screens = context.core().screens();
            if (screens != null) {
                new de.raindancer.modules.claims.service.ClaimScreens(claims, names).register(screens, context.plugin());
                context.closeWith(() -> de.raindancer.modules.claims.service.ClaimScreens.KINDS.forEach(screens::unregister));
            }
        } catch (LinkageError olderCore) {
            context.log().info("RainsCore is older than 2.10.0: no claim screens until it is updated.");
        }

        provider = new ClaimLandProvider(claims);
        if (!land.provider(provider)) {
            // Something else already answers for land on this server. Refusing to start is the honest
            // outcome: two sets of rules over the same blocks cannot both be enforced, and the half of this
            // module that would still work would be the half that edits claims nothing obeys.
            throw new IllegalStateException(
                    "another plugin already answers land questions on this server ("
                            + land.provider().map(p -> p.name()).orElse("unknown") + ")");
        }
        context.closeWith(() -> land.withdraw(provider));

        // ── the product layer ─────────────────────────────────────────────────────────────────────────
        // Where the player stands, on their sidebar (Core 2.58.0): the claim's name and whose it is, or nothing in
        // the wilderness. A player hides it or moves it on their sidebar page.
        de.raindancer.core.ui.scoreboard.SidebarSections.register("claims", "Where you stand", 40, id -> {
            org.bukkit.entity.Player online = org.bukkit.Bukkit.getPlayer(id);
            if (online == null) {
                return java.util.List.of();
            }
            return claims.at(online.getLocation()).map(claim -> {
                var mini = net.kyori.adventure.text.minimessage.MiniMessage.miniMessage();
                boolean pvp = land.flags().isAllowed(claim.area(), de.raindancer.core.world.protection.LandFlag.PVP,
                        claim.area().audienceOf(id));
                return java.util.List.of(
                        mini.deserialize("<dark_gray>▪ <gray>Here"),
                        mini.deserialize("   <white>" + de.raindancer.core.ui.text.Text.literal(claim.name())),
                        mini.deserialize("   <dark_gray>" + (claim.isServerClaim() ? names.primaryOwner(claim)
                                : de.raindancer.core.ui.text.Text.literal(names.primaryOwner(claim)) + "'s")
                                + (pvp ? " <dark_gray>· <red>⚔ PvP" : " <dark_gray>· <green>safe")));
            }).orElse(java.util.List.of());
        });
        context.closeWith(() -> de.raindancer.core.ui.scoreboard.SidebarSections.unregister("claims"));
        // A builders' rank trusted on a server claim by a node rather than name by name. Only a node somebody was
        // actually given counts: an unregistered node reads as true for every operator, which would quietly
        // trust every op on spawn without the bypass.
        de.raindancer.modules.claims.rules.ClaimAreaRule.roleTrust((who, claim) -> {
            org.bukkit.entity.Player online = org.bukkit.Bukkit.getPlayer(who);
            if (online == null) {
                return false;
            }
            for (String node : java.util.List.of(de.raindancer.modules.claims.rules.ClaimAreaRule.rolePermission(claim),
                    "rainsclaims.server.trust.*")) {
                if (online.isPermissionSet(node) && online.hasPermission(node)) {
                    return true;
                }
            }
            return false;
        });
        context.closeWith(() -> de.raindancer.modules.claims.rules.ClaimAreaRule.roleTrust(null));
        rights = new ClaimRightsRule(land);
        settings = context.settings(ClaimSettings.class, ClaimSettings.DEFAULTS);
        zones = new ZoneRegistry();
        zoneStorage = new ZoneStorage(context.dataFolder());
        zoneStorage.loadAll().forEach(zones::add);

        costs = new CostService();
        upkeep = new UpkeepService(claims, new UpkeepStore(context.dataFolder()), settings.current(),
                System::currentTimeMillis);
        // The economy collects part of an owner's income toward what they owe here.
        upkeep.discount(who -> {
            org.bukkit.OfflinePlayer person = context.plugin().getServer().getOfflinePlayer(who);
            org.bukkit.entity.Player online = person.getPlayer();
            return person.isOp() || (online != null && online.hasPermission(
                    de.raindancer.modules.claims.util.ClaimPermissions.UPKEEP_DISCOUNT));
        });
        Debts.provide(context.plugin(), upkeep);
        context.closeWith(() -> Debts.retract(upkeep));
        claimService = new ClaimService(context.plugin(), claims, zones, storage, settings.current(),
                costs, rights);
        provider.serverClaims(claimService);
        claimService.features(features);
        claimService.rules(de.raindancer.modules.claims.rules.ClaimRules.standard(
                settings::current, claims, zones, names, rights::isBypassing, upkeep::owed));
        visualizer = new BorderVisualizer(context.plugin(), settings.current());
        visualizer.alwaysShown(claims);
        // Anybody already online — a module reload — gets spawn's border back without rejoining.
        for (org.bukkit.entity.Player online : context.plugin().getServer().getOnlinePlayers()) {
            visualizer.trackAlwaysShown(online);
        }
        selections = new SelectionService(settings.current());
        stick = new SelectionStick(context.plugin(), settings.current(), context.core().messages());
        de.raindancer.modules.claims.selection.ClaimsPack.contribute(context.plugin(), context.core());
        context.closeWith(() -> de.raindancer.modules.claims.selection.ClaimsPack.withdraw(context.core()));
        fences = new FenceService(context.plugin(), settings.current(), claimService, features);
        claimService.fences(fences);
        broadcasts = new BroadcastService(context.plugin(), settings.current(), features,
                context.core().messages(), names);
        eviction = new EvictionService(context.plugin(), context.core().messages());
        entryFees = new EntryFeeService(context.plugin(), settings.current(),
                context.core().messages(), costs, claimService, land, features);
        equipment = new EquipService(settings.current(), features, land, claimService,
                context.core().messages(), names);
        ambience = new AmbienceService(context.plugin(), features, claims, land, claimService,
                settings.current(), context.core().messages(), names);
        ambience.equipService(equipment);
        ambience.flight(new de.raindancer.modules.claims.service.ClaimFlight(context.plugin(),
                context.core().flight(), features, land, context.core().messages()));

        selectionFlow = new SelectionFlow(context.plugin(), context.plugin().getServer(), log, context.core().messages(),
                context.core().prompts(), selections, stick, claims, claimService, zones,
                this::saveZones, visualizer, rights, settings::current);

        // A claim's front door as a warp, in Core's place store: a warps plugin offers it without
        // knowing this module exists. Caught up now, so front doors set before this existed are warps
        // and warps of claims deleted while the module was down are gone.
        claimWarps = new de.raindancer.modules.claims.service.ClaimWarpService(context.core().claimWarps());
        claimService.warps(claimWarps);
        claimWarps.catchUp(claims.all(), worldId -> {
            org.bukkit.World world = context.plugin().getServer().getWorld(worldId);
            return world == null ? null : world.getName();
        });

        var boughtSlots = new de.raindancer.core.social.economy.BuyableSlots(
                context.dataFolder().resolve("bought-slots.yml"),
                de.raindancer.modules.claims.service.ClaimSlotService.SOURCE, "Extra claim slot");
        boughtSlots.load();
        var claimSlots = new de.raindancer.modules.claims.service.ClaimSlotService(boughtSlots,
                context.core().messages(), settings.current());
        settings.onChange(claimSlots::settings);
        claimService.boughtSlots(boughtSlots::bought);
        selectionFlow.atLimit(player -> {
            if (claimSlots.whyNot(player.getUniqueId()).isEmpty()) {
                context.core().messages().send(player, "slot.offer", "price",
                        claimSlots.describeNextPrice(player.getUniqueId()));
            }
        });

        // Waystones: their own settings record, Core's travel for the trip, displays that are never saved.
        var waystoneSettings = context.settings(WaystoneSettings.class, WaystoneSettings.DEFAULTS);
        var waystoneTravel = new de.raindancer.core.world.teleport.Travel(context.plugin(),
                context.core().safety(), context.core().audit());
        context.listener(new de.raindancer.core.world.teleport.TravelListener(waystoneTravel));
        var waystoneSlots = new de.raindancer.core.social.economy.BuyableSlots(
                context.dataFolder().resolve("bought-waystones.yml"),
                de.raindancer.modules.claims.service.WaystoneService.SLOT_SOURCE, "Extra waystone");
        waystoneSlots.load();
        waystones = new de.raindancer.modules.claims.service.WaystoneService(context.plugin(), claims,
                claimService, features, rights, context.core().messages(), waystoneSlots, waystoneTravel,
                new de.raindancer.modules.claims.service.WaystoneDisplays(context.plugin(),
                        () -> waystoneSettings.current().animated()),
                waystoneSettings.current());
        waystoneSettings.onChange(waystones::settings);
        claimService.waystones(waystones);

        services = new ClaimServices(context.plugin(), context.plugin().getServer(), log,
                context.core().messages(), context.chat().brand(), context.core().prompts(), land,
                land.flags(), features, claims, storage, zones, claimService, names, rights, provider,
                costs, selections, stick, selectionFlow, visualizer, fences, ambience, entryFees,
                eviction, equipment, broadcasts, settings::current, new LiveScreens(), () -> movement,
                this::saveZones, this::saveFeaturePolicies, context.core(), claimWarps, upkeep, claimSlots,
                waystones);
        movement = new MovementListener(services);
        ambience.movement(movement);

        // Bukkit's own ServicesManager, not a static field: it is the one lookup that works whether an
        // outside module is hosted in this same plugin or in a separate one entirely, which a static
        // registry cannot tell apart from "not running at all". This module never learns who, if anybody,
        // looked it up — mannequin-module is the first, and nothing here changed to let it.
        context.plugin().getServer().getServicesManager()
                .register(ClaimServices.class, services, context.plugin(), org.bukkit.plugin.ServicePriority.Normal);
        context.closeWith(() -> context.plugin().getServer().getServicesManager().unregister(services));

        // Every setting is a snapshot, so a reload hands each service a fresh one. Missing one of these is a
        // subsystem that keeps yesterday's numbers until the next restart, which is the sort of bug that gets
        // reported as "the config does not work".
        settings.onChange(fresh -> {
            claimService.settings(fresh);
            visualizer.settings(fresh);
            selections.settings(fresh);
            stick.settings(fresh);
            fences.settings(fresh);
            broadcasts.settings(fresh);
            entryFees.settings(fresh);
            equipment.settings(fresh);
            ambience.settings(fresh);
            upkeep.settings(fresh);
            upkeep.refreshProtection();
        });
        startUpkeep(context);
        startSafetyNet(context);

        context.listener(movement);
        context.listener(new PlayerSessionListener(services));
        context.listener(new SelectionListener(services));
        context.listener(new FenceListener(services));
        context.listener(new de.raindancer.modules.claims.listener.WaystoneListener(services));
        waystones.showLoaded();
        context.closeWith(waystones::hideAll);

        // The commands were registered during bootstrap, long before any of this existed, and have been
        // answering "not started yet" until now. See ClaimCommands.
        ClaimCommands.ready(services);

        log.info("Claims are up: {} claim(s), {} no-claim zone(s).", claims.size(), zones.all().size());
    }

    /**
     * Bills whoever is due once a minute, and tells the owners it concerned.
     *
     * <p>Idle with upkeep off: {@code settleAll} returns at once, so a server that never turns it on pays for
     * a timer that does nothing. The schedule itself is the service's, persisted per owner, so the minute
     * granularity here is only how late a bill can be, never whether it is sent twice.
     */
    private void startUpkeep(ModuleContext context) {
        upkeep.refreshProtection();
        // Writes the accounts and asks the guilds' banks, for everybody due at once: never inside a tick.
        upkeep.writeOn(task -> Scheduling.async(context.plugin(), task));
        context.closeWith(upkeep::flush);
        var task = Scheduling.asyncTimer(context.plugin(), 30, 60, handle -> {
            try {
                UpkeepNotices.tellOwners(services, upkeep.settleAll());
            } catch (RuntimeException failed) {
                context.log().error(failed, "Billing the land owners failed; tried again in a minute.");
            }
        });
        if (task != null) {
            context.closeWith(task::cancel);
        }
    }

    /**
     * Writes whatever changed every 30 seconds.
     *
     * <p>The pantry, the auto-equip stock and the potion store mark their claim dirty instead of writing it
     * per bite or per hand-out; this is what gets it to disk. The interval is the most a crash can undo, so it
     * is kept short rather than configurable. The snapshot is taken here on the global thread and only the
     * file writes run off it.
     */
    private void startSafetyNet(ModuleContext context) {
        var task = Scheduling.globalTimer(context.plugin(), 20L * 30, 20L * 30, handle -> claimService.saveDirty());
        context.closeWith(task::cancel);
    }

    /**
     * Opening the screens, which is the only thing in the module that knows the menu classes exist.
     *
     * <p>An inner class rather than eight lambdas at the construction site: it reads as a list of the screens
     * this module has, and a new screen is one method rather than one more constructor argument.
     */
    private final class LiveScreens implements ClaimScreensOpener {

        @Override
        public void claim(org.bukkit.entity.Player viewer, Claim claim) {
            new de.raindancer.modules.claims.screen.ClaimMenu(services, viewer, claim, null).open();
        }

        @Override
        public void list(org.bukkit.entity.Player viewer) {
            new de.raindancer.modules.claims.screen.ClaimListMenu(services, viewer, null).open();
        }

        @Override
        public void selection(org.bukkit.entity.Player viewer) {
            new de.raindancer.modules.claims.screen.SelectionMenu(services, viewer, null).open();
        }

        @Override
        public void fenceMaterial(org.bukkit.entity.Player viewer, Claim claim) {
            // Core's item chooser rather than a picker of our own: it already knows how to page through
            // every material, search them and show them as real items.
            new de.raindancer.core.ui.choose.ItemChooser(viewer, services.brand(), null,
                    "Fence material",
                    chosen -> {
                        fences.changeMaterial(claim, chosen, viewer);
                        claimService.saveAsync(claim);
                        claim(viewer, claim);
                    }).open();
        }

        @Override
        public void pantry(org.bukkit.entity.Player viewer, Claim claim) {
            new de.raindancer.modules.claims.screen.StoreMenu(services, viewer, claim, null,
                    de.raindancer.modules.claims.screen.StoreMenu.Kind.PANTRY).open();
        }

        @Override
        public void potionStore(org.bukkit.entity.Player viewer, Claim claim) {
            new de.raindancer.modules.claims.screen.StoreMenu(services, viewer, claim, null,
                    de.raindancer.modules.claims.screen.StoreMenu.Kind.POTIONS).open();
        }

        @Override
        public void titles(org.bukkit.entity.Player viewer, Claim claim) {
            new de.raindancer.modules.claims.screen.TitlesMenu(services, viewer, claim, null).open();
        }

        @Override
        public void waystone(org.bukkit.entity.Player viewer, Claim claim,
                             de.raindancer.modules.claims.model.ClaimWaystone stone) {
            new de.raindancer.modules.claims.screen.WaystoneMenu(services, viewer, claim, stone, null).open();
        }

        @Override
        public void waystones(org.bukkit.entity.Player viewer, Claim claim) {
            new de.raindancer.modules.claims.screen.WaystonesMenu(services, viewer, claim, null).open();
        }

        @Override
        public void admin(org.bukkit.entity.Player viewer) {
            new de.raindancer.modules.claims.screen.AdminMenu(services, viewer, null).open();
        }

        @Override
        public void serverClaims(org.bukkit.entity.Player viewer) {
            new de.raindancer.modules.claims.screen.ServerClaimsMenu(services, viewer, null).open();
        }

        @Override
        public void manual(org.bukkit.entity.Player viewer) {
            // The command owns the give-it-once logic; a screen button that duplicated it would be a second
            // place for "does he already have one" to be answered differently.
            viewer.performCommand("claim manual");
        }
    }

    /** Writes the no-claim zones. Small and rare, so it is written whole rather than incrementally. */
    private void saveZones() {
        try {
            zoneStorage.saveAll(zones.all());
        } catch (IOException cannot) {
            log.error(cannot, "Could not write the no-claim zones");
        }
    }

    /**
     * Writes the feature policies, straight to disk on the click that changed one.
     *
     * <p>Not batched behind a save timer: this is what a claim may do at all, and one that is in force
     * now but gone after the next restart is the kind of thing an admin only discovers weeks later.
     * {@link FeaturePolicyStore} never throws — the write goes through Core's {@code YamlStore}, which
     * reports failure as {@code false} rather than an exception.
     */
    private boolean saveFeaturePolicies() {
        boolean saved = featurePolicyStore.save(featurePolicies);
        if (!saved) {
            // The change is already live, so this is not worth refusing over — but an admin who is told
            // nothing will find their decision gone after the next restart and have no idea when it went.
            log.error("Could not write feature-policies.yml; the change is in force now but will be "
                    + "forgotten on the next restart.");
        }
        return saved;
    }

    /**
     * The commands, declared at bootstrap.
     *
     * <p>Paper wants them before anything is enabled, so they are built pointing at a supplier that is filled in
     * when this module starts. Until then the host's guard answers a player with one line saying so.
     */
    @Override
    public java.util.List<de.raindancer.modules.api.ModuleCommand> commands() {
        return ClaimCommands.declared();
    }

    @Override
    public void disable() {
        ClaimCommands.stopped();
        if (visualizer != null) {
            visualizer.stopAll();
        }
        if (ambience != null) {
            ambience.releaseFlight();
        }
        if (storage != null && claims != null) {
            // Every claim, changed or not, in one pass with each one's failure kept to itself; async writes
            // still in flight are overtaken by ticket order, not by timing.
            claimService.saveAllBlocking();
        }
        // The provider is stood down by the context, in the reverse order everything was registered — see
        // ModuleContext.closeWith. Doing it here as well would be the same call twice.
    }

    /** The claims themselves, for the commands and the screens. */
    /**
     * Forgets the claims whose world was deleted and generated again underneath them.
     *
     * <h2>Why at startup, and only at startup</h2>
     * Because that is when a reset is visible: the folder is removed while the server is down, and the world
     * comes back with new terrain, the same name and a new id. Asked once, before anything has had a chance to
     * protect a block on behalf of a claim that should not exist.
     *
     * <p>The decision is {@link WorldWasResetRule}'s and it is deliberately timid — an unloaded world is never
     * read as a reset one, because a server that unloads a world for an hour must not come back to every claim
     * in it deleted. See that class; the guard matters more than the feature.
     *
     * <p>Both the index and the file go. A claim left on disk would come back on the next restart, and the
     * whole point is that it is gone.
     */
    private void dropClaimsFromResetWorlds(ModuleContext context) {
        Map<String, UUID> loaded = new HashMap<>();
        for (World world : context.plugin().getServer().getWorlds()) {
            loaded.put(world.getName(), world.getUID());
        }

        WorldWasResetRule reset = new WorldWasResetRule();
        List<Claim> stale = claims.all().stream()
                .filter(claim -> reset.wasReset(claim.worldName(), claim.worldId(), loaded))
                .toList();
        if (stale.isEmpty()) {
            return;
        }

        // Named in the log, once each. These are somebody's claims and they are being removed without anybody
        // asking — so the one thing owed is a record of exactly what went and which world took it.
        for (Claim claim : stale) {
            log.warn("'{}' was in '{}', which has been generated again since, so the claim was removed with it.",
                    claim.name(), claim.worldName());
            claims.remove(claim);
            try {
                storage.delete(claim.id());
            } catch (IOException cannot) {
                // Left in the file but out of the index. Said out loud: it will come back on the next
                // restart, and somebody has to know why.
                log.error(cannot, "Could not delete the file for '{}'; it will return on the next restart.",
                        claim.name());
            }
        }
        log.warn("{} claim(s) removed because the world under them was generated again.", stale.size());
    }

    public ClaimRegistry claims() {
        return claims;
    }

    public ClaimStorage storage() {
        return storage;
    }

    public FeatureRules features() {
        return features;
    }

    public FeaturePolicies featurePolicies() {
        return featurePolicies;
    }

    public ClaimNames names() {
        return names;
    }

    public ClaimLandProvider provider() {
        return provider;
    }
}
