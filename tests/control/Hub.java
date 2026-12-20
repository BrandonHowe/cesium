package terrain.client;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.item.EntityItemFrame;
import net.minecraft.entity.passive.EntityVillager;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityBanner;
import net.minecraft.tileentity.TileEntitySign;
import net.minecraft.tileentity.TileEntitySkull;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.Rotations;

/**
 * A crowded social hub. The population approximates a busy multiplayer
 * lobby: several hundred players, text displays, decorated stands and
 * block entities in one view. Every profile and texture is generated
 * locally. Nothing is fetched, and nothing here runs outside the test.
 */
final class Hub {
    static final int PLAYERS = 150, HOLOGRAMS = 200, STANDS = 40, FRAMES = 24, ITEMS = 16, MOBS = 8;
    static final int ENTITIES = PLAYERS + HOLOGRAMS + STANDS + FRAMES + ITEMS + MOBS;
    static final int TEXT_SIGNS = 140, BLANK_SIGNS = 80, HEADS = 120, SKULLS = 80, BANNERS = 60,
            CHESTS = 40, ENDER = 12, TABLES = 9;
    static final int TILES = TEXT_SIGNS + BLANK_SIGNS + HEADS + SKULLS + BANNERS + CHESTS + ENDER + TABLES;
    private static final int TEXTURES = 24, ROWS = 25, COLUMNS = 34;

    private final EntityArmorStand[] holograms = new EntityArmorStand[HOLOGRAMS];
    private final EntityArmorStand[] stands = new EntityArmorStand[STANDS];
    private final TileEntitySign[] signs = new TileEntitySign[TEXT_SIGNS];
    private final TileEntitySkull[] heads = new TileEntitySkull[HEADS];
    private final TileEntityBanner[] banners = new TileEntityBanner[BANNERS];
    private final GameProfile[] profiles = new GameProfile[TEXTURES];
    private WorldClient world;
    private double x, y, z;
    private int floor, next = -3000;

    private static IChatComponent text(String value) {
        return new ChatComponentText(value);
    }

    // The same shape a typical server sends for legacy colored sign text.
    private static IChatComponent line(EnumChatFormatting color, boolean bold, String value) {
        ChatComponentText part = new ChatComponentText(value);
        part.func_150256_b().func_150238_a(color);
        if (bold) part.func_150256_b().func_150227_a(Boolean.TRUE);
        return new ChatComponentText("").func_150257_a(part);
    }

