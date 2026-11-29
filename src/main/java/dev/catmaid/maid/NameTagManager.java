package dev.catmaid.maid;

import dev.catmaid.util.Messages;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.World;
import org.bukkit.entity.TextDisplay;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 女仆头顶名牌。
 *
 * <p>为什么不用 {@code npc.setNameTagVisible(true)}：BetterModel 接管渲染后会把原版实体隐藏
 * （config 里 {@code player-hide-delay}），原版名牌跟着消失，蓝图 P8 那条方案在模型下不成立。
 * 这里改用独立的 {@link TextDisplay} 悬浮在头顶，位置由全局任务错峰跟随。
 *
 * <p>实体不持久化（{@code setPersistent(false)}）：避免服务器重启后世界文件里留下孤儿名牌，
 * 代价是区块卸载后会丢，所以每轮 tick 发现名牌不存在就重建。
 */
public final class NameTagManager {

    /** 错峰分母：每 tick 只处理 1/N 的女仆，分摊传送包与实体查询开销。 */
    private static final int STAGGER = 5;
    /** 主人名重比对周期：ticker/STAGGER 每 5 tick 进 1，对 40 取模 → 每只女仆每 200 tick（10 秒）比对一次。 */
    private static final int OWNER_RECHECK_ROUNDS = 40;
    /** remove/对账时实体查找未命中的重试上限（轮）：超过才丢账。每轮 = 一次 tick 处理该女仆。 */
    private static final int REMOVE_RETRY_LIMIT = 100;

    private final Plugin plugin;
    private final boolean enabled;
    private final float scale;
    private final double height;

    /** 名牌 PDC 标记（issue #12）：识别"这是本插件的名牌"——世界层对账 sweep 靠它区分
     *  自己的名牌与服务器里其他 TextDisplay。 */
    private final NamespacedKey tagKey;
    /** 名牌归属 PDC 标记（issue #12）：maidId → sweep 才知道游离名牌是谁的、该不该杀。 */
    private final NamespacedKey maidKey;
    /** maidId → TextDisplay 的实体 UUID。 */
    private final Map<UUID, UUID> displays = new HashMap<>();
    /** maidId → remove 时实体查找失败的连续轮数（issue #12）：未命中不丢账，N 轮后才放弃——
     *  区块卸载窗口/respawn 竞态里 Bukkit.getEntity 短暂查不到，立即丢账等于永久泄漏。 */
    private final Map<UUID, Integer> removeRetries = new HashMap<>();
    /** maidId → 上次写进名牌的好感等级：等级变了才重设文本，免得每 tick 刷一遍组件。 */
    private final Map<UUID, Integer> renderedLevels = new HashMap<>();
    /** maidId → 上次写进名牌的主人名：主人改名要跟着刷，但每 tick 查 OfflinePlayer 太重（issue #9）。 */
    private final Map<UUID, String> renderedOwners = new HashMap<>();
    /** 名牌（重）建成功后的回调（P11）：opt-out 玩家对新名牌要重新 hideEntity。
     *  由 CatMaidPlugin 接线到 MaidVisibilityManager，保持单向依赖。 */
    private java.util.function.Consumer<Maid> onSpawnCallback;
    private int ticker;

    public NameTagManager(Plugin plugin, FileConfiguration config) {
        this.plugin = plugin;
        this.enabled = config.getBoolean("nametag.enabled", true);
        this.scale = (float) config.getDouble("nametag.scale", 0.8);
        this.height = config.getDouble("nametag.height", 0.35);
        this.tagKey = new NamespacedKey(plugin, "nametag");
        this.maidKey = new NamespacedKey(plugin, "nametag_maid");
    }

    public boolean enabled() {
        return enabled;
    }

    /** P11：接线"名牌（重）建成功"回调（CatMaidPlugin 在两个管理器都就绪后调用）。 */
    public void setOnSpawnCallback(java.util.function.Consumer<Maid> callback) {
        this.onSpawnCallback = callback;
    }

