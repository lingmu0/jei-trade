package net.xuwu.jei_trade;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.VillagerDataHolder;
import net.minecraft.world.item.trading.Merchant;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;

import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@EventBusSubscriber(modid = Jei_trade.MODID)
public final class ServerTradeEvents {
    private static final Map<MinecraftServer, TradeServerCatalog> CATALOGS = new WeakHashMap<>();
    private static final Map<MinecraftServer, BuildJob> BUILDERS = new WeakHashMap<>();
    private static final Map<MinecraftServer, Long> REVISIONS = new WeakHashMap<>();
    private static final Map<MinecraftServer, String> STATUS = new WeakHashMap<>();
    private static final ExecutorService CACHE_WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "JEI Trade catalog cache");
        thread.setDaemon(true);
        return thread;
    });

    private ServerTradeEvents() {
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        registerCommands(event.getDispatcher());
    }

    private static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("jeitrade")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("rebuild").executes(context -> startRebuild(context.getSource())))
                .then(Commands.literal("status").executes(context -> reportStatus(context.getSource()))));
    }

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        if (!Config.ENABLE_SERVER_CATALOG.get()) return;
        catalog(server).replace(List.of());
        long revision = nextRevision(server);
        setStatus(server, "loading cache");
        Path cachePath = TradeCatalogCache.path(server);

        CompletableFuture.supplyAsync(() -> {
            try {
                return TradeCatalogCache.load(cachePath, server.registryAccess());
            } catch (IOException ex) {
                throw new CompletionException(ex);
            }
        }, CACHE_WORKER).whenComplete((cached, error) -> {
            if (!isCurrent(server, revision)) return;
            server.execute(() -> finishCacheLoad(server, revision, cachePath, cached, error));
        });
    }

    private static void finishCacheLoad(MinecraftServer server, long revision, Path cachePath,
                                        Optional<TradeCatalogCache.CachedCatalog> cached, Throwable error) {
        if (!isCurrent(server, revision)) return;
        if (error != null) {
            setStatus(server, "cache load failed; building normal catalog");
            Jei_trade.LOGGER.warn("Could not load trade catalog cache {}; starting normal catalog build",
                    cachePath, unwrap(error));
            startNormalBuild(server, revision);
            return;
        }
        if (cached.isEmpty()) {
            setStatus(server, "no cache; building normal catalog");
            Jei_trade.LOGGER.info("No trade catalog cache found at {}; starting normal catalog build", cachePath);
            startNormalBuild(server, revision);
            return;
        }

        TradeServerCatalog catalog = catalog(server);
        List<TradeRecipe> observedBeforeLoad = catalog.snapshot();
        catalog.replace(cached.get().recipes());
        catalog.addAll(observedBeforeLoad);
        syncAll(server, catalog.snapshot());
        if (cached.get().needsDiscoveryRefresh()) {
            startBuild(server, new BuildJob(null, revision, false, true, catalog.snapshot()));
            return;
        }
        setStatus(server, "loaded " + catalog.snapshot().size() + " entries from cache");
        Jei_trade.LOGGER.info("Loaded {} synchronized trade entries from {}",
                catalog.snapshot().size(), cachePath);
    }

    private static void finishBuild(MinecraftServer server, BuildJob job,
                                    List<TradeRecipe> recipes, Throwable error) {
        if (!isCurrent(server, job.revision) || builder(server) != job) return;
        if (error != null) {
            removeBuilder(server, job);
            setStatus(server, job.extended
                    ? "real-entity rebuild failed"
                    : "normal 100-sample catalog build failed");
            if (job.source != null) {
                job.source.sendFailure(Component.literal("JEI Trade catalog build failed: "
                        + unwrap(error).getMessage()));
            }
            Jei_trade.LOGGER.error("Could not build JEI Trade catalog", unwrap(error));
            return;
        }

        removeBuilder(server, job);
        TradeServerCatalog catalog = catalog(server);
        catalog.replace(recipes == null ? List.of() : recipes);
        catalog.addAll(job.preserved.snapshot());
        List<TradeRecipe> synchronizedRecipes = catalog.snapshot();
        syncAll(server, synchronizedRecipes);
        String mode = job.extended ? "extended" : "normal";
        setStatus(server, "saving " + synchronizedRecipes.size() + " " + mode + " entries");
        if (job.source != null) {
            job.source.sendSuccess(() -> Component.literal("JEI Trade " + mode
                    + " catalog build completed with " + synchronizedRecipes.size()
                    + (job.savesCache() ? " entries; saving cache in the background." : " entries.")), true);
        }

        if (!job.savesCache()) {
            setStatus(server, "ready: " + synchronizedRecipes.size()
                    + " normal entries; run /jeitrade rebuild to cache 100 custom samples");
            Jei_trade.LOGGER.info("Trade catalog is ready with {} entries; it was not cached",
                    synchronizedRecipes.size());
            return;
        }

        Path cachePath = TradeCatalogCache.path(server);
        CompletableFuture.supplyAsync(() -> {
            if (!isCurrent(server, job.revision)) return false;
            try {
                TradeCatalogCache.save(cachePath, synchronizedRecipes, server.registryAccess());
                return true;
            } catch (IOException ex) {
                throw new CompletionException(ex);
            }
        }, CACHE_WORKER).whenComplete((saved, saveError) -> {
            if (!isCurrent(server, job.revision)) return;
            server.execute(() -> finishCacheSave(server, job, cachePath, synchronizedRecipes.size(), saved, saveError));
        });
    }

    private static void finishCacheSave(MinecraftServer server, BuildJob job, Path cachePath,
                                        int recipeCount, Boolean saved, Throwable error) {
        if (!isCurrent(server, job.revision)) return;
        if (error != null) {
            setStatus(server, "rebuilt " + recipeCount + " entries, but cache save failed");
            if (job.source != null) {
                job.source.sendFailure(Component.literal("JEI Trade rebuilt the catalog, but could not save the cache: "
                        + unwrap(error).getMessage()));
            }
            Jei_trade.LOGGER.error("Could not save trade catalog cache {}", cachePath, unwrap(error));
            return;
        }
        if (!Boolean.TRUE.equals(saved)) return;
        setStatus(server, "ready: " + recipeCount + " entries cached");
        if (job.source != null) {
            job.source.sendSuccess(() -> Component.literal("JEI Trade cache saved: " + cachePath), false);
        }
        Jei_trade.LOGGER.info("Saved {} synchronized trade entries to {}", recipeCount, cachePath);
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        MinecraftServer server = event.getServer();
        synchronized (ServerTradeEvents.class) {
            BUILDERS.remove(server);
            CATALOGS.remove(server);
            REVISIONS.remove(server);
            STATUS.remove(server);
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player) || !Config.ENABLE_SERVER_CATALOG.get()) return;
        TradeNetworking.send(player, catalog(player.level().getServer()).snapshot());
    }

    @SubscribeEvent
    public static void onMerchantInteract(PlayerInteractEvent.EntityInteract event) {
        if (!Config.OBSERVE_MERCHANTS.get() || !(event.getEntity() instanceof ServerPlayer player)) return;
        Entity target = event.getTarget();
        if (!(target instanceof Merchant merchant)) return;
        player.level().getServer().execute(() -> {
            if (merchant.getOffers() == null || merchant.getOffers().isEmpty()) return;
            TradeServerCatalog catalog = catalog(player.level().getServer());
            int level = merchant instanceof VillagerDataHolder holder
                    ? holder.getVillagerData().level() : 0;
            java.util.List<TradeRecipe> observed = new java.util.ArrayList<>();
            for (var offer : merchant.getOffers()) {
                net.minecraft.resources.Identifier entityId = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(target.getType());
                net.minecraft.resources.Identifier professionId = null;
                java.util.List<net.minecraft.resources.Identifier> workstations = java.util.List.of();
                if (merchant instanceof VillagerDataHolder holder) {
                    var profession = holder.getVillagerData().profession().value();
                    professionId = holder.getVillagerData().profession().unwrapKey().orElseThrow().identifier();
                    workstations = TradeCatalogBuilder.findWorkstations(target.level(), profession);
                }
                observed.add(TradeRecipe.fromOffer(entityId, professionId, workstations, level, offer));
            }
            BuildJob activeBuild = builder(player.level().getServer());
            if (activeBuild != null) activeBuild.preserved.addAll(observed);
            if (catalog.addAll(observed)) {
                syncAll(player.level().getServer(), catalog.snapshot());
                cacheObservedTrades(player.level().getServer(), observed);
            }
        });
    }

    private static void cacheObservedTrades(MinecraftServer server, List<TradeRecipe> observed) {
        Path cachePath = TradeCatalogCache.path(server);
        long revision = currentRevision(server);
        var registryAccess = server.registryAccess();
        CompletableFuture.supplyAsync(() -> {
            if (!server.isRunning() || !isCurrent(server, revision)) return false;
            try {
                return TradeCatalogCache.mergeAndSaveIfPresent(cachePath, observed, registryAccess);
            } catch (IOException ex) {
                throw new CompletionException(ex);
            }
        }, CACHE_WORKER).whenComplete((saved, error) -> {
            if (error != null) {
                Jei_trade.LOGGER.warn("Could not update trade catalog cache {} with observed trades",
                        cachePath, unwrap(error));
            } else if (Boolean.TRUE.equals(saved)) {
                Jei_trade.LOGGER.info("Added newly observed trades to cache {}", cachePath);
            }
        });
    }

    private static int startRebuild(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        if (!Config.ENABLE_SERVER_CATALOG.get()) {
            source.sendFailure(Component.literal("JEI Trade server catalog is disabled in the server config."));
            return 0;
        }
        synchronized (ServerTradeEvents.class) {
            BuildJob existing = BUILDERS.get(server);
            if (existing != null) {
                source.sendFailure(Component.literal("A JEI Trade rebuild is already running: "
                        + status(server)));
                return 0;
            }
            long revision = nextRevisionLocked(server);
            startBuild(server, new BuildJob(source, revision, true, false, List.of()));
        }
        source.sendSuccess(() -> Component.literal(
                "Started JEI Trade rebuild. Merchant sampling runs in short server tick slices."), true);
        return 1;
    }

    private static void startNormalBuild(MinecraftServer server, long revision) {
        startBuild(server, new BuildJob(null, revision, false, false, catalog(server).snapshot()));
    }

    private static synchronized void startBuild(MinecraftServer server, BuildJob job) {
        if (!isCurrent(server, job.revision) || BUILDERS.containsKey(server)) return;
        BUILDERS.put(server, job);
        STATUS.put(server, job.upgradingCache ? "refreshing legacy trade cache" : "building trade catalog");
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        BuildJob job = builder(server);
        if (job == null || !isCurrent(server, job.revision)) return;

        List<TradeRecipe> recipes;
        try {
            if (job.session == null) {
                job.session = job.extended
                        ? TradeCatalogBuilder.extendedSession(server.overworld())
                        : TradeCatalogBuilder.session(server.overworld());
            }
            long budgetNanos = Config.REBUILD_BUDGET_MICROS.get() * 1_000L;
            if (!job.session.advance(budgetNanos)) {
                setStatus(server, job.session.progressDescription());
                return;
            }
            recipes = job.session.snapshot();
        } catch (RuntimeException | LinkageError error) {
            finishBuild(server, job, List.of(), error);
            return;
        }
        finishBuild(server, job, recipes, null);
    }

    private static int reportStatus(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        source.sendSuccess(() -> Component.literal("JEI Trade status: " + status(server)), false);
        return 1;
    }

    private static void syncAll(MinecraftServer server, List<TradeRecipe> recipes) {
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            TradeNetworking.send(online, recipes);
        }
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    }

    private static synchronized TradeServerCatalog catalog(MinecraftServer server) {
        return CATALOGS.computeIfAbsent(server, ignored -> new TradeServerCatalog());
    }

    private static synchronized BuildJob builder(MinecraftServer server) {
        return BUILDERS.get(server);
    }

    private static synchronized void removeBuilder(MinecraftServer server, BuildJob expected) {
        if (BUILDERS.get(server) == expected) BUILDERS.remove(server);
    }

    private static synchronized long nextRevision(MinecraftServer server) {
        return nextRevisionLocked(server);
    }

    private static long nextRevisionLocked(MinecraftServer server) {
        long revision = REVISIONS.getOrDefault(server, 0L) + 1L;
        REVISIONS.put(server, revision);
        return revision;
    }

    private static synchronized boolean isCurrent(MinecraftServer server, long revision) {
        return REVISIONS.getOrDefault(server, -1L) == revision;
    }

    private static synchronized long currentRevision(MinecraftServer server) {
        return REVISIONS.getOrDefault(server, -1L);
    }

    private static synchronized void setStatus(MinecraftServer server, String status) {
        STATUS.put(server, status);
    }

    private static synchronized String status(MinecraftServer server) {
        return STATUS.getOrDefault(server, "idle");
    }

    private static final class BuildJob {
        private final CommandSourceStack source;
        private final long revision;
        private final boolean extended;
        private final boolean upgradingCache;
        private final TradeServerCatalog preserved = new TradeServerCatalog();
        private TradeCatalogBuilder.Session session;

        private BuildJob(CommandSourceStack source, long revision, boolean extended,
                         boolean upgradingCache, List<TradeRecipe> preserved) {
            this.source = source;
            this.revision = revision;
            this.extended = extended;
            this.upgradingCache = upgradingCache;
            this.preserved.addAll(preserved);
        }

        private boolean savesCache() {
            return extended || upgradingCache;
        }
    }
}
