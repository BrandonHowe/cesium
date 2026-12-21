package terrain.vulkan;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.entity.ArmorStandRenderer;
import net.minecraft.client.renderer.entity.RenderCreeper;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.client.renderer.entity.RenderVillager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.item.EntityItemFrame;
import net.minecraft.entity.item.EntityXPOrb;
import net.minecraft.entity.monster.EntityBlaze;
import net.minecraft.entity.passive.EntityVillager;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraft.world.WorldProviderSurface;
import net.minecraftforge.client.event.RenderPlayerEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.Event;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.IEventListener;
import net.minecraftforge.fml.common.eventhandler.ListenerList;

/** Unit tests for the player and item frame helpers: Armor tables, player events, Frames, EntityLight. */
public final class PlayerFramesTest {
    private static Field vulkanOwner() throws Exception {
        Field f = Vulkan.class.getDeclaredField("owner");
        f.setAccessible(true);
        return f;
    }

    private static Object allocate(Class<?> type) throws Exception {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field f = unsafe.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return unsafe.getMethod("allocateInstance", Class.class).invoke(f.get(null), type);
    }

    // A client world that was never constructed. Entity construction reads its dimension only.
    private static World world() throws Exception {
        World world = (World) allocate(WorldClient.class);
        Field provider = World.class.getDeclaredField("field_73011_w");
        provider.setAccessible(true);
        provider.set(world, allocate(WorldProviderSurface.class));
        return world;
    }

    private static ItemStack dyed(ItemArmor item, int color) {
        ItemStack stack = new ItemStack(item);
        NBTTagCompound tag = new NBTTagCompound(), display = new NBTTagCompound();
        display.func_74768_a("color", color);
        tag.func_74782_a("display", display);
        stack.func_77982_d(tag);
        return stack;
    }

    // The hub dresses about 760 stacks. In the earlier table two stacks that
    // shared a slot evicted each other on every frame.
    private static void testArmor() {
        ItemArmor[] leather = new ItemArmor[4];
        for (int i = 0; i < 4; ++i) leather[i] = new ItemArmor(ItemArmor.ArmorMaterial.LEATHER, 0, i);
        ItemArmor iron = new ItemArmor(ItemArmor.ArmorMaterial.IRON, 2, 1);
        Armor.clear();

        ItemStack[] stacks = new ItemStack[768];
        for (int i = 0; i < stacks.length; ++i) stacks[i] = dyed(leather[i & 3], 0x010203 + i);
        long textures = Armor.resourceMisses();
        ResourceLocation[] first = new ResourceLocation[8];
        for (int pass = 0; pass < 3; ++pass) {
            for (int i = 0; i < stacks.length; ++i) {
                int slot = (i & 3) == 2 ? 2 : 1;
                ResourceLocation base = Armor.resource(null, null, stacks[i], slot, null);
                ResourceLocation overlay = Armor.resource(null, null, stacks[i], slot, "overlay");
                String layer = "minecraft:textures/models/armor/leather_layer_" + slot;
                if (!base.equals(new ResourceLocation(layer + ".png"))
                        || !overlay.equals(new ResourceLocation(layer + "_overlay.png")))
                    throw new AssertionError("Armor texture name for stack " + i);
                int name = (i & 3) * 2;
                if (first[name] == null) {
                    first[name] = base;
                    first[name + 1] = overlay;
                } else if (first[name] != base || first[name + 1] != overlay) {
                    throw new AssertionError("Armor texture name is not shared by the stacks of one item");
                }
            }
        }
        // Two names for each of four items, however many stacks carry them.
        if (Armor.resourceMisses() - textures != 8)
            throw new AssertionError("Armor texture misses " + (Armor.resourceMisses() - textures));
        if (Armor.resource(null, null, new ItemStack(iron), 2, null) == first[4]
                || !Armor.resource(null, null, new ItemStack(iron), 2, null)
                        .equals(new ResourceLocation("minecraft:textures/models/armor/iron_layer_2.png")))
            throw new AssertionError("Armor texture of a second material");
        if (Armor.resource(null, null, stacks[0], 1, "glint") != null)
            throw new AssertionError("Unknown armor texture type must keep the game's path");

        for (int i = 0; i < stacks.length; ++i)
            if (Armor.color(leather[i & 3], stacks[i]) != 0x010203 + i) throw new AssertionError("Dye of stack " + i);
        long dyes = Armor.colorMisses();
        for (int pass = 0; pass < 4; ++pass)
            for (int i = 0; i < stacks.length; ++i)
                if (Armor.color(leather[i & 3], stacks[i]) != 0x010203 + i)
                    throw new AssertionError("Cached dye of stack " + i);
        // Four ways for each stack. The earlier table missed on about one stack in six, every pass.
        long repeated = Armor.colorMisses() - dyes;
        if (repeated > 64) throw new AssertionError("Armor dye cache thrash: " + repeated + " misses in 3072 lookups");

        // A new tag on the same stack replaces its own entry and no other.
        NBTTagCompound tag = new NBTTagCompound(), display = new NBTTagCompound();
        display.func_74768_a("color", 0x445566);
        tag.func_74782_a("display", display);
        stacks[5].func_77982_d(tag);
        if (Armor.color(leather[1], stacks[5]) != 0x445566 || Armor.color(leather[1], stacks[5]) != 0x445566
                || Armor.color(leather[0], stacks[4]) != 0x010203 + 4)
            throw new AssertionError("Armor dye after a tag change");
        Armor.clear();
        if (Armor.color(leather[0], stacks[4]) != 0x010203 + 4) throw new AssertionError("Armor dye after clear");
    }

