package terrain.client;

import com.mojang.authlib.GameProfile;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import net.minecraft.entity.Entity;
import net.minecraft.entity.DataWatcher;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EnumPlayerModelParts;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.IChatComponent;
import java.util.UUID;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.client.network.NetworkPlayerInfo;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemArmor;
import net.minecraft.util.ResourceLocation;
import net.minecraft.scoreboard.IScoreObjectiveCriteria;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.ScorePlayerTeam;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.util.BlockPos;
import net.minecraft.client.particle.EntityFlameFX;

/**
 * Offline rendering workload. All profiles, textures, poses, teams and the
 * arena are generated locally and exist only for the disposable world.
 */
final class Lobby {
    static final int SMALL = 12, CROWD = 72;
    private static final boolean STOCK = Boolean.getBoolean("terrain.stockSkins");
    private final EntityOtherPlayerMP[] subjects = new EntityOtherPlayerMP[Math.max(CROWD, Hub.PLAYERS)];
    // Real flame sprites, with each pose driven by the camera phase. A
    // wall-clock lifetime otherwise makes the load depend on the frame rate.
    private static final class Flame extends EntityFlameFX {
        Flame(WorldClient world, EntityOtherPlayerMP player) {
            super(world, player.field_70165_t, player.field_70163_u, player.field_70161_v, 0, 0, 0);
            field_70547_e = 32;
        }

        @Override
        public void func_70071_h_() { }

        void pose(EntityOtherPlayerMP player, double phase, int i) {
            double wave = phase * 3 + i * 1.4;
            field_70546_d = ((int) (phase * 16) + i * 13) & 31;
            field_70142_S = field_70165_t = player.field_70165_t + .45 * Math.cos(wave);
            field_70137_T = field_70163_u = player.field_70163_u + .35 + .05 * field_70546_d;
            field_70136_U = field_70161_v = player.field_70161_v + .45 * Math.sin(wave);
        }
    }

    private final Flame[] flames = new Flame[2 * Math.max(CROWD, Hub.PLAYERS)];
    private int count;
    private double x, y, z;

    void setUp(Minecraft mc, double x, double y, double z) {
        this.x = x;
        this.y = y;
        this.z = z;
        WorldClient world = mc.field_71441_e;
        // Place the arena above the landscape so every subject is visible.
        int floor = (int) y - 4;
        for (int dx = -13; dx <= 13; ++dx) {
            for (int dz = 4; dz <= 34; ++dz) {
                boolean edge = Math.abs(dx) == 13 || dz == 34;
                Block block = edge ? Blocks.field_150371_ca : ((dx + dz) & 3) == 0
                        ? Blocks.field_150344_f : Blocks.field_150417_aV;
                BlockPos pos = new BlockPos(x + dx, floor, z + dz);
                world.func_180501_a(pos, block.func_176223_P(), 2);
            }
        }
        Scoreboard board = world.func_96441_U();
        ScoreObjective side = board.func_96535_a("arena", IScoreObjectiveCriteria.field_96641_b);
        side.func_96681_a("\u00a7e\u00a7lTest Arena");
        String[] lines = {"\u00a77Offline", " ", "Next event", "\u00a7aRound 3", "  ", "Red team",
                "\u00a7cPlayers: 6", "Blue team", "\u00a7bPlayers: 6", "   ", "\u00a7ePractice map"};
        for (int i = 0; i < lines.length; ++i)
            board.func_96529_a(lines[i], side).func_96647_c(lines.length - i);
        board.func_96530_a(1, side);
        ScoreObjective health = board.func_96535_a("health", IScoreObjectiveCriteria.field_96641_b);
        health.func_96681_a("\u00a7c\u2665");
        board.func_96530_a(2, health);
        for (int i = 0; i < 4; i++) {
            ScorePlayerTeam team = board.func_96527_f("group" + i);
            team.func_96666_b(new String[]{"\u00a7b[A] ", "\u00a7a[B] ", "\u00a7c[C] ", "\u00a7d[D] "}[i]);
        }
        add(mc, SMALL);
    }

