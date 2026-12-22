package kr.landclaim;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 부동산 플러그인
 * - 막대기를 들고 우클릭 → 채팅에 "예" → 땅(4청크, 2x2) 구매
 * - 산 땅은 주인만 블록을 부수고 놓을 수 있음
 *   (다른 사람이 부수면 취소되어 아이템이 안 나오고 블록이 그대로 유지됨)
 */
public class LandClaim extends JavaPlugin implements Listener {

    private static final String PREFIX = "§a[부동산] §f";
    /** 한 변의 청크 수. 2 = 2x2 = 4청크 */
    private static final int PLOT_CHUNKS = 2;

    private record PlotKey(String world, int x, int z) {}
    private record Plot(UUID owner, String ownerName) {}
    private record Pending(PlotKey key, long expiresAt) {}
    private record Price(Material material, int amount, String label) {}

    private final Map<PlotKey, Plot> plots = new HashMap<>();
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private YamlConfiguration settings;

    @Override
    public void onEnable() {
        loadSettings();
        loadPlots();
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("부동산 플러그인 켜짐. 땅 " + plots.size() + "개 불러옴");
    }

    // ---------- 설정 / 저장 ----------
    private void loadSettings() {
        getDataFolder().mkdirs();
        File f = new File(getDataFolder(), "settings.yml");
        settings = YamlConfiguration.loadConfiguration(f);
        settings.addDefault("price.iron", 30);
        settings.addDefault("price.emerald", 3);
        settings.addDefault("price.diamond", 10);
        settings.addDefault("confirm-seconds", 30);
        settings.addDefault("build-on-unowned", true);
        settings.options().copyDefaults(true);
        try {
            settings.save(f);
        } catch (IOException ex) {
            getLogger().warning("settings.yml 저장 실패: " + ex.getMessage());
        }
    }

    private void loadPlots() {
        File f = new File(getDataFolder(), "plots.yml");
        if (!f.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        for (Map<?, ?> m : y.getMapList("plots")) {
            try {
                String world = String.valueOf(m.get("world"));
                int x = ((Number) m.get("x")).intValue();
                int z = ((Number) m.get("z")).intValue();
                UUID owner = UUID.fromString(String.valueOf(m.get("owner")));
                String name = String.valueOf(m.get("name"));
                plots.put(new PlotKey(world, x, z), new Plot(owner, name));
            } catch (Exception ex) {
                getLogger().warning("땅 데이터 하나를 읽지 못했어요: " + ex.getMessage());
            }
        }
    }

    private void savePlots() {
        YamlConfiguration y = new YamlConfiguration();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<PlotKey, Plot> e : plots.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("world", e.getKey().world());
            m.put("x", e.getKey().x());
            m.put("z", e.getKey().z());
            m.put("owner", e.getValue().owner().toString());
            m.put("name", e.getValue().ownerName());
            list.add(m);
        }
        y.set("plots", list);
        try {
            getDataFolder().mkdirs();
            y.save(new File(getDataFolder(), "plots.yml"));
        } catch (IOException ex) {
            getLogger().warning("plots.yml 저장 실패: " + ex.getMessage());
        }
    }

    // ---------- 땅 계산 ----------
    private PlotKey keyAt(String world, int blockX, int blockZ) {
        return new PlotKey(world,
                Math.floorDiv(blockX >> 4, PLOT_CHUNKS),
                Math.floorDiv(blockZ >> 4, PLOT_CHUNKS));
    }

    private Plot plotAt(Block b) {
        return plots.get(keyAt(b.getWorld().getName(), b.getX(), b.getZ()));
    }

    private String rangeText(PlotKey k) {
        int size = PLOT_CHUNKS * 16;
        int minX = k.x() * size;
        int minZ = k.z() * size;
        return "X " + minX + "~" + (minX + size - 1) + ", Z " + minZ + "~" + (minZ + size - 1);
    }

    private List<Price> prices() {
        return List.of(
                new Price(Material.IRON_INGOT, settings.getInt("price.iron", 30), "철 주괴"),
                new Price(Material.EMERALD, settings.getInt("price.emerald", 3), "에메랄드"),
                new Price(Material.DIAMOND, settings.getInt("price.diamond", 10), "다이아"));
    }

    private String priceText() {
        List<String> parts = new ArrayList<>();
        for (Price p : prices()) parts.add(p.label() + " " + p.amount() + "개");
        return String.join(" / ", parts);
    }