    private static void testPlayerEvents(Field owner) throws Exception {
        Events.resetLatch();
        Events.beginFrame();
        if (!Events.idle(Events.PLAYER_PRE) || !Events.idle(Events.PLAYER_POST))
            throw new AssertionError("Expected idle player events");
        long skipped = Events.playerSkipped();
        if (Events.postPlayerPre(null, null, 1, 0, 0, 0) || Events.postPlayerPost(null, null, 1, 0, 0, 0))
            throw new AssertionError("Idle player event reported a cancel");
        if (Events.playerSkipped() - skipped != 2) throw new AssertionError("Idle player events were posted");

        // Another thread's render pass keeps the event.
        Object thread = owner.get(null);
        owner.set(null, null);
        try {
            Events.postPlayerPre(null, null, 1, 0, 0, 0);
            Events.postPlayerPost(null, null, 1, 0, 0, 0);
        } finally {
            owner.set(null, thread);
        }
        if (Events.playerSkipped() - skipped != 2) throw new AssertionError("Player event skipped off the render thread");

        Field busField = MinecraftForge.EVENT_BUS.getClass().getDeclaredField("busID");
        busField.setAccessible(true);
        int bus = busField.getInt(MinecraftForge.EVENT_BUS);
        ListenerList list = new RenderPlayerEvent.Pre(null, null, 0, 0, 0, 0).getListenerList();
        final AtomicInteger calls = new AtomicInteger();
        final Event[] seen = new Event[1];
        IEventListener listener = new IEventListener() {
            @Override public void invoke(Event event) {
                calls.incrementAndGet();
                seen[0] = event;
            }
        };
        list.register(bus, EventPriority.NORMAL, listener);
        try {
            Events.beginFrame();
            if (Events.idle(Events.PLAYER_PRE)) throw new AssertionError("Player listener not latched");
            Events.postPlayerPre(null, null, 0.5F, 1, 2, 3);
            if (calls.get() != 1 || !(seen[0] instanceof RenderPlayerEvent.Pre))
                throw new AssertionError("Player listener did not receive the Pre event");
            RenderPlayerEvent.Pre event = (RenderPlayerEvent.Pre) seen[0];
            if (event.partialRenderTick != 0.5F || event.x != 1 || event.y != 2 || event.z != 3)
                throw new AssertionError("Player event arguments");
        } finally {
            list.unregister(bus, listener);
        }
        Events.beginFrame();
        if (!Events.idle(Events.PLAYER_PRE)) throw new AssertionError("Player listener removal not latched");
        if (Events.playerSkipped() - skipped != 2) throw new AssertionError("Player event skipped with a listener");
    }

    private static void testFrames(Field owner) throws Exception {
        ItemArmor item = new ItemArmor(ItemArmor.ArmorMaterial.IRON, 2, 0);
        ItemStack a = new ItemStack(item), b = new ItemStack(item);
        World first = world(), second = world();
        Frames.clear();
        if (!Frames.quiet()) throw new AssertionError("Expected no entity or item frame listeners");

        EntityItem one = Frames.holder(first, 0, 0, 0, a);
        long reused = Frames.reused();
        EntityItem two = Frames.holder(first, 0, 0, 0, b);
        if (one != two || two.func_92059_d() != b || Frames.reused() - reused != 1)
            throw new AssertionError("Item frame holder was not reused");
        if (Frames.holder(first, 0, 0, 0, a).func_92059_d() != a || Frames.holder(first, 0, 0, 0, a) != one)
            throw new AssertionError("Item frame holder kept a stale stack");

        // Another world, another position, another thread and a listener each get the game's own entity.
        EntityItem other = Frames.holder(second, 0, 0, 0, a);
        if (other == one || other.field_70170_p != second || Frames.holder(second, 0, 0, 0, b) != other)
            throw new AssertionError("Item frame holder crossed worlds");
        EntityItem placed = Frames.holder(second, 1, 2, 3, a);
        if (placed == other || placed.field_70165_t != 1 || placed.func_92059_d() != a)
            throw new AssertionError("Placed item entity must be new");
        Object thread = owner.get(null);
        owner.set(null, null);
        try {
            if (Frames.holder(second, 0, 0, 0, a) == other) throw new AssertionError("Holder shared off the render thread");
        } finally {
            owner.set(null, thread);
        }
        Field busField = MinecraftForge.EVENT_BUS.getClass().getDeclaredField("busID");
        busField.setAccessible(true);
        int bus = busField.getInt(MinecraftForge.EVENT_BUS);
        ListenerList list = new net.minecraftforge.event.entity.EntityEvent.EntityConstructing(null).getListenerList();
        IEventListener listener = new IEventListener() {
            @Override public void invoke(Event event) {}
        };
        list.register(bus, EventPriority.NORMAL, listener);
        try {
            if (Frames.quiet() || Frames.holder(second, 0, 0, 0, a) == other)
                throw new AssertionError("Holder shared while a listener watches entity construction");
        } finally {
            list.unregister(bus, listener);
        }
        if (!Frames.quiet() || Frames.holder(second, 0, 0, 0, b) != other)
            throw new AssertionError("Holder not shared again after the listener left");
        Frames.clear();
        if (Frames.holder(second, 0, 0, 0, a) == other) throw new AssertionError("Frames.clear() kept the holder");
        Frames.clear();
    }