    private static void assign(Object target, Class<?> type, String name, Object value)
            throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    // Use different textures on real EntityOtherPlayerMP instances. Prime the
    // local player info so neither client has to look up a profile or a skin.
    private static void skin(Minecraft mc, EntityOtherPlayerMP player, GameProfile profile, int id) {
        BufferedImage pattern = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        for (int v = 0; v < 64; ++v) {
            for (int u = 0; u < 64; ++u) {
                boolean overlay = v < 16 ? u >= 32 : v >= 32 && (v < 48 || u < 16 || u >= 48);
                boolean stripe = ((u / 2 + v / 3 + id) & 3) == 0;
                if (overlay && !stripe) continue;
                int rgb = java.awt.Color.HSBtoRGB(id * .137f + (stripe ? .07f : 0), .61f, stripe ? .96f : .72f);
                pattern.setRGB(u, v, rgb);
            }
        }
        ResourceLocation location = mc.func_110434_K().func_110578_a("arena", new DynamicTexture(pattern));
        NetworkPlayerInfo info = new NetworkPlayerInfo(profile);
        try {
            assign(info, NetworkPlayerInfo.class, "field_178864_d", true);
            assign(info, NetworkPlayerInfo.class, "field_178865_e", location);
            assign(info, NetworkPlayerInfo.class, "field_178863_g", id % 2 == 0 ? "default" : "slim");
            assign(player, AbstractClientPlayer.class, "field_175157_a", info);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Unable to set up generated skins", e);
        }
        if (!location.equals(player.func_110306_p())) throw new AssertionError("Missing player texture");
    }

    void add(Minecraft mc, int total) {
        WorldClient world = mc.field_71441_e;
        Scoreboard board = world.func_96441_U();
        Item[] held = {Items.field_151048_u, Items.field_151031_f, Items.field_151111_aL,
                Items.field_151040_l, Items.field_151079_bi, Items.field_151034_e};
        Item[] diamond = {Items.field_151175_af, Items.field_151173_ae, Items.field_151163_ad, Items.field_151161_ac};
        Item[] iron = {Items.field_151167_ab, Items.field_151165_aa, Items.field_151030_Z, Items.field_151028_Y};
        Item[] leather = {Items.field_151021_T, Items.field_151026_S, Items.field_151027_R, Items.field_151024_Q};
        for (int i = count; i < total; ++i) {
            String name = "Player" + (100 + i);
            GameProfile profile = new GameProfile(new UUID(4421L, 101L + i), name);
            EntityOtherPlayerMP p = new EntityOtherPlayerMP(world, profile);
            if (!STOCK) skin(mc, p, profile, i);
            p.func_70080_a(baseX(i), y - 3, baseZ(i), 180, 0);
            position(p, p.field_70165_t, p.field_70163_u, p.field_70161_v);
            p.field_70759_as = p.field_70761_aq = 180;
            p.func_70096_w().func_75692_b(10, Byte.valueOf((byte) 127));
            ItemStack hand = new ItemStack(held[i % held.length]);
            if (i % 3 == 0) hand.func_77966_a(Enchantment.field_180314_l, 1);
            p.func_70062_b(0, hand);
            if (i % 4 != 3) {
                Item[] armor = !STOCK && i % 6 == 0 ? leather : i % 2 == 0 ? diamond : iron;
                for (int part = 0; part < armor.length; ++part) {
                    ItemStack stack = new ItemStack(armor[part]);
                    if (armor == leather)
                        ((ItemArmor) armor[part]).func_82813_b(stack, i % 4 == 0 ? 0xc32e48 : 0x2b71d2);
                    if (part == 2 && i % 4 == 0) stack.func_77966_a(Enchantment.field_180310_c, 1);
                    p.func_70062_b(part + 1, stack);
                }
            }
            board.func_151392_a(name, "group" + (i % 4));
            board.func_96529_a(name, board.func_96539_a(2)).func_96647_c(20 - i % 8);
            world.func_73027_a(-2000 - i, p);
            subjects[i] = p;
            for (int f = i * 2; f < i * 2 + 2; ++f) {
                flames[f] = new Flame(world, p);
                mc.field_71452_i.func_78873_a(flames[f]);
            }
        }
        count = total;
        System.out.println("NT_TEST offline players=" + count + " flames=" + 2 * count + " teams=4 sidebar=11"
                + " skins=" + (STOCK ? "default" : "generated-" + count));
    }

