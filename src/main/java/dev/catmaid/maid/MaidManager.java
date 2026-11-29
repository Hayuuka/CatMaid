package dev.catmaid.maid;

import dev.catmaid.behavior.BehaviorManager;
import dev.catmaid.data.MaidRepository;
import dev.catmaid.dialogue.DialogueManager;
import dev.catmaid.event.MaidRemoveEvent;
import dev.catmaid.event.MaidSummonEvent;
import net.citizensnpcs.api.CitizensAPI;
import net.citizensnpcs.api.npc.NPC;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Logger;

/**
 * 女仆的召唤、移除、查询与持久化调度。
 *
 * <p>所有方法都必须在主线程调用：里面碰 NPC / 实体 / 粒子。
 */
public final class MaidManager {

    private final MaidRepository repository;
    private final ModelRegistry models;
    private final ModelApplier modelApplier;
    private final BehaviorManager behavior;
    private final DialogueManager dialogue;
    private final MaidVisibilityManager visibility;
    private final FileConfiguration config;
    private final Logger logger;

    private final Map<UUID, Maid> maids = new ConcurrentHashMap<>();
    /** 还没挂上 NPC 的女仆，由 CatMaidPlugin 的轮询任务逐个消化。 */
    private final Set<UUID> awaitingNpc = ConcurrentHashMap.newKeySet();

    public MaidManager(MaidRepository repository, ModelRegistry models, ModelApplier modelApplier,
                       BehaviorManager behavior, DialogueManager dialogue,
                       MaidVisibilityManager visibility,
                       FileConfiguration config, Logger logger) {
        this.repository = repository;
        this.models = models;
        this.modelApplier = modelApplier;
        this.behavior = behavior;
        this.dialogue = dialogue;
        this.visibility = visibility;
        this.config = config;
        this.logger = logger;
    }

    // ---- 生命周期 ----

    /** onEnable 调用：把库里的女仆读进内存。 */
    public void loadAll() {
        for (Maid maid : repository.loadAll()) {
            maid.setMaxHealth(maxHealth());
            maids.put(maid.getId(), maid);
            // #10：铃铛/收纳态的女仆 NPC 已被销毁（不再依赖 Citizens 注册表），不进恢复队列；
            // 活着的等 Citizens 就绪后恢复。placeAt 会在复活/释放时按需重建 NPC。
            if (maid.isAlive() && !maid.isStored()) {
                awaitingNpc.add(maid.getId());
            }
        }
        logger.info("已载入 " + maids.size() + " 只女仆");
    }

    /**
     * 实体就绪后要补的东西：装备写回 + 血量上限（细节见 {@link Maid#applyVitals()}）。
     *
     * <p>所有生成实体的路径都要调这里——恢复、召唤、上线补挂、铃铛复活。漏一处就会出现
     * "她只有 20 血"或"血条 20/40"，而且只在某些路径下复现，极难排查（api-facts 20.9-A5）。
     */
    public void onEntityReady(Maid maid) {
        maid.applyVitals();
        // P11：新实体产生处要重新施加 hide（blueprint 11.2）——恢复/召唤/上线补挂/复活
        // 四条路径都过这里，MaidTrait#onSpawn 也委托到本方法，换模型走 GuiManager 的
        // onEntityReady 补挂，挂点遗漏由可见性管理器的 sweep 对账兜底
        visibility.hideMaidFromOptedOut(maid);
    }

    /**
     * 恢复一轮：把还在等待的 alive 女仆挂上 NPC。
     *
     * <p>Citizens 是异步加载 NPC 的（启动后数秒才完成），所以这里不能"查不到就重建"，
     * 必须由调用方轮询，等 Citizens 就绪；{@code allowRecreate} 为 true 时才允许重建兜底。
     *
     * @return 是否所有待恢复的女仆都已处理完（true 表示轮询可以停了）
     */
    public boolean restoreNpcs(boolean allowRecreate) {
        boolean pending = false;
        for (UUID maidId : awaitingNpc) {
            Maid maid = maids.get(maidId);
            if (maid == null || !maid.isAlive()) {
                awaitingNpc.remove(maidId);
                continue;
            }
            NPC npc = findNpc(maid);
            if (npc == null) {
                if (!allowRecreate) {
                    pending = true;
                    continue;
                }
                npc = recreate(maid);
            }
            attach(maid, npc);
            awaitingNpc.remove(maidId);
        }
        return !pending;
    }

