package com.mcbot.module.world;

import com.mcbot.module.Module;
import com.mcbot.module.ModuleCategory;
import com.mcbot.util.BlockUtil;
import com.mcbot.util.EntityUtil;
import com.mcbot.util.InventoryUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Builder — builds simple structures from natural-language commands.
 * No schematic needed: the AI brain gives a shape + size, this module places blocks.
 * Supported shapes: platform, wall, pillar, box.
 */
public class BuilderModule extends Module {
    private boolean building = false;
    private String shape = null;
    private final List<BlockPos> queue = new ArrayList<>();
    private int idx = 0;
    private int tickCount = 0;
    private int stallCount = 0;

    // 建筑方块优先级（按顺序取背包里第一个有的）
    private static final List<Item> BUILD_ITEMS = List.of(
            Items.COBBLESTONE, Items.STONE, Items.OAK_PLANKS, Items.DIRT,
            Items.COBBLED_DEEPSLATE, Items.SPRUCE_PLANKS, Items.BIRCH_PLANKS, Items.SANDSTONE);

    public BuilderModule() {
        super("Builder", "Builds simple structures (platform/wall/pillar/box) from natural-language commands.",
                ModuleCategory.WORLD);
    }

    /** args[0]=shape; platform/wall/pillar/box: args[1]=w,args[2]=l(or h),args[3]=h; fill: args[1..5]=x1,z1,x2,z2,y */
    public boolean startBuild(String[] args) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) return false;
        if (args == null || args.length < 2) {
            client.player.sendSystemMessage(Component.literal("[MC BOT] 建筑参数不足：如 platform 3 3 或 fill x1 z1 x2 z2 y"));
            return false;
        }
        shape = args[0].toLowerCase();
        queue.clear();

        if (shape.equals("fill")) {
            // fill x1 z1 x2 z2 y：在矩形范围铺一层
            if (args.length < 6) {
                client.player.sendSystemMessage(Component.literal("[MC BOT] fill 需要 5 个坐标参数：fill x1 z1 x2 z2 y"));
                return false;
            }
            try {
                int x1 = Integer.parseInt(args[1]);
                int z1 = Integer.parseInt(args[2]);
                int x2 = Integer.parseInt(args[3]);
                int z2 = Integer.parseInt(args[4]);
                int y  = Integer.parseInt(args[5]);
                int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
                int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
                int total = (maxX - minX + 1) * (maxZ - minZ + 1);
                if (total > 4096) {
                    client.player.sendSystemMessage(Component.literal("[MC BOT] 填充范围过大（" + total + " 格，上限 4096）"));
                    return false;
                }
                for (int x = minX; x <= maxX; x++)
                    for (int z = minZ; z <= maxZ; z++) {
                        BlockPos p = new BlockPos(x, y, z);
                        if (BlockUtil.isReplaceable(client.level, p))
                            queue.add(p);  // 只加入可放置的位置，跳过已有方块
                    }
                queue.sort(Comparator.comparingDouble(p -> BlockUtil.distanceTo(client, p)));
            } catch (NumberFormatException e) {
                client.player.sendSystemMessage(Component.literal("[MC BOT] fill 坐标必须是数字"));
                return false;
            }
        } else {
            int w, l, h;
            try {
                w = Math.max(1, Integer.parseInt(args[1]));
                l = args.length > 2 ? Math.max(1, Integer.parseInt(args[2])) : w;
                h = args.length > 3 ? Math.max(1, Integer.parseInt(args[3])) : 1;
            } catch (NumberFormatException e) {
                client.player.sendSystemMessage(Component.literal("[MC BOT] 尺寸必须是数字"));
                return false;
            }
            if (w > 32 || l > 32 || h > 16) {
                client.player.sendSystemMessage(Component.literal("[MC BOT] 尺寸过大（宽/长 ≤32，高 ≤16）"));
                return false;
            }
            generateQueue(client, shape, w, l, h);
        }

        if (queue.isEmpty()) {
            client.player.sendSystemMessage(Component.literal("[MC BOT] 无法生成建筑蓝图，请检查参数"));
            return false;
        }
        idx = 0;
        tickCount = 0;
        stallCount = 0;
        building = true;
        client.player.sendSystemMessage(Component.literal("[MC BOT] 开始建造 " + shape + "（共 " + queue.size() + " 格）"));
        return true;
    }

    private void generateQueue(Minecraft client, String shape, int w, int l, int h) {
        BlockPos feet = client.player.blockPosition();
        Direction facing = client.player.getDirection();
        // 前/右方向向量（水平）
        int fx = facing.getStepX(), fz = facing.getStepZ();
        Direction rightDir = facing.getClockWise();
        int rx = rightDir.getStepX(), rz = rightDir.getStepZ();

        switch (shape) {
            case "platform" -> {
                // 脚下向前铺 w(横向) x l(纵深) 平面
                for (int d = 0; d < l; d++) {
                    for (int x = 0; x < w; x++) {
                        queue.add(feet.offset(rx * x + fx * d, 0, rz * x + fz * d));
                    }
                }
            }
            case "wall" -> {
                // 面前一格，w 宽 x h 高的墙
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        queue.add(feet.offset(fx + rx * x, y, fz + rz * x));
                    }
                }
            }
            case "pillar" -> {
                // 脚下 w x l 底，h 高实心柱
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        for (int z = 0; z < l; z++) {
                            queue.add(feet.offset(rx * x + fx * z, y, rz * x + fz * z));
                        }
                    }
                }
            }
            case "box" -> {
                // w x l 底、h 高的空心方框（四堵墙）
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        queue.add(feet.offset(rx * x, y, rz * x));                     // 后墙
                        queue.add(feet.offset(rx * x + fx * (l - 1), y, rz * x + fz * (l - 1))); // 前墙
                    }
                    for (int z = 1; z < l - 1; z++) {
                        queue.add(feet.offset(fx * z, y, fz * z));                     // 左墙
                        queue.add(feet.offset(rx * (w - 1) + fx * z, y, rz * (w - 1) + fz * z)); // 右墙
                    }
                }
            }
            default -> client.player.sendSystemMessage(Component.literal("[MC BOT] 未知形状: " + shape + "（支持 platform/wall/pillar/box）"));
        }
    }

    @Override
    protected void onTick(Minecraft client) {
        if (!building) return;
        if (client.player == null || client.level == null || client.gameMode == null) return;
        if (++tickCount < 2) return;  // 每 2 tick 放一格，避免过快
        tickCount = 0;

        if (idx >= queue.size()) {
            building = false;
            client.player.sendSystemMessage(Component.literal("[MC BOT] ✓ 建筑完成！"));
            return;
        }

        // 选建筑方块
        if (!InventoryUtil.switchToItem(client, (ItemStack s) -> BUILD_ITEMS.contains(s.getItem()))) {
            building = false;
            client.player.sendSystemMessage(Component.literal("[MC BOT] 背包没有建筑方块（需要圆石/石头/木板/泥土等）"));
            return;
        }

        BlockPos pos = queue.get(idx);
        double dist = BlockUtil.distanceTo(client, pos);
        if (dist > 6.0) {
            if (++stallCount > 100) {
                stallCount = 0;
                client.player.sendSystemMessage(Component.literal("[MC BOT] 目标区域太远（" + (int) dist + " 格），请靠近后继续"));
            }
            return;
        }
        stallCount = 0;
        if (placeBlock(client, pos)) idx++;
    }

    private boolean placeBlock(Minecraft client, BlockPos pos) {
        if (!BlockUtil.isReplaceable(client.level, pos)) return true;  // 不可替换（实心），跳过
        BlockPos support = pos.below();
        if (BlockUtil.isAir(client.level, support)) return false;  // 下方无支撑，稍后重试
        Vec3 face = new Vec3(support.getX() + 0.5, support.getY() + 1.0, support.getZ() + 0.5);
        EntityUtil.lookAt(client, face);
        BlockHitResult hit = new BlockHitResult(face, Direction.UP, support, false);
        return client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hit).consumesAction();
    }

    public boolean isBuilding() { return building; }
    public String getShape() { return shape; }
}