    private void profiles(Minecraft mc) {
        for (int i = 0; i < TEXTURES; ++i) {
            BufferedImage skin = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
            for (int v = 0; v < 64; ++v)
                for (int u = 0; u < 64; ++u)
                    skin.setRGB(u, v, java.awt.Color.HSBtoRGB(i * .29f + ((u / 4 + v / 4) & 1) * .08f, .7f,
                            ((u + v + i) & 7) == 0 ? .35f : .9f));
            // Present before the first lookup, so no download is ever attempted.
            String hash = "hubhead" + i;
            mc.func_110434_K().func_110579_a(new ResourceLocation("skins/" + hash), new DynamicTexture(skin));
            String json = "{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/" + hash + "\"}}}";
            GameProfile profile = new GameProfile(new UUID(7731L, 500L + i), "Head" + i);
            profile.getProperties().put("textures", new Property("textures",
                    Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8))));
            profiles[i] = profile;
        }
    }

    private void add(Entity entity) {
        entity.field_70142_S = entity.field_70169_q = entity.field_70165_t;
        entity.field_70137_T = entity.field_70167_r = entity.field_70163_u;
        entity.field_70136_U = entity.field_70166_s = entity.field_70161_v;
        world.func_73027_a(next--, entity);
    }

    private TileEntity place(BlockPos pos, Block block, int meta) {
        if (!world.func_180501_a(pos, block.func_176203_a(meta), 2)) throw new AssertionError("Hub block " + pos);
        TileEntity tile = world.func_175625_s(pos);
        if (tile == null) throw new AssertionError("Missing hub block entity at " + pos);
        return tile;
    }

    private static ItemStack banner(int base, int index) {
        ItemStack stack = new ItemStack(Items.field_179564_cE, 1, base);
        NBTTagCompound data = new NBTTagCompound();
        NBTTagList patterns = new NBTTagList();
        String[] codes = {"bs", "ts", "cr", "mc", "bo", "gru", "sku", "flo"};
        for (int i = 0; i < 1 + index % 4; ++i) {
            NBTTagCompound pattern = new NBTTagCompound();
            pattern.func_74778_a("Pattern", codes[(index + i * 3) % codes.length]);
            pattern.func_74768_a("Color", (base + 5 + i * 7 + index / 8) % 16);
            patterns.func_74742_a(pattern);
        }
        data.func_74768_a("Base", base);
        data.func_74782_a("Patterns", patterns);
        stack.func_77983_a("BlockEntityTag", data);
        return stack;
    }

    private void tiles() {
        int text = 0, head = 0, flag = 0;
        for (int k = 0; k < TILES; ++k) {
            int slot = k * (ROWS * COLUMNS) / TILES, row = slot / COLUMNS, column = slot % COLUMNS;
            int dx = column < COLUMNS / 2 ? column - 25 : column - COLUMNS / 2 + 9;
            BlockPos pos = new BlockPos(x + dx, floor + 1, z + 12 + 2 * row);
            // A fixed permutation interleaves the kinds across the whole floor.
            int kind = k * 211 % TILES;
            if (kind < TEXT_SIGNS) {
                TileEntitySign sign = (TileEntitySign) place(pos, Blocks.field_150472_an, k % 16);
                signs[text] = sign;
                write(sign, text++, 0);
            } else if ((kind -= TEXT_SIGNS) < BLANK_SIGNS) {
                place(pos, Blocks.field_150472_an, (k * 5) % 16);
            } else if ((kind -= BLANK_SIGNS) < HEADS) {
                TileEntitySkull skull = (TileEntitySkull) place(pos, Blocks.field_150465_bP, 1);
                skull.func_152106_a(profiles[head % TEXTURES]);
                skull.func_145903_a(k % 16);
                heads[head++] = skull;
            } else if ((kind -= HEADS) < SKULLS) {
                TileEntitySkull skull = (TileEntitySkull) place(pos, Blocks.field_150465_bP, 1);
                skull.func_152107_a(new int[]{0, 1, 2, 4}[k % 4]);
                skull.func_145903_a((k * 3) % 16);
            } else if ((kind -= SKULLS) < BANNERS) {
                TileEntityBanner banner = (TileEntityBanner) place(pos, Blocks.field_180393_cK, k % 16);
                banner.func_175112_a(banner(flag % 16, flag));
                banners[flag++] = banner;
            } else if ((kind -= BANNERS) < CHESTS) {
                place(pos, Blocks.field_150486_ae, 2 + k % 4);
            } else if ((kind -= CHESTS) < ENDER) {
                place(pos, Blocks.field_150477_bB, 2 + k % 4);
            } else {
                place(pos, Blocks.field_150381_bn, 0);
            }
        }
        if (text != TEXT_SIGNS || head != HEADS || flag != BANNERS) throw new AssertionError("Hub block entities");
    }

    private static void write(TileEntitySign sign, int index, int round) {
        EnumChatFormatting[] colors = {EnumChatFormatting.DARK_BLUE, EnumChatFormatting.DARK_RED,
                EnumChatFormatting.DARK_GREEN, EnumChatFormatting.BLACK, EnumChatFormatting.GOLD,
                EnumChatFormatting.DARK_PURPLE};
        IChatComponent[] lines = sign.field_145915_a;
        lines[0] = line(colors[index % colors.length], true, "[Game " + (index + 1) + "]");
        lines[1] = text("Players: " + (index * 7 + round) % 100 + "/100");
        lines[2] = index % 3 == 0 ? text("") : line(colors[(index + round) % colors.length], false,
                index % 2 == 0 ? "Map ★ " + index % 9 : "Click to join");
        lines[3] = index % 4 == 0 ? line(EnumChatFormatting.DARK_GRAY, false, "Round " + (round + 1)) : text("");
    }

    private static String title(int group, int line, int round) {
        switch (line) {
            case 3: return "§6§lArena " + (group + 1);
            case 2: return "§a" + (group * 13 + round) % 97 + " §7playing";
            case 1: return group % 5 == 0 ? "§e✦ §bFeatured §e✦" : "§7Mode: §f" + (group % 2 == 0 ? "Solo" : "Teams");
            default: return "§eStarts in §c" + (59 - round % 60) + "s";
        }
    }

    private void entities() {
        for (int i = 0; i < HOLOGRAMS; ++i) {
            int group = i / 4, line = i % 4;
            EntityArmorStand stand = new EntityArmorStand(world, x + (group % 10 - 4.5) * 4.0,
                    floor + 3.7 + line * .3, z + 14 + (group / 10) * 10);
            stand.func_82142_c(true);
            stand.func_70096_w().func_75692_b(10, Byte.valueOf((byte) (1 | 2 | 8 | 16)));
            stand.func_96094_a(title(group, line, 0));
            stand.func_174805_g(true);
            add(stand);
            holograms[i] = stand;
        }
        Item[] leather = {Items.field_151021_T, Items.field_151026_S, Items.field_151027_R, Items.field_151024_Q};
        for (int i = 0; i < STANDS; ++i) {
            EntityArmorStand stand = new EntityArmorStand(world, x + (i % 10 - 4.5) * 3.4 + 1.2,
                    floor + 1, z + 16 + (i / 10) * 10);
            stand.func_70096_w().func_75692_b(10, Byte.valueOf((byte) (1 | 2 | 4 | 8)));
            stand.field_70177_z = stand.field_70126_B = 180 + i * 9;
            stand.func_175415_a(new Rotations(i % 5 * 4 - 8, i * 11 % 50 - 25, 0));
            stand.func_175428_d(new Rotations(-40 - i % 4 * 10, 0, 10));
            if (i % 2 == 0) {
                ItemStack head = new ItemStack(Items.field_151144_bL, 1, 3);
                head.func_77983_a("SkullOwner", NBTUtil.func_180708_a(new NBTTagCompound(), profiles[i % TEXTURES]));
                stand.func_70062_b(4, head);
            } else {
                for (int part = 0; part < 4; ++part) {
                    ItemStack armor = new ItemStack(leather[part]);
                    ((ItemArmor) leather[part]).func_82813_b(armor, 0x3355aa + i * 0x050301);
                    stand.func_70062_b(part + 1, armor);
                }
            }
            if (i % 3 == 0) stand.func_70062_b(0, new ItemStack(Items.field_151048_u));
            add(stand);
            stands[i] = stand;
        }
        Item[] shown = {Items.field_151121_aF, Items.field_151113_aN, Items.field_151166_bC,
                Items.field_151156_bN, Items.field_151122_aG, Items.field_151153_ao};
        for (int i = 0; i < FRAMES; ++i) {
            BlockPos wall = new BlockPos(x - 12 + i, floor + 2, z + 61);
            world.func_180501_a(wall, Blocks.field_150371_ca.func_176223_P(), 2);
            EntityItemFrame frame = new EntityItemFrame(world, wall.func_177978_c(), EnumFacing.NORTH);
            frame.func_82334_a(new ItemStack(shown[i % shown.length]));
            frame.func_82336_g(i % 8);
            add(frame);
        }
        for (int i = 0; i < ITEMS; ++i) {
            EntityItem item = new EntityItem(world, x + (i % 8 - 3.5) * 2.5, floor + 1.05, z + 9 + (i / 8) * 20,
                    new ItemStack(shown[(i + 2) % shown.length], 1 + i % 3));
            item.field_70290_d = i * .7f;
            item.field_70159_w = item.field_70181_x = item.field_70179_y = 0;
            add(item);
        }
        for (int i = 0; i < MOBS; ++i) {
            EntityVillager mob = new EntityVillager(world);
            mob.func_70938_b(i % 5);
            mob.func_70080_a(x + (i - 3.5) * 2.2, floor + 1, z + 8.5, 180, 0);
            mob.field_70759_as = mob.field_70761_aq = 180;
            mob.func_96094_a("§e§lCLICK");
            mob.func_174805_g(true);
            add(mob);
        }
    }

    void setUp(Minecraft mc, double x, double y, double z) {
        this.x = x;
        this.y = y;
        this.z = z;
        world = mc.field_71441_e;
        floor = (int) y - 4;
        for (int dx = -27; dx <= 27; ++dx)
            for (int dz = 4; dz <= 63; ++dz)
                world.func_180501_a(new BlockPos(x + dx, floor, z + dz), (((dx ^ dz) & 7) == 0
                        ? Blocks.field_150344_f : Blocks.field_150417_aV).func_176223_P(), 2);
        profiles(mc);
        tiles();
        entities();
        System.out.println("NT_TEST hub entities=" + ENTITIES + " block_entities=" + TILES
                + " players=" + PLAYERS + " text_displays=" + HOLOGRAMS + " head_textures=" + TEXTURES);
    }

    /** Counts from the renderer itself. M5 also counts the block entities that passed its checks. */
    void report(Minecraft mc) {
        String tiles = "n/a";
        try {
            java.lang.reflect.Field count = mc.field_71438_f.getClass().getDeclaredField("countTileEntitiesRendered");
            count.setAccessible(true);
            tiles = String.valueOf(count.getInt(mc.field_71438_f));
        } catch (ReflectiveOperationException absent) {
            // Stock Forge keeps no such counter.
        }
        System.out.println("NT_TEST hub rendered " + mc.field_71438_f.func_72723_d() + " block_entities=" + tiles);
    }

    /** Timers and sign counters, changed by frame count so both clients see the same sequence. */
    void animate(int frame) {
        if (frame % 64 != 0) return;
        int round = frame / 64;
        for (int group = 0; group < HOLOGRAMS / 4; group += 5) {
            holograms[group * 4].func_96094_a(title(group, 0, round));
            holograms[group * 4 + 2].func_96094_a(title(group, 2, round));
        }
        for (int i = 0; i < TEXT_SIGNS; i += 16) write(signs[i], i, round);
    }
}
