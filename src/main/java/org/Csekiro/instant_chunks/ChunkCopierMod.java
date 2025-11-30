package org.Csekiro.instant_chunks;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.command.CommandRegistryAccess;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.packet.s2c.play.ChunkDataS2CPacket;
import net.minecraft.network.packet.s2c.play.LightUpdateS2CPacket;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerLightingProvider;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CompletableFuture;

public class ChunkCopierMod implements ModInitializer {

    public static final Logger LOGGER = LoggerFactory.getLogger("instant_chunks");
    private static final Map<ChunkPos, ChunkSnapshot> BUFFER = new HashMap<>();

    // 简化后的数据结构
    private record SectionData(BlockState[] states) {}
    private record ChunkSnapshot(Map<Integer, SectionData> sections, Map<BlockPos, NbtCompound> blockEntities) {}

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register(this::register);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            handler.player.sendMessage(Text.literal("§aInstant_Chunks 稳定版已就绪"), false);
        });
    }

    private void register(CommandDispatcher<ServerCommandSource> d, CommandRegistryAccess a, CommandManager.RegistrationEnvironment e) {
        var root = CommandManager.literal("chunks");

        /* copy */
        root.then(CommandManager.literal("copy")
                .then(CommandManager.argument("fx", IntegerArgumentType.integer()).suggests(SUGGEST_CHUNK_X)
                        .then(CommandManager.argument("fz", IntegerArgumentType.integer()).suggests(SUGGEST_CHUNK_Z)
                                .then(CommandManager.argument("tx", IntegerArgumentType.integer()).suggests(SUGGEST_CHUNK_X)
                                        .then(CommandManager.argument("tz", IntegerArgumentType.integer()).suggests(SUGGEST_CHUNK_Z)
                                                .executes(ctx -> {
                                                    int fx = IntegerArgumentType.getInteger(ctx, "fx");
                                                    int fz = IntegerArgumentType.getInteger(ctx, "fz");
                                                    int tx = IntegerArgumentType.getInteger(ctx, "tx");
                                                    int tz = IntegerArgumentType.getInteger(ctx, "tz");
                                                    ctx.getSource().getServer().execute(() ->
                                                            copyLogic(ctx.getSource().getWorld(), fx, fz, tx, tz, ctx.getSource())
                                                    );
                                                    return 1;
                                                }))))));

        /* paste */
        root.then(CommandManager.literal("paste")
                .then(CommandManager.argument("dx", IntegerArgumentType.integer()).suggests(SUGGEST_CHUNK_X)
                        .then(CommandManager.argument("dz", IntegerArgumentType.integer()).suggests(SUGGEST_CHUNK_Z)
                                .executes(ctx -> {
                                    int dx = IntegerArgumentType.getInteger(ctx, "dx");
                                    int dz = IntegerArgumentType.getInteger(ctx, "dz");
                                    ctx.getSource().getServer().execute(() ->
                                            pasteLogic(ctx.getSource().getWorld(), dx, dz, ctx.getSource())
                                    );
                                    return 1;
                                }))));

        d.register(root);
    }

    /* ─────────────── copy ─────────────── */

    private static void copyLogic(ServerWorld world, int x1, int z1, int x2, int z2, ServerCommandSource source) {
        try {
            BUFFER.clear();
            int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
            int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
            source.sendFeedback(() -> Text.literal("§e正在读取..."), false);

            for (int cx = minX; cx <= maxX; cx++) {
                for (int cz = minZ; cz <= maxZ; cz++) {
                    Chunk chunk = world.getChunk(cx, cz, ChunkStatus.FULL, true);
                    if (chunk instanceof WorldChunk worldChunk) {
                        Map<Integer, SectionData> capturedSections = new HashMap<>();
                        ChunkSection[] srcSections = worldChunk.getSectionArray();

                        // 1. 抓取方块数据 (Flattening)
                        for (int i = 0; i < srcSections.length; i++) {
                            ChunkSection section = srcSections[i];
                            if (section != null && !section.isEmpty()) {
                                BlockState[] states = new BlockState[4096];
                                boolean hasBlock = false;
                                for (int x = 0; x < 16; x++) {
                                    for (int y = 0; y < 16; y++) {
                                        for (int z = 0; z < 16; z++) {
                                            BlockState state = section.getBlockState(x, y, z);
                                            states[x | (z << 4) | (y << 8)] = state;
                                            if (!state.isAir()) hasBlock = true;
                                        }
                                    }
                                }
                                if (hasBlock) {
                                    capturedSections.put(i, new SectionData(states));
                                }
                            }
                        }

                        // 2. 抓取 BlockEntity
                        Map<BlockPos, NbtCompound> capturedBEs = new HashMap<>();
                        for (Map.Entry<BlockPos, BlockEntity> entry : worldChunk.getBlockEntities().entrySet()) {
                            BlockPos pos = entry.getKey();
                            NbtCompound nbt = entry.getValue().createNbt(world.getRegistryManager());
                            // x/z 存相对坐标，y 保持世界坐标
                            BlockPos relativePos = new BlockPos(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
                            capturedBEs.put(relativePos, nbt);
                        }

                        BUFFER.put(new ChunkPos(cx - minX, cz - minZ), new ChunkSnapshot(capturedSections, capturedBEs));
                    }
                }
            }
            source.sendFeedback(() -> Text.literal("§a复制完成: " + BUFFER.size() + " 个区块"), false);
        } catch (Exception e) {
            e.printStackTrace();
            source.sendFeedback(() -> Text.literal("§c复制出错: " + e.getMessage()), false);
        }
    }

    /* ─────────────── paste ─────────────── */

    private static void pasteLogic(ServerWorld world, int destX, int destZ, ServerCommandSource source) {
        try {
            if (BUFFER.isEmpty()) {
                source.sendFeedback(() -> Text.literal("§c剪贴板为空"), false);
                return;
            }

            source.sendFeedback(() -> Text.literal("§e正在构建..."), false);
            final ServerLightingProvider lightingProvider = world.getChunkManager().getLightingProvider();
            final List<ChunkPos> affectedChunks = new ArrayList<>();

            for (var entry : BUFFER.entrySet()) {
                ChunkPos offset = entry.getKey();
                ChunkSnapshot snapshot = entry.getValue();

                int cx = destX + offset.x;
                int cz = destZ + offset.z;
                ChunkPos chunkPos = new ChunkPos(cx, cz);

                WorldChunk destChunk = world.getChunk(cx, cz);

                // 1. 清空当前区块的所有 BlockEntity
                for (BlockPos pos : new HashSet<>(destChunk.getBlockEntityPositions())) {
                    destChunk.removeBlockEntity(pos);
                }

                // 2. 写入方块
                ChunkSection[] destSections = destChunk.getSectionArray();
                int maxSectionIndex = destSections.length;

                for (int i = 0; i < maxSectionIndex; i++) {
                    ChunkSection destSection = destSections[i];
                    SectionData srcData = snapshot.sections().get(i);

                    if (srcData == null) {
                        // 源没有数据但目标有数据 -> 清空为空气
                        if (destSection != null && !destSection.isEmpty()) {
                            for (int x = 0; x < 16; x++) {
                                for (int y = 0; y < 16; y++) {
                                    for (int z = 0; z < 16; z++) {
                                        destSection.setBlockState(x, y, z, Blocks.AIR.getDefaultState(), false);
                                    }
                                }
                            }
                        }
                    } else {
                        if (destSection == null) {
                            // 极少见，通常 section 数组里元素已初始化
                            continue;
                        }

                        BlockState[] srcStates = srcData.states();
                        for (int x = 0; x < 16; x++) {
                            for (int y = 0; y < 16; y++) {
                                for (int z = 0; z < 16; z++) {
                                    BlockState newState = srcStates[x | (z << 4) | (y << 8)];
                                    destSection.setBlockState(x, y, z, newState, false);
                                }
                            }
                        }
                    }
                }

                // 3. 写入 BlockEntity
                for (Map.Entry<BlockPos, NbtCompound> beEntry : snapshot.blockEntities().entrySet()) {
                    BlockPos relPos = beEntry.getKey();
                    NbtCompound nbt = beEntry.getValue().copy();

                    BlockPos realPos = new BlockPos(cx * 16 + relPos.getX(), relPos.getY(), cz * 16 + relPos.getZ());

                    nbt.putInt("x", realPos.getX());
                    nbt.putInt("y", realPos.getY());
                    nbt.putInt("z", realPos.getZ());

                    BlockEntity newBe = BlockEntity.createFromNbt(realPos, destChunk.getBlockState(realPos), nbt, world.getRegistryManager());
                    if (newBe != null) destChunk.addBlockEntity(newBe);
                }

                markChunkDirtySafe(destChunk);
                affectedChunks.add(chunkPos);
            }

            // 4. 强制更新光照
            source.sendFeedback(() -> Text.literal("§e计算光照..."), false);

            // 受光照影响的所有区块：粘贴区块 + 周围一圈
            final Set<ChunkPos> lightingChunks = new HashSet<>();
            for (ChunkPos pos : affectedChunks) {
                lightingChunks.add(pos);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        lightingChunks.add(new ChunkPos(pos.x + dx, pos.z + dz));
                    }
                }
            }

            // 这里非常关键：excludeBlocks=false，方块光也会被重算
            CompletableFuture<Void> future = CompletableFuture.allOf(
                    lightingChunks.stream()
                            .map(pos -> {
                                WorldChunk chunk = world.getChunk(pos.x, pos.z);
                                markChunkDirtySafe(chunk);
                                return lightingProvider.light(chunk, false); // ★ 修复：不再排除方块光
                            })
                            .toArray(CompletableFuture[]::new)
            );

            // 5. 光照计算完成后，同步给所有玩家
            future.thenRunAsync(() -> {
                source.sendFeedback(() -> Text.literal("§e同步客户端..."), false);

                for (ServerPlayerEntity player : world.getPlayers()) {
                    ChunkPos playerPos = getPlayerChunkPos(player);
                    int viewDistance = player.getViewDistance();

                    // 5.1 粘贴区域：方块 + 光照 全量同步
                    for (ChunkPos dirtyPos : affectedChunks) {
                        if (Math.max(Math.abs(playerPos.x - dirtyPos.x), Math.abs(playerPos.z - dirtyPos.z)) <= viewDistance) {
                            WorldChunk chunk = world.getChunk(dirtyPos.x, dirtyPos.z);
                            player.networkHandler.sendPacket(new ChunkDataS2CPacket(chunk, lightingProvider, null, null));
                            player.networkHandler.sendPacket(new LightUpdateS2CPacket(dirtyPos, lightingProvider, null, null));
                        }
                    }

                    // 5.2 仅光照受影响的邻居区块：只发 LightUpdate
                    for (ChunkPos pos : lightingChunks) {
                        if (affectedChunks.contains(pos)) continue; // 已发过
                        if (Math.max(Math.abs(playerPos.x - pos.x), Math.abs(playerPos.z - pos.z)) <= viewDistance) {
                            player.networkHandler.sendPacket(new LightUpdateS2CPacket(pos, lightingProvider, null, null));
                        }
                    }
                }

                source.sendFeedback(() -> Text.literal("§a粘贴完成"), false);
            }, world.getServer());

        } catch (Exception e) {
            e.printStackTrace();
            source.sendFeedback(() -> Text.literal("§c粘贴失败: " + e.getMessage()), false);
        }
    }

    private static ChunkPos getPlayerChunkPos(ServerPlayerEntity player) {
        return new ChunkPos(((int) player.getX()) >> 4, ((int) player.getZ()) >> 4);
    }

    private static void markChunkDirtySafe(Chunk chunk) {
        try {
            Class<?> clazz = chunk.getClass();
            try {
                Method m = clazz.getMethod("setNeedsSaving", boolean.class);
                m.invoke(chunk, true);
                return;
            } catch (Exception ignored) {}
            try {
                Method m = clazz.getMethod("setUnsaved", boolean.class);
                m.invoke(chunk, true);
                return;
            } catch (Exception ignored) {}
            try {
                Method m = clazz.getMethod("markDirty");
                m.invoke(chunk);
            } catch (Exception ignored) {}
        } catch (Exception ignored) {}
    }

    private static final SuggestionProvider<ServerCommandSource> SUGGEST_CHUNK_X = (ctx, b) -> {
        try {
            if (ctx.getSource().getEntity() instanceof ServerPlayerEntity player) {
                b.suggest(((int) player.getX()) >> 4);
            }
        } catch (Exception ignored) {}
        return b.buildFuture();
    };

    private static final SuggestionProvider<ServerCommandSource> SUGGEST_CHUNK_Z = (ctx, b) -> {
        try {
            if (ctx.getSource().getEntity() instanceof ServerPlayerEntity player) {
                b.suggest(((int) player.getZ()) >> 4);
            }
        } catch (Exception ignored) {}
        return b.buildFuture();
    };
}