    // Audit only. Change visible names between captures and check the fast
    // path against Forge even when two changes happen in the same render tick.
    // Rotate more than a full cache while the preceding draws may still
    // be in flight. The next reference captures check the rebuilt names.
    void evictLabels(int round) {
        try {
            Field limitField = Class.forName("terrain.vulkan.Labels").getDeclaredField("LIMIT");
            limitField.setAccessible(true);
            int limit = Math.max(512, limitField.getInt(null));
            Method width = Class.forName("terrain.vulkan.Vulkan").getMethod(
                    "labelWidth", net.minecraft.client.gui.FontRenderer.class, String.class);
            for (int i = 0; i < limit; ++i)
                width.invoke(null, Minecraft.func_71410_x().field_71466_p, "Name " + round + "/" + i);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    void changeLabels() {
        EntityOtherPlayerMP player = subjects[0];
        try {
            changeVisuals(player);
            checkVertices();
            Method format = Class.forName("terrain.vulkan.Vulkan").getMethod("formattedName", EntityLivingBase.class);
            Class<?> cache = Class.forName("terrain.vulkan.PlayerNames");
            Field hits = cache.getDeclaredField("hits"), bypasses = cache.getDeclaredField("bypasses");
            hits.setAccessible(true);
            bypasses.setAccessible(true);
            boolean enabled = !Boolean.getBoolean("nativeterrain.noNameCache");
            if (enabled && hits.getLong(null) == 0) throw new AssertionError("No cached player names in game");
            long before = hits.getLong(null), skipped = bypasses.getLong(null);
            String name = player.func_70005_c_();
            Scoreboard board = player.func_96123_co();
            ScorePlayerTeam old = (ScorePlayerTeam) player.func_96124_cp();
            checkName(player, format);
            old.func_96666_b("\u00a7b\u00a7l[New] ");
            checkName(player, format);
            old.func_96662_c(" \u00a7e\u2605");
            checkName(player, format);
            board.func_96524_g(name);
            checkName(player, format);
            board.func_151392_a(name, "group1");
            checkName(player, format);
            board.func_96529_a(name, board.func_96539_a(2)).func_96647_c(7);
            for (String kind : new String[]{"Prefix", "Suffix"}) {
                player.getClass().getMethod("add" + kind, IChatComponent.class)
                        .invoke(player, new ChatComponentText("\u00a7c+"));
                checkName(player, format);
                ((Collection<?>) player.getClass().getMethod("get" + kind + "es").invoke(player)).clear();
                checkName(player, format);
            }
            if (enabled && (hits.getLong(null) <= before || bypasses.getLong(null) - skipped < 4))
                throw new AssertionError("Missing standard or custom name path");
            System.out.println("NT_TEST name updates passed");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    // Feed two independent builders the same data. The first one always
    // uses the stock attribute calls, even in the dual-render audit.
    private static void checkVertices() throws ReflectiveOperationException {
        Class<?> writers = Class.forName("terrain.vulkan.Vertices");
        Method particle = writers.getMethod("particle", WorldRenderer.class, double.class, double.class,
                double.class, double.class, double.class, float.class, float.class, float.class, float.class,
                int.class, int.class);
        Method shadow = writers.getMethod("shadow", WorldRenderer.class, double.class, double.class,
                double.class, double.class, double.class, float.class, float.class, float.class, float.class);
        for (boolean light : new boolean[]{false, true}) {
            VertexFormat layout = light ? DefaultVertexFormats.field_181704_d : DefaultVertexFormats.field_181709_i;
            for (boolean translated : new boolean[]{false, true}) {
                WorldRenderer stock = new WorldRenderer(4096), fast = new WorldRenderer(4096);
                for (WorldRenderer w : new WorldRenderer[]{stock, fast}) {
                    if (translated) w.func_178969_c(100.25, -1.0, 0.625);
                    w.func_181668_a(7, layout);
                }
                if (!Boolean.getBoolean("nativeterrain.noVertices")
                        && (boolean) fast.getClass().getMethod("terrain$plain").invoke(fast) == translated)
                    throw new AssertionError("Vertex translation guard");
                for (int i = 0; i < 256; ++i) {
                    double x = -0.0 - i * 0.125, y = i * 0.03125 - 1, z = i * Math.PI;
                    double u = i * 0.011, v = 1 - i / 255.0;
                    float r = i / 255f, g = 1 - r, b = 1.25f - r, a = Math.max(0, r - .0875f);
                    int sky = i * 233, block = 65535 - i;
                    stock.func_181662_b(x, y, z).func_181673_a(u, v).func_181666_a(r, g, b, a);
                    if (light) stock.func_181671_a(sky, block);
                    stock.func_181675_d();
                    if (light) particle.invoke(null, fast, x, y, z, u, v, r, g, b, a, sky, block);
                    else shadow.invoke(null, fast, x, y, z, u, v, r, g, b, a);
                }
                stock.func_178977_d();
                fast.func_178977_d();
                if (stock.func_178989_h() != 256 || fast.func_178989_h() != 256 ||
                        !stock.func_178966_f().equals(fast.func_178966_f()))
                    throw new AssertionError("Vertex mismatch light=" + light + " translated=" + translated);
            }
        }
        System.out.println("NT_TEST 1024 vertex comparisons passed");
    }

    private static void changeVisuals(EntityOtherPlayerMP player) throws ReflectiveOperationException {
        Class<?> hooks = Class.forName("terrain.vulkan.Vulkan");
        Method plain = hooks.getMethod("plainName", String.class);
        for (String name : new String[] {null, "", "Dinnerbone", "\u00a76Grumm", "A\u00a7fB\u00a7r", "\u00a7!"}) {
            String expected = net.minecraft.util.EnumChatFormatting.func_110646_a(name);
            if (!java.util.Objects.equals(expected, plain.invoke(null, name))) throw new AssertionError("Name format");
        }
        Method crouch = hooks.getMethod("crouched", Entity.class);
        Method part = hooks.getMethod("visiblePart", EntityPlayer.class, EnumPlayerModelParts.class);
        DataWatcher watcher = player.func_70096_w();
        byte pose = watcher.func_75683_a(0), mask = watcher.func_75683_a(10);
        try {
            for (int i = 0; i < 128; ++i) {
                byte flags = (byte) (pose ^ (i % 2) * 2);
                byte layers = (byte) (i ^ (i >>> 1));
                if (i < 64) {
                    player.func_70095_a((flags & 2) != 0);
                    watcher.func_75692_b(10, Byte.valueOf(layers));
                } else {
                    watcher.func_75687_a(Collections.singletonList(new DataWatcher.WatchableObject(0, 0, flags)));
                    watcher.func_75687_a(Collections.singletonList(new DataWatcher.WatchableObject(0, 10, layers)));
                }
                for (int j = 0; j < 2; ++j) {
                    if ((Boolean) crouch.invoke(null, player) != player.func_70093_af())
                        throw new AssertionError("Crouching pose mismatch");
                    for (EnumPlayerModelParts layer : EnumPlayerModelParts.values())
                        if ((Boolean) part.invoke(null, player, layer) != player.func_175148_a(layer))
                            throw new AssertionError("Skin layer mismatch");
                }
            }
        } finally {
            watcher.func_75692_b(0, Byte.valueOf(pose));
            watcher.func_75692_b(10, Byte.valueOf(mask));
        }
        System.out.println("NT_TEST player flag updates passed");
    }

    private static void checkName(EntityOtherPlayerMP player, Method format) throws ReflectiveOperationException {
        String expected = player.func_145748_c_().func_150254_d();
        for (int i = 0; i < 2; ++i)
            if (!expected.equals(format.invoke(null, player))) throw new AssertionError("Stale formatted label");
    }

    // The additional state is confined to dual-rendered comparisons. Flip
    // both poses and outer layers on live players with already cached names.
    void appearance(boolean stress) {
        for (int i = 0; i < count; ++i) {
            EntityOtherPlayerMP p = subjects[i];
            p.func_70095_a(stress && (i & 1) == 0);
            p.func_70096_w().func_75692_b(10, (byte) (stress ? (i * 37) & 127 : 127));
            p.field_70737_aN = stress && i % 3 == 0 ? 10 : 0;
        }
    }

    private double baseX(int i) { return x + (i % 9 - 4) * 1.75 + ((i / 9) % 2 == 0 ? -.22 : .22); }
    private double baseZ(int i) { return z + 10 + (i / 9) * 2.7 + (i % 3) * .35; }

    private static void position(EntityOtherPlayerMP p, double x, double y, double z) {
        p.func_70107_b(x, y, z);
        // Move the actual bounding box and section membership as well as
        // the interpolation endpoints. Don't run entity AI or advance ticks.
        if (p.field_70175_ag && (p.field_70176_ah != ((int) Math.floor(x) >> 4)
                || p.field_70164_aj != ((int) Math.floor(z) >> 4)
                || p.field_70162_ai != ((int) Math.floor(y) >> 4)))
            p.field_70170_p.func_72866_a(p, false);
        p.field_70142_S = p.field_70169_q = x;
        p.field_70137_T = p.field_70167_r = y;
        p.field_70136_U = p.field_70166_s = z;
    }

    void resetPositions() {
        for (int i = 0; i < count; ++i) position(subjects[i], baseX(i), y - 3, baseZ(i));
    }

    void animate(double phase, boolean running) {
        for (int i = 0; i < count; ++i) {
            EntityOtherPlayerMP p = subjects[i];
            if (running) {
                double wave = phase * (i % 2 + 1) + i;
                double hop = Math.max(0, Math.sin(phase * 3 + i * 1.7));
                position(p, baseX(i) + 1.15 * Math.sin(wave), y - 3 + 0.8 * hop,
                        baseZ(i) + 0.9 * Math.cos(wave));
            }
            float yaw = (float) (180 + 44 * Math.sin(phase * 2 + i));
            p.field_70758_at = p.field_70759_as = yaw;
            p.field_70127_C = p.field_70125_A = (float) (20 * Math.cos(phase + i));
            p.field_70722_aY = p.field_70721_aZ = 0.65f;
            p.field_70754_ba = (float) (phase * 8 + i);
            flames[2 * i].pose(p, phase, i * 2);
            flames[2 * i + 1].pose(p, phase, i * 2 + 1);
        }
    }
}
