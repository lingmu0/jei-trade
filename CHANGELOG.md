# Changelog

## 1.0.3 - Minecraft 1.21.1 (NeoForge)

### Fixed
- Discover trades added while villagers and wandering traders generate offers, including trades from Custom Villager Trades and other mods that use the same generation path.
- Refresh older trade caches automatically and merge newly discovered offers while preserving existing discoveries.
- Process trade previews in batches on the server thread and skip structure searches during exploration map previews.