    /**
     * 兜底任务（常驻 5 秒一轮，issue #1）：把"不该有实体"的女仆的 Citizens 注册项销毁掉。
     *
     * <p>#10 根治：Citizens API 的 despawn <b>不持久化</b>"别再复活她"（build 4269 的
     * {@code Spawned} trait 没有 save/load，启动载入无条件按存档位置复活注册表 NPC），所以
     * "despawn 保留注册"策略下幽灵身体每次启动/区块重载都会回来，兜底任务只能无限压制。
     * 唯一可靠的出口是 {@code npc.destroy()}——注册项没了，Citizens 就再也不会重建她。
     * 本方法幂等（注册项已销毁的直接跳过），顺带兜住运行期任何"不该有实体的女仆被 spawn
     * 出来"的路径；复活/释放时由 {@link #placeAt} 按需重建 NPC。
     */
    public void despawnHiddenNpcs() {
        for (Maid maid : maids.values()) {
            if ((maid.isAlive() && !maid.isStored()) || maid.getNpcId() < 0) {
                continue;
            }
            NPC npc = CitizensAPI.getNPCRegistry().getById(maid.getNpcId());
            if (npc == null) {
                continue;
            }
            boolean wasSpawned = npc.isSpawned();
            npc.destroy();
            logger.info("已销毁" + (maid.isStored() ? "收纳态" : "铃铛态") + "女仆 "
                    + maid.getName() + " 的 NPC 注册项" + (wasSpawned ? "（含幽灵实体）" : "")
                    + "（NPC " + npc.getId() + "），防止 Citizens 复活");
        }
    }

    /** 先按 id 查；id 对不上（Citizens 存档重排 / NPC 被清理后又重建过）时按 trait 里的 maidId 反查。 */
    private NPC findNpc(Maid maid) {        NPC byId = CitizensAPI.getNPCRegistry().getById(maid.getNpcId());
        if (byId != null) {
            return byId;
        }
        for (NPC candidate : CitizensAPI.getNPCRegistry()) {
            MaidTrait trait = candidate.getTraitNullable(MaidTrait.class);
            if (trait != null && maid.getId().toString().equals(trait.maidId())) {
                return candidate;
            }
        }
        return null;
    }

    /** 绑定 trait、按需生成、写回模型与装备。 */
    private void attach(Maid maid, NPC npc) {
        npc.getOrAddTrait(MaidTrait.class).bind(maid);
        maid.setNpcId(npc.getId());
        if (!npc.isSpawned()) {
            Location target = maid.getHome() != null ? maid.getHome() : fallbackSpawn();
            if (target == null || target.getWorld() == null) {
                logger.warning("女仆 " + maid.getName() + " 找不到可用世界，跳过生成");
                return;
            }
            npc.spawn(target);
        }
        modelApplier.apply(npc, maid.getModelId());
        onEntityReady(maid);
    }

    // ---- 召唤 / 移除 ----

    /** 蓝图签名；内部转调 summonFor。返回 null 表示超出上限或模型池为空。 */
    public Maid summon(Player owner, String modelId, Location loc) {
        return summonFor(owner, modelId, loc);
    }

    /**
     * 管理员可给离线玩家召唤（控制台验收要用），所以参数放宽到 OfflinePlayer。
     *
     * @return 召唤失败返回 null，调用方负责给用户提示
     */
    public Maid summonFor(OfflinePlayer owner, String modelId, Location loc) {
        int globalCap = config.getInt("performance.global-maid-cap", 60);
        if (maids.size() >= globalCap) {
            logger.warning("已达全局女仆上限 " + globalCap + "，拒绝召唤");
            return null;
        }
        if (byOwner(owner.getUniqueId()).size() >= maxPerPlayer()) {
            return null;
        }
        String resolvedModel = modelId == null || modelId.isBlank() ? models.random() : modelId;
        if (resolvedModel == null) {
            logger.warning("config.yml 的 models 为空，无法召唤");
            return null;
        }

        Location spawn = loc.clone();
        Maid maid = new Maid(UUID.randomUUID());
        maid.setOwnerUuid(owner.getUniqueId());
        maid.setName(randomName());
        maid.setModelId(resolvedModel);
        maid.setMode(Maid.Mode.FOLLOW);
        maid.setAffection(config.getDouble("general.initial-affection", 10));
        // 默认称呼可配：她开口第一句就是"主人"，服主可能想换成"姐姐"之类的（P8 文案外置）
        maid.setOwnerTitle(config.getString("general.default-title", "主人"));
        maid.setHome(spawn);
        maid.setAlive(true);
        maid.setMaxHealth(maxHealth());

        NPC npc = createNpc(maid);

        MaidSummonEvent event = new MaidSummonEvent(owner, resolvedModel, spawn);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            npc.destroy();
            return null;
        }