    private static void testEntityLight(Field owner) throws Exception {
        if (!EntityLight.stockTint(ArmorStandRenderer.class) || !EntityLight.stockTint(RenderVillager.class)
                || !EntityLight.stockTint(RenderPlayer.class) || EntityLight.stockTint(RenderCreeper.class)
                || EntityLight.stockTint(Object.class))
            throw new AssertionError("Stock color multiplier ownership");
        if (!EntityLight.stockBrightness(EntityArmorStand.class) || !EntityLight.stockBrightness(EntityVillager.class)
                || EntityLight.stockBrightness(EntityBlaze.class) || EntityLight.stockBrightness(String.class))
            throw new AssertionError("Stock brightness ownership");
        if (!EntityLight.stockLight(EntityArmorStand.class) || !EntityLight.stockLight(EntityItemFrame.class)
                || !EntityLight.stockLight(EntityItem.class) || EntityLight.stockLight(EntityBlaze.class)
                || EntityLight.stockLight(EntityXPOrb.class))
            throw new AssertionError("Stock entity light ownership");
        if (!EntityLight.inherits(EntityArmorStand.class, Entity.class, "func_70070_b")
                || EntityLight.inherits(Entity.class, EntityArmorStand.class, "func_70070_b"))
            throw new AssertionError("Method ownership walk");

        // Above the world the stock query answers without a chunk, so both paths can run here.
        World world = world();
        EntityItem item = new EntityItem(null, 0.5, 300, 0.5);
        item.field_70170_p = world;
        long fast = EntityLight.lightFast();
        if (EntityLight.eye(item, 1) != item.func_70070_b(1) || EntityLight.lightFast() - fast != 1)
            throw new AssertionError("Stock entity light path");
        // An entity with its own light keeps it. The orb adds its glow to the stock answer.
        EntityXPOrb orb = (EntityXPOrb) allocate(EntityXPOrb.class);
        orb.field_70170_p = world;
        orb.field_70163_u = 300;
        int glow = orb.func_70070_b(1);
        if (glow == 0 || EntityLight.eye(orb, 1) != glow || EntityLight.lightFast() - fast != 1)
            throw new AssertionError("An entity with its own light must keep it");
        Object thread = owner.get(null);
        owner.set(null, null);
        try {
            if (EntityLight.eye(item, 1) != 0 || EntityLight.lightFast() - fast != 1)
                throw new AssertionError("Entity light path taken off the render thread");
        } finally {
            owner.set(null, thread);
        }

        // Brightness is skipped only where a stock renderer, a stock entity and the client world meet.
        if (!EntityLight.skipsTint(ArmorStandRenderer.class, EntityArmorStand.class, world)
                || !EntityLight.skipsTint(RenderVillager.class, EntityVillager.class, world)
                || EntityLight.skipsTint(RenderCreeper.class, EntityArmorStand.class, world)
                || EntityLight.skipsTint(ArmorStandRenderer.class, EntityBlaze.class, world)
                || EntityLight.skipsTint(ArmorStandRenderer.class, EntityArmorStand.class, null))
            throw new AssertionError("Brightness skip decision");
    }

    public static void run() throws Exception {
        Field owner = vulkanOwner();
        Object previous = owner.get(null);
        owner.set(null, Thread.currentThread());
        try {
            testArmor();
            testPlayerEvents(owner);
            testFrames(owner);
            testEntityLight(owner);
        } finally {
            owner.set(null, previous);
            Armor.clear();
            Frames.clear();
        }
        System.out.println("PASS player and item frame tests (Armor tables, player events, Frames, EntityLight)");
    }

    private PlayerFramesTest() {}
}
