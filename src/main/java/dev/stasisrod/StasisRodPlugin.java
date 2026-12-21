package dev.stasisrod;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.AnaloguePowerable;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Powerable;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Stasis Rod:
 *  1. Cast a fishing rod so the bobber lands on a pressure plate.
 *  2. The rod in your hand becomes a "Stasis" rod (same enchants and durability)
 *     and the plate is pushed down and held there.
 *  3. Cast the Stasis rod again and reel it back in to release that plate.
 * Every rod gets its own ID, so each rod holds its own plate.
 */
public final class StasisRodPlugin extends JavaPlugin implements Listener {

    private static final String STASIS_NAME = "Stasis";

    private NamespacedKey rodKey;   // id of the rod (marks it as a Stasis rod)
    private NamespacedKey nameKey;  // the rod's original name, so it can be restored

    /** rod id -> plate key */
    private final Map<UUID, String> rodToPlate = new HashMap<>();
    /** plate key -> rod id */
    private final Map<String, UUID> plateToRod = new HashMap<>();
    /** bobber id -> rod id, for bobbers cast with a Stasis rod (reeling these in releases the plate) */
    private final Map<UUID, UUID> armedHooks = new HashMap<>();

    private File dataFile;

    @Override
    public void onEnable() {
        rodKey = new NamespacedKey(this, "stasis_rod_id");
        nameKey = new NamespacedKey(this, "stasis_original_name");

        getDataFolder().mkdirs();
        dataFile = new File(getDataFolder(), "bindings.yml");
        loadBindings();

        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        saveBindings();
    }

    // ------------------------------------------------------------------
    // Binding: bobber lands on a pressure plate
    // ------------------------------------------------------------------

    @EventHandler(ignoreCancelled = true)
    public void onHookHit(ProjectileHitEvent event) {
        if (!(event.getEntity() instanceof FishHook hook)) return;
        if (!(hook.getShooter() instanceof Player player)) return;

        Block hit = event.getHitBlock();
        if (hit == null) return;

        Block plate = findPlate(hit, event.getHitBlockFace());
        if (plate == null) return;

        String plateKey = keyOf(plate);
        if (plateToRod.containsKey(plateKey)) return; // already held by another rod

        PlayerInventory inv = player.getInventory();
        EquipmentSlot slot;
        if (isBindable(inv.getItemInMainHand())) {
            slot = EquipmentSlot.HAND;
        } else if (isBindable(inv.getItemInOffHand())) {
            slot = EquipmentSlot.OFF_HAND;
        } else {
            return;
        }

        UUID rodId = UUID.randomUUID();
        ItemStack stasisRod = makeStasis(inv.getItem(slot).clone(), rodId);
        inv.setItem(slot, stasisRod);

        rodToPlate.put(rodId, plateKey);
        plateToRod.put(plateKey, rodId);
        saveBindings();

        setPlate(plate, true);
        player.sendActionBar(Component.text("Stasis engaged", NamedTextColor.AQUA));
    }

    // ------------------------------------------------------------------
    // Releasing: cast the Stasis rod, then reel it back in
    // ------------------------------------------------------------------

    @EventHandler
    public void onFish(PlayerFishEvent event) {
        FishHook hook = event.getHook();
        PlayerFishEvent.State state = event.getState();

        if (state == PlayerFishEvent.State.FISHING) {
            // Just cast. If it's a bound Stasis rod, remember this bobber.
            UUID rodId = heldBoundRodId(event.getPlayer());
            if (rodId != null) armedHooks.put(hook.getUniqueId(), rodId);
            return;
        }

        String name = state.name();
        if (name.equals("BITE") || name.equals("LURED")) return; // not a reel-in

        // Anything else means the bobber is being reeled in
        UUID rodId = armedHooks.remove(hook.getUniqueId());
        if (rodId != null) release(rodId, event.getPlayer());
    }

    @EventHandler
    public void onHookRemoved(EntityRemoveEvent event) {
        if (event.getEntity() instanceof FishHook) {
            armedHooks.remove(event.getEntity().getUniqueId());
        }
    }