    /** P11：取某女仆当前的名牌实体（没有或已失效返回 null），供可见性管理器枚举渲染实体。 */
    public TextDisplay displayEntity(Maid maid) {
        return find(maid);
    }

    public void start(Supplier<Collection<Maid>> source) {
        if (!enabled) {
            return;
        }
        plugin.getServer().getScheduler().runTaskTimer(plugin, () -> tick(source.get()), 1L, 1L);
        // #12：世界层对账兜底（每 40 tick 一轮）——跟踪表与实体脱钩后的最后回收路径。
        // 扫描量控制：每轮只看各已加载世界的 8 个错峰推进的区块，带 catmaid:nametag 标记
        // 但不在 displays 表内（或 maidId 查无此人）的 TextDisplay 一律回收
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::sweepOrphanDisplays, 40L, 40L);
    }

    /**
     * 世界层对账 sweep（issue #12）：跟踪表之外游离名牌的最后回收手段。
     *
     * <p>产生游离的窗口无法枚举穷尽（区块卸载、respawn 竞态、传送失败重试……），与其逐个堵，
     * 不如定期按 PDC 标记对账：名牌生成时都写了 {@code catmaid:nametag} + {@code catmaid:nametag_maid}，
     * sweep 只杀"带标记但账上没有（或 maidId 已不存在）"的实体，不会误伤其他插件的 TextDisplay。
     * 用 maidId 判断归属而不是 UUID：同一女仆重建名牌后旧 UUID 换了，但归属没变。
     */
    private void sweepOrphanDisplays() {
        List<World> worlds = plugin.getServer().getWorlds();
        if (worlds.isEmpty()) {
            return;
        }
        // 错峰推进：每轮偏移 +8，避免固定只扫同一批区块
        int offset = (sweepCursor++) * 8;
        for (World world : worlds) {
            Chunk[] loaded = world.getLoadedChunks();
            if (loaded.length == 0) {
                continue;
            }
            for (int i = 0; i < 8; i++) {
                Chunk chunk = loaded[(offset + i) % loaded.length];
                for (Entity entity : chunk.getEntities()) {
                    if (!(entity instanceof TextDisplay display) || !display.isValid()) {
                        continue;
                    }
                    var pdc = display.getPersistentDataContainer();
                    if (!pdc.has(tagKey, PersistentDataType.BYTE)) {
                        continue; // 不是本插件的名牌
                    }
                    String maidIdStr = pdc.get(maidKey, PersistentDataType.STRING);
                    UUID trackedMaid = maidIdStr == null ? null : UUID.fromString(maidIdStr);
                    // 账上还认它（同一女仆的现役名牌）→ 留着；查无此人或账已丢 → 回收
                    UUID tracked = trackedMaid == null ? null : displays.get(trackedMaid);
                    if (tracked != null && tracked.equals(entity.getUniqueId())) {
                        continue;
                    }
                    display.remove();
                }
            }
        }
    }
    private int sweepCursor;

    /** 由全局任务每 tick 调用；内部按 {@code npcId % STAGGER} 错峰。 */
    public void tick(Collection<Maid> maids) {
        if (!enabled) {
            return;
        }
        ticker++;
        Set<UUID> live = new HashSet<>();
        for (Maid maid : maids) {
            if (!maid.isAlive()) {
                continue;
            }
            live.add(maid.getId());
            // floorMod 而不是 %：npcId=-1 时 % 给出 -1，永远匹配不上 ticker 的 0..4，
            // update() 对这只女仆就永不执行——名牌一旦挂上便再走不到移除分支（issue #6）。
            // 各 BehaviorMode 的错峰都用 floorMod，这里对齐。
            if (Math.floorMod(maid.getNpcId(), STAGGER) != Math.floorMod(ticker, STAGGER)) {
                continue;
            }
            update(maid);
        }
        removeOrphans(live);
    }

    private void update(Maid maid) {
        LivingEntity entity = maid.entity();
        if (entity == null) {
            remove(maid);
            return;
        }
        TextDisplay display = find(maid);
        if (display == null || !display.isValid()) {
            // #12：重建前先对账——旧 UUID 若还能命中实体（isValid 为 false 的窗口期），先杀掉再
            // 覆盖，否则旧名牌就此游离，任何代码都无法再定位它
            UUID stale = displays.get(maid.getId());
            if (stale != null) {
                Entity staleEntity = Bukkit.getEntity(stale);
                if (staleEntity != null) {
                    staleEntity.remove();
                }
            }
            display = spawn(maid, entity);
            if (display == null) {
                return;
            }
            displays.put(maid.getId(), display.getUniqueId());
            removeRetries.remove(maid.getId());
            renderedLevels.put(maid.getId(), level(maid));
            renderedOwners.put(maid.getId(), ownerName(maid));
            // P11：名牌是新实体，通知可见性管理器对 opt-out 玩家补 hide
            if (onSpawnCallback != null) {
                onSpawnCallback.accept(maid);
            }
        } else if (renderedLevels.getOrDefault(maid.getId(), -1) != level(maid)) {
            // 好感度过档才换名字颜色（蓝图 P8：灰→白→黄→粉→红），不必每 tick 重设文本
            display.text(text(maid));
            renderedLevels.put(maid.getId(), level(maid));
            renderedOwners.put(maid.getId(), ownerName(maid));
        } else if (Math.floorDiv(ticker, STAGGER) % OWNER_RECHECK_ROUNDS == 0) {
            // issue #9：主人改名（原版改名 / 第三方插件）后名牌里的 {owner} 还是旧名。
            // 原版改名必须重进服（PlayerConnectionListener.onJoin 会即时刷），
            // 这里是插件改名的兜底：每 10 秒比对一次主人名，变了才重设文本。
            // ticker/STAGGER 在连续 5 个 tick 内扫过全部错峰槽位，每只女仆每周期恰好比一次。
            String rendered = renderedOwners.get(maid.getId());
            String current = ownerName(maid);
            if (current != null && !current.equals(rendered)) {
                display.text(text(maid));
                renderedLevels.put(maid.getId(), level(maid));
                renderedOwners.put(maid.getId(), current);
            }
        }
        display.teleport(targetLocation(entity));
    }

    private TextDisplay spawn(Maid maid, LivingEntity entity) {
        Location loc = targetLocation(entity);
        if (loc.getWorld() == null) {
            return null;
        }
        return loc.getWorld().spawn(loc, TextDisplay.class, display -> {
            display.setPersistent(false); // 不落盘，避免重启后残留孤儿名牌
            // #12：打 PDC 标记——识别与归属一步到位，世界层对账 sweep 靠它认出游离名牌
            display.getPersistentDataContainer().set(tagKey, PersistentDataType.BYTE, (byte) 1);
            display.getPersistentDataContainer().set(maidKey, PersistentDataType.STRING,
                    maid.getId().toString());
            display.setBillboard(Display.Billboard.CENTER);
            display.setSeeThrough(true);
            display.setShadowed(true);
            display.setDefaultBackground(false);
            display.setLineWidth(200);
            display.setTeleportDuration(3); // 让客户端插值，跟随更顺
            display.setTransformation(new Transformation(
                    new Vector3f(0f, 0f, 0f),
                    new AxisAngle4f(0f, 0f, 0f, 1f),
                    new Vector3f(scale, scale, scale),
                    new AxisAngle4f(0f, 0f, 0f, 1f)));
            display.text(text(maid));
        });
    }

    /** 女仆改名 / 换主人后刷新文字（颜色也会跟着当前好感等级重算）。 */
    public void refresh(Maid maid) {
        TextDisplay display = find(maid);
        if (display != null) {
            display.text(text(maid));
            renderedLevels.put(maid.getId(), level(maid));
            renderedOwners.put(maid.getId(), ownerName(maid));
        }
    }

    public void remove(Maid maid) {
        renderedLevels.remove(maid.getId());
        renderedOwners.remove(maid.getId());
        UUID displayId = displays.get(maid.getId());
        if (displayId == null) {
            return;
        }
        Entity entity = Bukkit.getEntity(displayId);
        if (entity != null) {
            entity.remove();
            displays.remove(maid.getId());
            removeRetries.remove(maid.getId());
            return;
        }
        // #12：查找未命中（区块卸载窗口/respawn 竞态）不丢账——账一丢实体就永久游离。
        // 保留表项交给下一轮 removeOrphans 重试，连续 N 轮仍找不到才认输（此时实体多半
        // 真没了，或者由 sweep 的世界层对账兜底回收）
        int retries = removeRetries.merge(maid.getId(), 1, Integer::sum);
        if (retries >= REMOVE_RETRY_LIMIT) {
            displays.remove(maid.getId());
            removeRetries.remove(maid.getId());
        }
    }

    public void shutdown() {
        for (UUID displayId : displays.values()) {
            Entity entity = Bukkit.getEntity(displayId);
            if (entity != null) {
                entity.remove();
            }
        }
        displays.clear();
        removeRetries.clear();
        renderedLevels.clear();
        renderedOwners.clear();
    }

    private void removeOrphans(Set<UUID> live) {
        Iterator<Map.Entry<UUID, UUID>> it = displays.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, UUID> entry = it.next();
            if (live.contains(entry.getKey())) {
                continue;
            }
            Entity entity = Bukkit.getEntity(entry.getValue());
            if (entity != null) {
                entity.remove();
                it.remove();
                removeRetries.remove(entry.getKey());
                continue;
            }
            // #12：与 remove() 同理——实体暂时查不到不等于没了，保留表项等下一轮，
            // 超过重试上限才丢账（丢账后的实体由 sweep 按 PDC 标记回收）
            int retries = removeRetries.merge(entry.getKey(), 1, Integer::sum);
            if (retries >= REMOVE_RETRY_LIMIT) {
                it.remove();
                removeRetries.remove(entry.getKey());
            }
        }
    }

    private TextDisplay find(Maid maid) {
        UUID displayId = displays.get(maid.getId());
        if (displayId == null) {
            return null;
        }
        Entity entity = Bukkit.getEntity(displayId);
        if (entity instanceof TextDisplay display && display.isValid()) {
            return display;
        }
        return null;
    }

    private Location targetLocation(LivingEntity entity) {
        return entity.getLocation().add(0, entity.getHeight() + height, 0);
    }

    private Component text(Maid maid) {
        return Messages.get("nametag.format", Map.of(
                "owner", ownerName(maid),
                "name", coloredName(maid)));
    }

    /**
     * 名字按好感等级上色（蓝图 P8 打磨项：灰→白→黄→粉→红）。
     *
     * <p>颜色模板在 messages.yml 的 {@code nametag.name-colors}（0 起，档数不够时取最后一档），
     * 之所以先拼字符串再整体解析：{@code nametag.format} 里还有 {owner} 的标签，
     * 分两次解析会让嵌套标签互相打断。
     */
    private String coloredName(Maid maid) {
        List<String> colors = Messages.rawList("nametag.name-colors");
        if (colors.isEmpty()) {
            return maid.getName();
        }
        String template = colors.get(Math.min(level(maid), colors.size() - 1));
        return template.replace("{name}", maid.getName());
    }

    private static int level(Maid maid) {
        return AffectionTable.level(maid.getAffection());
    }

    private String ownerName(Maid maid) {
        if (maid.getOwnerUuid() == null) {
            return "主人";
        }
        String name = Bukkit.getOfflinePlayer(maid.getOwnerUuid()).getName();
        return name == null ? "主人" : name;
    }
}