    // ---------- 구매: 막대기 우클릭 ----------
    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK && e.getAction() != Action.RIGHT_CLICK_AIR) return;
        ItemStack item = e.getItem();
        if (item == null || item.getType() != Material.STICK) return;

        Player p = e.getPlayer();
        // 양손에 막대기가 있을 때 두 번 처리되지 않게
        if (e.getHand() == EquipmentSlot.OFF_HAND
                && p.getInventory().getItemInMainHand().getType() == Material.STICK) return;

        Location loc = p.getLocation();
        PlotKey key = keyAt(loc.getWorld().getName(), loc.getBlockX(), loc.getBlockZ());
        Plot owned = plots.get(key);
        if (owned != null) {
            if (owned.owner().equals(p.getUniqueId())) {
                p.sendMessage(PREFIX + "§a이미 내 땅이에요. (" + rangeText(key) + ")");
            } else {
                p.sendMessage(PREFIX + "§c이미 " + owned.ownerName() + "님의 땅이에요.");
            }
            return;
        }

        int sec = settings.getInt("confirm-seconds", 30);
        pending.put(p.getUniqueId(), new Pending(key, System.currentTimeMillis() + sec * 1000L));
        p.sendMessage(PREFIX + "§e그 땅을 사시겠습니까? §7(4청크 / " + rangeText(key) + ")");
        p.sendMessage("§f가격: §b" + priceText() + " §f중 하나");
        p.sendMessage("§a채팅창에 '예'라고 입력하면 구매돼요. §7('아니오'는 취소, " + sec + "초 안에)");
    }

    @EventHandler
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        Pending pd = pending.get(p.getUniqueId());
        if (pd == null) return;

        String msg = PlainTextComponentSerializer.plainText().serialize(e.message())
                .trim().replaceAll("[.!?~ ]+$", "");
        boolean yes = msg.equals("예") || msg.equals("네") || msg.equalsIgnoreCase("yes");
        boolean no = msg.equals("아니오") || msg.equals("아니요") || msg.equals("취소")
                || msg.equalsIgnoreCase("no");
        if (!yes && !no) return;

        e.setCancelled(true); // "예"가 채팅창에 보이지 않게
        Bukkit.getScheduler().runTask(this, () -> handleAnswer(p, yes));
    }

    private void handleAnswer(Player p, boolean yes) {
        Pending pd = pending.remove(p.getUniqueId());
        if (pd == null) return;

        if (!yes) {
            p.sendMessage(PREFIX + "구매를 취소했어요.");
            return;
        }
        if (System.currentTimeMillis() > pd.expiresAt()) {
            p.sendMessage(PREFIX + "§c시간이 지났어요. 막대기로 다시 우클릭해 주세요.");
            return;
        }
        Plot already = plots.get(pd.key());
        if (already != null) {
            p.sendMessage(PREFIX + "§c그 사이에 " + already.ownerName() + "님이 먼저 샀어요.");
            return;
        }

        for (Price pr : prices()) {
            if (count(p, pr.material()) >= pr.amount()) {
                take(p, pr.material(), pr.amount());
                plots.put(pd.key(), new Plot(p.getUniqueId(), p.getName()));
                savePlots();
                p.sendMessage(PREFIX + "§a땅을 샀어요! §7(" + rangeText(pd.key()) + ")");
                p.sendMessage("§f결제: " + pr.label() + " " + pr.amount() + "개");
                return;
            }
        }
        p.sendMessage(PREFIX + "§c재료가 부족해요. 필요: " + priceText() + " 중 하나");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        pending.remove(e.getPlayer().getUniqueId());
    }

    // ---------- 보호 ----------
    private boolean canBuild(Player p, Block b) {
        if (p.isPermissionSet("landclaim.bypass") && p.hasPermission("landclaim.bypass")) return true;
        Plot plot = plotAt(b);
        if (plot == null) return settings.getBoolean("build-on-unowned", true);
        return plot.owner().equals(p.getUniqueId());
    }

    private void deny(Player p, Block b) {
        Plot plot = plotAt(b);
        String msg = plot == null
                ? "§c주인이 없는 땅에서는 건설할 수 없어요. 막대기로 우클릭해서 땅을 사세요."
                : "§c이 땅은 " + plot.ownerName() + "님의 땅이에요.";
        p.sendActionBar(LegacyComponentSerializer.legacySection().deserialize(msg));
    }

    /** 취소하면 블록이 그대로 남고 아이템도 안 나옴 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock())) {
            e.setCancelled(true);
            deny(e.getPlayer(), e.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlockPlaced())) {
            e.setCancelled(true);
            deny(e.getPlayer(), e.getBlockPlaced());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock())) {
            e.setCancelled(true);
            deny(e.getPlayer(), e.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock())) {
            e.setCancelled(true);
            deny(e.getPlayer(), e.getBlock());
        }
    }

    /** 산 땅은 폭발로도 부서지지 않게 */
    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(b -> plotAt(b) != null);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> plotAt(b) != null);
    }

    // ---------- 인벤토리 ----------
    private int count(Player p, Material m) {
        int c = 0;
        for (ItemStack it : p.getInventory().getStorageContents()) {
            if (it != null && it.getType() == m) c += it.getAmount();
        }
        return c;
    }

    private void take(Player p, Material m, int amount) {
        int left = amount;
        ItemStack[] contents = p.getInventory().getStorageContents();
        for (int i = 0; i < contents.length && left > 0; i++) {
            ItemStack it = contents[i];
            if (it == null || it.getType() != m) continue;
            int remove = Math.min(it.getAmount(), left);
            it.setAmount(it.getAmount() - remove);
            if (it.getAmount() <= 0) contents[i] = null;
            left -= remove;
        }
        p.getInventory().setStorageContents(contents);
    }
}