        if (!npc.spawn(spawn)) {
            logger.warning("NPC 生成失败，位置：" + spawn);
            npc.destroy();
            return null;
        }

        // 先落内存与库，再做表现层（挂模型/装备血量/特效/台词）。spawn 成功后的任何一步抛异常，
        // 都不能留下"NPC 已生成、trait 已 bind、内存与库里却查无此人"的三不管状态——那具 NPC
        // 重启后会被 Citizens 按 spawned 存档恢复成无人认领的幽灵身体（issue #8）。
        maids.put(maid.getId(), maid);
        repository.insert(maid);

        modelApplier.apply(npc, resolvedModel);
        onEntityReady(maid);
        playSummonEffect(spawn);
        // 台词在落库之后说：她开口时数据已经稳了，重启也不会变成"说了话但没这个人"
        dialogue.send(maid, "on_summon");
        return maid;
    }

    /**
     * 收纳：把她收进魂符（蓝图 P9-9.2）。
     *
     * <p>只 despawn 实体、保留 NPC 注册与 npcId——释放时直接 spawn 回来即可，
     * 与铃铛复活同一条路子（api-facts 18.3-1）。收纳态仍占主人名额（"她依旧是你的女仆"）。
     *
     * @return false 表示她不在可收纳状态（已收纳 / 只剩铃铛）
     */
    public boolean store(Maid maid) {
        if (!maid.isAlive() || maid.isStored()) {
            return false;
        }
        NPC npc = maid.npc();
        if (npc == null) {
            // 没有 NPC 就没有"放出来"的那一半：宁可拒绝收纳，也不要让她永久卡在魂符里
            logger.warning("女仆 " + maid.getName() + " 的 NPC 已丢失，无法收纳");
            return false;
        }
        if (npc.isSpawned()) {
            npc.despawn();
        }
        // #10：销毁注册项而不是保留——despawn 不持久化 spawned 状态，保留注册的 NPC
        // 每次启动/区块重载都会被 Citizens 复活成幽灵身体。释放时由 placeAt 重建。
        destroyNpc(maid);
        maid.setStored(true);
        // 收进魂符等于离开这个世界：坐下状态与战斗目标都不该留到下次放出来
        maid.setSitting(false);
        behavior.reset(maid);
        repository.save(maid);
        return true;
    }

    /**
     * 释放：把魂符里的她放回 {@code loc}。
     *
     * @return false 表示 NPC 已丢失或生成失败（此时她仍是收纳态，魂符不会被消耗）
     */
    public boolean release(Maid maid, Location loc) {
        if (!maid.isStored()) {
            return false;
        }
        maid.setStored(false);
        if (!placeAt(maid, loc)) {
            maid.setStored(true);
            return false;
        }
        repository.save(maid);
        return true;
    }

    /**
     * 把一个"应该有实体"的女仆放到指定位置：绑 trait、按需生成、重挂模型、补装备与血量。
     *
     * <p>铃铛复活与魂符释放共用这一段——两处都曾各自抄一遍，漏掉 applyVitals 就是"她只有 20 血"
     * （api-facts 20.9-A5）。调用方负责先把她标成 alive / stored=false。
     */
    public boolean placeAt(Maid maid, Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return false;
        }
        // #10：铃铛复活/魂符释放时 NPC 注册项可能已被销毁（destroy 策略），这里按需重建——
        // 重建路径已存在（recreate），trait 的 maidId 反查也在，不需要 Citizens 存档里留旧 NPC
        NPC npc = maid.npc();
        if (npc == null) {
            npc = recreate(maid);
        }
        npc.getOrAddTrait(MaidTrait.class).bind(maid);
        if (npc.isSpawned()) {
            npc.teleport(loc, org.bukkit.event.player.PlayerTeleportEvent.TeleportCause.PLUGIN);
        } else if (!npc.spawn(loc)) {
            return false;
        }
        // 重新生成后模型 tracker 跟着旧实体一起没了，必须再挂一次（api-facts 17.11-3）
        modelApplier.apply(npc, maid.getModelId());
        onEntityReady(maid);
        return true;
    }

    public boolean remove(UUID maidId) {
        Maid maid = maids.remove(maidId);
        if (maid == null) {
            return false;
        }
        NPC npc = CitizensAPI.getNPCRegistry().getById(maid.getNpcId());
        if (npc != null) {
            npc.despawn();
            npc.destroy();
        }
        behavior.forget(maid);
        visibility.forgetMaid(maidId);
        // 移除事件（蓝图 0.5 预留）：各监听器按 maidId 记的零散缓存靠它统一回收（issue #5）。
        // 放在 NPC 销毁之后、落库之前：监听器拿到的是"已确定要走"的女仆，且 DB 还没删——
        // 万一有插件想在她消失前读最后一眼数据也来得及
        Bukkit.getPluginManager().callEvent(new MaidRemoveEvent(maid));
        repository.delete(maidId);
        return true;
    }

    /**
     * 模式切换唯一入口（GUI 与命令都走这里）：先清旧模式的 per-maid 状态再改字段，
     * 见 {@link BehaviorManager#switchMode}。领域层不直接改 mode 字段是刻意的——
     * 绕过这层就等于绕过各 Mode 的 onDisable。
     */
    public void switchMode(Maid maid, Maid.Mode newMode) {
        behavior.switchMode(maid, newMode);
    }

    // ---- 查询 ----

    public Optional<Maid> byId(UUID maidId) {
        return Optional.ofNullable(maids.get(maidId));
    }

    /** NPC 事件 → Maid 的唯一查找路径。 */
    public Optional<Maid> byNpcId(int npcId) {
        for (Maid maid : maids.values()) {
            if (maid.getNpcId() == npcId) {
                return Optional.of(maid);
            }
        }
        return Optional.empty();
    }

    public List<Maid> byOwner(UUID ownerUuid) {
        List<Maid> result = new ArrayList<>();
        for (Maid maid : maids.values()) {
            if (ownerUuid.equals(maid.getOwnerUuid())) {
                result.add(maid);
            }
        }
        return result;
    }

    public Collection<Maid> all() {
        return maids.values();
    }

    public int maxPerPlayer() {
        return config.getInt("general.max-per-player", 2);
    }

    /** 女仆血量上限（蓝图 P7 默认 40）：玩家型 NPC 默认 20 血，抗不住战斗模式的换血。 */
    private double maxHealth() {
        return Math.max(1, config.getDouble("combat.maid-max-health", 40));
    }

    // ---- 持久化 ----

    public void saveAsync(Maid maid) {
        repository.save(maid);
    }

    public void saveAll() {
        for (Maid maid : maids.values()) {
            repository.save(maid);
        }
    }

    // ---- 内部 ----

    private NPC recreate(Maid maid) {
        logger.warning("女仆 " + maid.getName() + " 的 NPC 已丢失，正在重建");
        return createNpc(maid);
    }

    /** #10：销毁 Citizens 注册项并抹掉 npcId。铃铛态/收纳态女仆不该在注册表里留注册项——
     * despawn 无法阻止 Citizens 按存档复活，destroy 才是唯一可靠出口。
     * 供死亡监听器在结算结束后调用（public：MaidDamageListener 的延迟兜底）。 */
    public void destroyNpc(Maid maid) {
        NPC npc = CitizensAPI.getNPCRegistry().getById(maid.getNpcId());
        if (npc != null) {
            npc.destroy();
        }
        maid.setNpcId(-1);
    }

    /** 新建 NPC 注册项并绑定 maidId trait（召唤与重建共用）。 */
    private NPC createNpc(Maid maid) {
        NPC npc = CitizensAPI.getNPCRegistry().createNPC(EntityType.PLAYER, maid.getName());
        npc.setProtected(false);
        maid.setNpcId(npc.getId());
        MaidTrait trait = npc.getOrAddTrait(MaidTrait.class);
        trait.bind(maid);
        return npc;
    }

    private String randomName() {
        List<String> pool = config.getStringList("names");
        if (pool.isEmpty()) {
            return "女仆";
        }
        return pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
    }

    private Location fallbackSpawn() {
        List<World> worlds = Bukkit.getWorlds();
        return worlds.isEmpty() ? null : worlds.getFirst().getSpawnLocation();
    }

    private void playSummonEffect(Location loc) {
        World world = loc.getWorld();
        if (world == null) {
            return;
        }
        world.spawnParticle(Particle.HEART, loc.clone().add(0, 1.2, 0), 8, 0.45, 0.5, 0.45, 0);
        world.playSound(loc, Sound.ENTITY_CAT_AMBIENT, 0.9f, 1.2f);
    }
}