    private void release(UUID rodId, Player player) {
        String plateKey = rodToPlate.remove(rodId);
        if (plateKey != null) {
            plateToRod.remove(plateKey);
            Block plate = blockFromKey(plateKey);
            if (plate != null && Tag.PRESSURE_PLATES.isTagged(plate.getType())) {
                setPlate(plate, false);
            }
            saveBindings();
        }

        // Turn the rod back into a normal one
        PlayerInventory inv = player.getInventory();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack item = inv.getItem(i);
            if (rodId.equals(getRodId(item))) {
                revert(item);
                inv.setItem(i, item);
            }
        }
        player.sendActionBar(Component.text("Stasis released", NamedTextColor.GRAY));
    }

    // ------------------------------------------------------------------
    // Keep bound plates held down
    // ------------------------------------------------------------------

    @EventHandler
    public void onRedstone(BlockRedstoneEvent event) {
        if (plateToRod.isEmpty()) return;
        if (plateToRod.containsKey(keyOf(event.getBlock())) && event.getNewCurrent() < 15) {
            event.setNewCurrent(15);
        }
    }

    // If a held plate is destroyed or replaced, forget the binding.

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        unbindPlate(event.getBlock());
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        unbindPlate(event.getBlockPlaced());
    }

    @EventHandler(ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent event) {
        for (Block b : event.blockList()) unbindPlate(b);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        for (Block b : event.blockList()) unbindPlate(b);
    }

    private void unbindPlate(Block block) {
        if (plateToRod.isEmpty()) return;
        UUID rodId = plateToRod.remove(keyOf(block));
        if (rodId != null) {
            rodToPlate.remove(rodId);
            saveBindings();
        }
    }

    // ------------------------------------------------------------------
    // Plates
    // ------------------------------------------------------------------

    private Block findPlate(Block hit, BlockFace face) {
        if (face != null) {
            Block above = hit.getRelative(face);
            if (Tag.PRESSURE_PLATES.isTagged(above.getType())) return above;
        }
        if (Tag.PRESSURE_PLATES.isTagged(hit.getType())) return hit;
        return null;
    }

    private void setPlate(Block plate, boolean pressed) {
        BlockData data = plate.getBlockData();
        if (data instanceof AnaloguePowerable analogue) {
            analogue.setPower(pressed ? analogue.getMaximumPower() : 0);
        } else if (data instanceof Powerable powerable) {
            powerable.setPowered(pressed);
        } else {
            return;
        }
        plate.setBlockData(data, true);

        plate.getWorld().playSound(
                plate.getLocation().add(0.5, 0.1, 0.5),
                pressed ? Sound.BLOCK_STONE_PRESSURE_PLATE_CLICK_ON : Sound.BLOCK_STONE_PRESSURE_PLATE_CLICK_OFF,
                SoundCategory.BLOCKS, 0.3f, pressed ? 0.6f : 0.5f);
    }

    // ------------------------------------------------------------------
    // Rod items
    // ------------------------------------------------------------------

    private UUID getRodId(ItemStack item) {
        if (item == null || item.getType() != Material.FISHING_ROD || !item.hasItemMeta()) return null;
        String raw = item.getItemMeta().getPersistentDataContainer().get(rodKey, PersistentDataType.STRING);
        if (raw == null) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** A fishing rod that is not currently holding a plate. */
    private boolean isBindable(ItemStack item) {
        if (item == null || item.getType() != Material.FISHING_ROD) return false;
        UUID id = getRodId(item);
        return id == null || !rodToPlate.containsKey(id);
    }

    private UUID heldBoundRodId(Player player) {
        PlayerInventory inv = player.getInventory();
        UUID id = getRodId(inv.getItemInMainHand());
        if (id != null && rodToPlate.containsKey(id)) return id;
        id = getRodId(inv.getItemInOffHand());
        if (id != null && rodToPlate.containsKey(id)) return id;
        return null;
    }

    /** Same item (enchants, durability, everything), just renamed and tagged. */
    private ItemStack makeStasis(ItemStack rod, UUID rodId) {
        rod.editMeta(meta -> {
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            if (!pdc.has(rodKey, PersistentDataType.STRING)) {
                Component original = meta.displayName();
                pdc.set(nameKey, PersistentDataType.STRING,
                        original == null ? "" : GsonComponentSerializer.gson().serialize(original));
            }
            pdc.set(rodKey, PersistentDataType.STRING, rodId.toString());
            meta.displayName(Component.text(STASIS_NAME, NamedTextColor.AQUA)
                    .decoration(TextDecoration.ITALIC, false));
        });
        return rod;
    }

    private void revert(ItemStack rod) {
        rod.editMeta(meta -> {
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            String json = pdc.get(nameKey, PersistentDataType.STRING);
            if (json == null || json.isEmpty()) {
                meta.displayName(null);
            } else {
                meta.displayName(GsonComponentSerializer.gson().deserialize(json));
            }
            pdc.remove(nameKey);
            pdc.remove(rodKey);
        });
    }

    // ------------------------------------------------------------------
    // Saving
    // ------------------------------------------------------------------

    private static String keyOf(Block b) {
        return b.getWorld().getName() + ";" + b.getX() + ";" + b.getY() + ";" + b.getZ();
    }

    private Block blockFromKey(String key) {
        String[] p = key.split(";");
        if (p.length != 4) return null;
        World world = Bukkit.getWorld(p[0]);
        if (world == null) return null;
        try {
            return world.getBlockAt(Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void loadBindings() {
        rodToPlate.clear();
        plateToRod.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection section = cfg.getConfigurationSection("bindings");
        if (section == null) return;
        for (String id : section.getKeys(false)) {
            String plateKey = section.getString(id);
            if (plateKey == null) continue;
            try {
                UUID rodId = UUID.fromString(id);
                rodToPlate.put(rodId, plateKey);
                plateToRod.put(plateKey, rodId);
            } catch (IllegalArgumentException ignored) {
                // skip bad entry
            }
        }
    }

    private void saveBindings() {
        YamlConfiguration cfg = new YamlConfiguration();
        for (Map.Entry<UUID, String> e : rodToPlate.entrySet()) {
            cfg.set("bindings." + e.getKey(), e.getValue());
        }
        try {
            cfg.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Could not save bindings.yml: " + ex.getMessage());
        }
    }
}
