package net.xuwu.jei_trade;

import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Versioned, global binary cache for the completed synchronized trade catalog. */
final class TradeCatalogCache {
    private static final int MAGIC = 0x4A544344; // JTCD
    private static final int PRE_RUNTIME_DISCOVERY_VERSION = 3;
    private static final int FORMAT_VERSION = 4;
    private static final int MAX_RECIPES = 100_000;
    private static final long MAX_CACHE_BYTES = 256L * 1024L * 1024L;
    private static final String CACHE_FILE = "trade_catalog-1.21.1.bin";

    private TradeCatalogCache() {
    }

    static Path path(MinecraftServer server) {
        return server.getServerDirectory()
                .resolve("config").resolve(Jei_trade.MODID).resolve(CACHE_FILE);
    }

    static Optional<CachedCatalog> load(Path path, RegistryAccess registryAccess) throws IOException {
        if (!Files.isRegularFile(path)) return Optional.empty();
        long size = Files.size(path);
        if (size <= 0 || size > MAX_CACHE_BYTES) {
            throw new IOException("Trade cache has invalid size: " + size);
        }

        byte[] bytes = Files.readAllBytes(path);
        RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(
                Unpooled.wrappedBuffer(bytes), registryAccess);
        try {
            if (buffer.readInt() != MAGIC) throw new IOException("Trade cache magic does not match");
            int version = buffer.readVarInt();
            if (version != FORMAT_VERSION && version != PRE_RUNTIME_DISCOVERY_VERSION) {
                throw new IOException("Unsupported trade cache format: " + version);
            }
            int count = buffer.readVarInt();
            if (count < 0 || count > MAX_RECIPES) {
                throw new IOException("Trade cache recipe count is invalid: " + count);
            }
            List<TradeRecipe> recipes = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                TradeRecipe recipe = TradeRecipe.read(buffer);
                // Older caches stored common/rare pool numbers as wandering trader levels.
                if (version == PRE_RUNTIME_DISCOVERY_VERSION) recipe = recipe.withoutWandererTier();
                recipes.add(recipe);
            }
            return Optional.of(new CachedCatalog(version, List.copyOf(recipes)));
        } catch (RuntimeException ex) {
            throw new IOException("Could not decode trade cache", ex);
        } finally {
            buffer.release();
        }
    }

    static void save(Path path, List<TradeRecipe> recipes, RegistryAccess registryAccess) throws IOException {
        save(path, recipes, FORMAT_VERSION, registryAccess);
    }

    private static void save(Path path, List<TradeRecipe> recipes, int version, RegistryAccess registryAccess) throws IOException {
        RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), registryAccess);
        byte[] bytes;
        try {
            buffer.writeInt(MAGIC);
            buffer.writeVarInt(version);
            int count = Math.min(recipes.size(), MAX_RECIPES);
            buffer.writeVarInt(count);
            for (int i = 0; i < count; i++) recipes.get(i).write(buffer);
            if (buffer.readableBytes() > MAX_CACHE_BYTES) {
                throw new IOException("Trade cache exceeds " + MAX_CACHE_BYTES + " bytes");
            }
            bytes = new byte[buffer.readableBytes()];
            buffer.getBytes(buffer.readerIndex(), bytes);
        } finally {
            buffer.release();
        }

        Files.createDirectories(path.getParent());
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Adds newly observed trades to an existing cache without creating a cache on normal startup. */
    static boolean mergeAndSaveIfPresent(Path path, List<TradeRecipe> additions,
                                         RegistryAccess registryAccess) throws IOException {
        Optional<CachedCatalog> cached = load(path, registryAccess);
        if (cached.isEmpty()) return false;

        Map<String, TradeRecipe> merged = new LinkedHashMap<>();
        for (TradeRecipe recipe : cached.get().recipes()) {
            TradeRecipe previous = merged.get(recipe.fingerprint());
            merged.put(recipe.fingerprint(), previous == null
                    ? recipe : TradeRecipe.merge(previous, recipe));
        }

        boolean changed = false;
        for (TradeRecipe recipe : additions) {
            String fingerprint = recipe.fingerprint();
            TradeRecipe previous = merged.get(fingerprint);
            if (previous == null) {
                if (merged.size() >= MAX_RECIPES) continue;
                merged.put(fingerprint, recipe);
                changed = true;
                continue;
            }

            TradeRecipe updated = TradeRecipe.merge(previous, recipe);
            if (updated != previous) {
                merged.put(fingerprint, updated);
                changed = true;
            }
        }

        if (changed) save(path, new ArrayList<>(merged.values()), cached.get().version(), registryAccess);
        return changed;
    }

    record CachedCatalog(int version, List<TradeRecipe> recipes) {
        boolean needsDiscoveryRefresh() {
            return version == PRE_RUNTIME_DISCOVERY_VERSION;
        }
    }

}
